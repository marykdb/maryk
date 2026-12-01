import { chromium, webkit } from "playwright";

const [engine, url] = process.argv.slice(2);
const browserType = { chromium, webkit }[engine];
if (!browserType || !url) throw new Error("Expected a browser engine and Karma URL");
const browser = await browserType.launch({
  executablePath: engine === "chromium" ? process.env.CHROME_BIN : undefined,
});
let stopping = false;
async function stop() {
  stopping = true;
  await browser.close();
}
process.once("SIGTERM", stop);
process.once("SIGINT", stop);
browser.once("disconnected", () => {
  if (!stopping) process.exitCode = 1;
});
try {
  const page = await browser.newPage();
  await page.goto(url);
} catch (error) {
  if (!stopping) {
    await stop();
    throw error;
  }
}
