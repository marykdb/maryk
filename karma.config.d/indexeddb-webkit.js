if (process.env.MARYK_INDEXEDDB_WEBKIT === '1' &&
    require('path').basename(config.basePath) === 'maryk-store-indexeddb-test') {
    function PlaywrightWebKitLauncher(baseBrowserDecorator) {
        baseBrowserDecorator(this);
        this.name = 'PlaywrightWebKit';
        this._getCommand = () => process.execPath;
        this._getOptions = url => [
            require('path').resolve(__dirname, '../../../../store/indexeddb/browser-smoke/karma-webkit.mjs'),
            url,
        ];
    }
    PlaywrightWebKitLauncher.$inject = ['baseBrowserDecorator'];
    config.plugins.push({ 'launcher:PlaywrightWebKit': ['type', PlaywrightWebKitLauncher] });
    config.browsers.push('PlaywrightWebKit');
}
