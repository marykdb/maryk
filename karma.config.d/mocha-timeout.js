// Isolate each suite from browsers left connected by an earlier test run.
config.port = 0;

config.client = config.client || {};
config.client.mocha = config.client.mocha || {};
config.client.mocha.timeout = 180000;
// Karma's 5 s heartbeat can expire during a busy browser turn even while
// Mocha is within its deadline. Keep real disconnects and test failures fatal.
config.pingTimeout = 30000;
// Let the test timeout report a stalled IndexedDB operation before Karma disconnects the browser.
config.browserNoActivityTimeout = 210000;
