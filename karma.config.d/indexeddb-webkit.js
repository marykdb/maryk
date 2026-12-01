if (process.env.MARYK_INDEXEDDB_WEBKIT === '1' &&
    require('path').basename(config.basePath) === 'maryk-store-indexeddb-test') {
    const script = require('path').resolve(__dirname, '../../../../store/indexeddb/browser-smoke/karma-browser.mjs');
    function registerPlaywrightLauncher(name, engine) {
        function Launcher(baseBrowserDecorator) {
            baseBrowserDecorator(this);
            this.name = name;
            this._getCommand = () => process.execPath;
            this._getOptions = url => [script, engine, url];
        }
        Launcher.$inject = ['baseBrowserDecorator'];
        config.plugins.push({ [`launcher:${name}`]: ['type', Launcher] });
    }

    if (process.env.CHROME_BIN && config.browsers.includes('ChromeHeadless')) {
        registerPlaywrightLauncher('PlaywrightChromium', 'chromium');
        config.browsers = config.browsers.map(name => name === 'ChromeHeadless' ? 'PlaywrightChromium' : name);
    }
    registerPlaywrightLauncher('PlaywrightWebKit', 'webkit');
    config.browsers.push('PlaywrightWebKit');
}
