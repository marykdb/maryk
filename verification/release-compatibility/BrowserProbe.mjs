import { spawn } from "node:child_process";
import { createHash } from "node:crypto";
import { once } from "node:events";
import { createReadStream, existsSync, readFileSync, statSync } from "node:fs";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { createRequire } from "node:module";
import { join, resolve } from "node:path";
import { setTimeout as delay } from "node:timers/promises";

if (!process.argv[2]) throw new Error("Pass the compatibility working directory");
const work = resolve(process.argv[2]);
const browserWork = await mkdtemp(join(work, "indexeddb-"));
console.log(`Probe files: ${browserWork}`);
const require = createRequire(import.meta.url);
const { chromium } = require("../../store/indexeddb/browser-smoke/node_modules/playwright");
const chrome = process.env.CHROME_BIN || chromium.executablePath();
const extended = process.argv.includes("--extended");
const releasedBundle = process.env.MARYK_INDEXEDDB_RELEASED_BUNDLE;

async function waitFor(read, description, milliseconds = 30000) {
  const until = Date.now() + milliseconds;
  while (Date.now() < until) {
    const value = read();
    if (value) return value;
    await delay(25);
  }
  throw new Error(`Timed out waiting for ${description}`);
}

async function bundle(build) {
  const jsBuild = join(work, build, "build/js");
  const testBundle = join(jsBuild, "packages/maryk-store-indexeddb-test/kotlin/maryk-store-indexeddb-test.js");
  const webpack = require(join(jsBuild, "node_modules/webpack"));
  const entry = join(browserWork, `${build}.cjs`);
  await writeFile(entry, `
    globalThis.describe = (_, body) => body();
    globalThis.xdescribe = globalThis.xit = () => {};
    let fixture;
    globalThis.it = (name, body) => { if (name === "releasedIndexedDbCompatibility") fixture = body; };
    globalThis.releaseUpgradeBarrier = (phase) => {
      globalThis.migrationBarrier = phase;
      debugger;
    };
    require(${JSON.stringify(testBundle)});
    Promise.resolve().then(() => {
      if (!fixture) throw new Error("Compatibility test was not registered");
      return fixture();
    }).then(
      () => { globalThis.result = { passed: true }; },
      error => { globalThis.result = { error: String(error.stack || error) }; },
    );
  `);
  await new Promise((resolveBuild, reject) => {
    webpack({
      entry, mode: "development", devtool: false, target: "web",
      output: { path: browserWork, filename: `${build}.js` },
      resolve: { fallback: { fs: false, path: false, util: false } },
    }, (error, stats) => {
      if (error || stats.hasErrors()) {
        reject(error || new Error(stats.toString({ all: false, errors: true })));
      } else {
        resolveBuild();
      }
    });
  });
}

const releaseOf = build => readFileSync(join(work, build, "release-compatibility-version.txt"), "utf8").trim();
const release = releaseOf("candidate");
const seed = join(browserWork, "released.js");
function cacheHeader(bytes) {
  const checksum = createHash("sha256").update(bytes).digest("hex");
  return Buffer.from(`// Maryk IndexedDB ${release} ${checksum}\n`);
}

const cachedRelease = releasedBundle ? statSync(releasedBundle, { throwIfNoEntry: false }) : undefined;
if (cachedRelease?.isFile() && cachedRelease.size > 0) {
  // Use exactly the bytes checked here for every browser process in the run.
  const contents = readFileSync(releasedBundle);
  const start = contents.indexOf(10) + 1;
  const bytes = contents.subarray(start);
  if (!bytes.length || !contents.subarray(0, start).equals(cacheHeader(bytes))) {
    throw new Error(`Invalid or mismatched IndexedDB bundle for Maryk ${release}. Rebuild with browser-both and an empty cache path.`);
  }
  await writeFile(seed, bytes);
  console.log(`Using the verified Maryk ${release} IndexedDB compatibility probe`);
} else {
  if (releaseOf("released") !== release) throw new Error("The compatibility snapshots were prepared for different releases");
  console.log(`Bundling the Maryk ${release} IndexedDB compatibility probe`);
  await bundle("released");
  if (releasedBundle) {
    const bytes = readFileSync(seed);
    await writeFile(releasedBundle, Buffer.concat([cacheHeader(bytes), bytes]));
  }
}
console.log("Bundling the candidate IndexedDB compatibility probe");
await bundle("candidate");
const server = createServer((request, response) => {
  if (request.url === "/released.js" || request.url === "/candidate.js") {
    response.writeHead(200, { "content-type": "application/javascript" });
    createReadStream(join(browserWork, request.url.slice(1))).pipe(response);
  } else {
    const build = request.url === "/?released" ? "released" : "candidate";
    response.writeHead(200, { "content-type": "text/html" });
    response.end(`<!doctype html><script src="/${build}.js"></script>`);
  }
});
server.listen(0, "127.0.0.1");
await once(server, "listening");
const origin = `http://127.0.0.1:${server.address().port}`;

async function run(build, phase, profile) {
  const portFile = join(profile, "DevToolsActivePort");
  await rm(portFile, { force: true });
  const child = spawn(chrome, [
    "--headless=new", "--remote-debugging-port=0", `--user-data-dir=${profile}`,
    "--no-first-run", "--disable-background-networking", "about:blank",
  ], { detached: true, stdio: "ignore" });
  const exited = once(child, "exit");
  const kill = () => {
    if (child.exitCode !== null || child.signalCode !== null || !child.pid) return;
    try { process.kill(-child.pid, "SIGKILL"); }
    catch (error) { if (error.code !== "ESRCH") throw error; }
  };
  try {
    const port = await Promise.race([
      waitFor(() => existsSync(portFile) && readFileSync(portFile, "utf8").split("\n")[0], "CDP endpoint"),
      exited.then(([code, signal]) => { throw new Error(`Chrome exited on startup (${code}, ${signal})`); }),
    ]);
    const browser = await chromium.connectOverCDP(`http://127.0.0.1:${port}`);
    const context = browser.contexts()[0];
    const page = context.pages()[0];
    const debuggerSession = await context.newCDPSession(page);
    let pause;
    debuggerSession.on("Debugger.paused", params => { pause = params; });
    await debuggerSession.send("Debugger.enable");
    await page.goto(`${origin}/?${build}#${phase}`, { waitUntil: "commit" });
    const barrier = phase === "interrupt" ? "publication" : /^phased-(expand|backfill|verify|contract)(?:-|$)/.exec(phase)?.[1];
    if (barrier) {
      await Promise.race([
        waitFor(() => pause, `migration barrier ${barrier}`),
        page.waitForFunction(() => globalThis.result, undefined, { timeout: 35000 }).then(async result => {
          throw new Error((await result.jsonValue()).error || "Upgrade returned before the barrier");
        }),
      ]);
      const { result } = await debuggerSession.send("Debugger.evaluateOnCallFrame", {
        callFrameId: pause.callFrames[0].callFrameId,
        expression: "globalThis.migrationBarrier",
        returnByValue: true,
      });
      if (result.value !== barrier) throw new Error(`Unexpected debugger pause for ${result.value}`);
      kill();
      const [, signal] = await exited;
      if (signal !== "SIGKILL") throw new Error(`Chrome exited with ${signal}`);
    } else {
      const result = await page.waitForFunction(() => globalThis.result, undefined, { timeout: 90000 });
      const state = await result.jsonValue();
      if (!state.passed) throw new Error(state.error);
      await debuggerSession.send("Browser.close").catch(() => {});
      await exited;
    }
    console.log(`PASS indexeddb ${phase}`);
  } finally {
    kill();
    await exited;
  }
}

try {
  async function upgrade(scenario, phases) {
    const profile = join(browserWork, scenario);
    await run("released", "seed", profile);
    for (const phase of phases) await run("candidate", phase, profile);
  }
  await upgrade("publication", ["interrupt", "resume", "reopen"]);
  if (extended) {
    await upgrade("uninterrupted", ["phased-resume", "phased-reopen"]);
    await upgrade("interrupted", [
      "phased-expand", "phased-backfill-expand", "phased-verify-backfill", "phased-contract-verify",
      "phased-resume-contract", "phased-reopen",
    ]);
  }
} finally {
  server.close();
}
