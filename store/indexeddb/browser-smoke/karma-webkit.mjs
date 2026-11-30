import { webkit } from "playwright";

const browser = await webkit.launch();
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
  await page.goto(process.argv[2]);
} catch (error) {
  if (!stopping) {
    await stop();
    throw error;
  }
}
