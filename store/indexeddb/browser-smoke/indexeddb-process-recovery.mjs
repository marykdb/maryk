import { spawn } from "node:child_process";
import { once } from "node:events";
import { createReadStream, existsSync, readFileSync } from "node:fs";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { createRequire } from "node:module";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { chromium } from "playwright";

const root = resolve(import.meta.dirname, "../../..");
const jsBuild = join(root, "build/js");
const testBundle = join(jsBuild, "packages/maryk-store-indexeddb-test/kotlin/maryk-store-indexeddb-test.js");
if (!existsSync(testBundle)) {
  throw new Error("Run :store:indexeddb:jsTestTestDevelopmentExecutableCompileSync first");
}
const require = createRequire(import.meta.url);
const webpack = require(join(jsBuild, "node_modules/webpack"));
const chrome = process.env.CHROME_BIN || chromium.executablePath();
const work = await mkdtemp(join(tmpdir(), "maryk-idb-process-"));
const bundle = join(work, "fixture.js");
const entry = join(work, "entry.cjs");
let server;

async function awaitValue(read, label, timeout = 15000) {
  const end = Date.now() + timeout;
  do {
    const value = read();
    if (value) return value;
    await delay(25);
  } while (Date.now() < end);
  throw new Error(`Timed out waiting for ${label}`);
}

try {
  await writeFile(entry, `
    globalThis.describe = (_, body) => body();
    globalThis.xdescribe = globalThis.xit = () => {};
    let fixture;
    globalThis.it = (name, body) => { if (name === "browserProfileRecovery") fixture = body; };
    const put = IDBObjectStore.prototype.put;
    globalThis.armCrash = () => {
      IDBObjectStore.prototype.put = function (...args) {
        const request = put.apply(this, args);
        if (this.name === "t:1" && this.transaction.mode === "readwrite") {
          globalThis.crashEvidence = { store: this.name, request: request.readyState };
          debugger;
        }
        return request;
      };
    };
    globalThis.committedBarrier = version => {
      globalThis.crashEvidence = { version };
      debugger;
    };
    globalThis.conversionBarrier = () => {
      globalThis.crashEvidence = { checkpoint: "removed-source-rows" };
      debugger;
    };
    globalThis.repairBarrier = () => {
      globalThis.crashEvidence = { checkpoint: "repair-fenced" };
      debugger;
    };
    require(${JSON.stringify(testBundle)});
    Promise.resolve().then(() => {
      if (!fixture) throw new Error("The Kotlin recovery fixture was not registered");
      return fixture();
    }).then(
      () => { globalThis.fixtureResult = { passed: true }; },
      error => { globalThis.fixtureResult = { error: String(error.stack || error) }; },
    );
  `);
  await new Promise((resolveBuild, reject) => {
    webpack({
      entry, mode: "development", devtool: false, target: "web",
      output: { path: work, filename: "fixture.js" },
      resolve: { fallback: { fs: false, path: false, util: false } },
    }, (error, stats) => {
      if (error || stats.hasErrors()) reject(error || new Error(stats.toString({ all: false, errors: true })));
      else resolveBuild();
    });
  });

  server = createServer((request, response) => {
    if (request.url === "/fixture.js") {
      response.writeHead(200, { "content-type": "application/javascript" });
      createReadStream(bundle).pipe(response);
    } else {
      response.writeHead(200, { "content-type": "text/html" });
      response.end('<!doctype html><script src="/fixture.js"></script>');
    }
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const origin = `http://127.0.0.1:${server.address().port}`;

  async function run(profile, phase, version = "") {
    const marker = join(profile, "DevToolsActivePort");
    await rm(marker, { force: true });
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
      const port = await awaitValue(() => existsSync(marker) && readFileSync(marker, "utf8").split("\n")[0], "CDP endpoint");
      const browser = await chromium.connectOverCDP(`http://127.0.0.1:${port}`);
      const context = browser.contexts()[0];
      const page = context.pages()[0];
      const debuggerSession = await context.newCDPSession(page);
      let pause;
      debuggerSession.on("Debugger.paused", params => { pause = params; });
      await debuggerSession.send("Debugger.enable");
      await page.goto(`${origin}/?${version}#${phase}`, { waitUntil: "commit" });
      if (["pending", "committed", "conversion", "repair"].includes(phase)) {
        await awaitValue(() => pause, phase + " barrier", 25000);
        const { result } = await debuggerSession.send("Debugger.evaluateOnCallFrame", {
          callFrameId: pause.callFrames[0].callFrameId,
          expression: "globalThis.crashEvidence", returnByValue: true,
        });
        const evidence = result.value;
        if (phase === "pending" && (evidence?.store !== "t:1" || evidence?.request !== "pending") ||
            phase === "committed" && !/^[0-9]+$/.test(evidence?.version) ||
            phase === "conversion" && evidence?.checkpoint !== "removed-source-rows" ||
            phase === "repair" && evidence?.checkpoint !== "repair-fenced") {
          throw new Error(`Unexpected ${phase} barrier: ${JSON.stringify(evidence)}`);
        }
        kill();
        const [, signal] = await exited;
        if (signal !== "SIGKILL") throw new Error(`Unexpected browser exit: ${signal}`);
        console.log(`Browser killed at the ${phase} barrier`, evidence);
        return evidence.version;
      }
      const result = await page.waitForFunction(() => globalThis.fixtureResult, undefined, { timeout: 55000 });
      const state = await result.jsonValue();
      if (!state.passed) throw new Error(state.error);
      await debuggerSession.send("Browser.close").catch(() => {});
      await exited;
      console.log(`${phase} passed`);
    } finally {
      kill();
      await exited;
    }
  }

  for (const phase of ["pending", "committed", "conversion", "repair"]) {
    const profile = await mkdtemp(join(work, "profile-"));
    const seed = phase === "conversion" || phase === "repair" ? `seed-${phase}` : "seed";
    await run(profile, seed);
    const version = await run(profile, phase);
    await run(profile, `recover-${phase}`, version);
  }
} finally {
  server?.close();
  await rm(work, { recursive: true, force: true });
}
