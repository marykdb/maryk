if (process.env.MARYK_KARMA_DIAGNOSTICS_DIR) {
    const fs = require('fs');
    const path = require('path');
    const diagnosticsDirectory = process.env.MARYK_KARMA_DIAGNOSTICS_DIR;
    const suite = path.basename(config.basePath);
    const target = path.basename(path.resolve(config.basePath, '../..'));
    const lastCompletedTests = new Map();
    const pendingTimings = new Map();

    fs.mkdirSync(diagnosticsDirectory, { recursive: true });

    function outputPath(browser, suffix) {
        return path.join(diagnosticsDirectory, String(browser.id || browser.name).replace(/[^a-zA-Z0-9_.-]/g, '_') + suffix);
    }

    function writeDiagnostic(event, browser, detail) {
        const message = `${new Date().toISOString()} ${event} suite=${suite} target=${target} browser=${browser.name} ${detail}\n`;
        fs.appendFileSync(outputPath(browser, '.log'), message);
    }

    // Gradle can see test-start and test-finish together after a browser has
    // already run the test. Preserve Mocha's own milliseconds out of band.
    function flushTimings(browser) {
        const key = browser.id || browser.name;
        const rows = pendingTimings.get(key);
        if (!rows) return;
        pendingTimings.delete(key);
        fs.appendFileSync(outputPath(browser, '.timings.jsonl'), rows.join(''));
    }

    function record(action) {
        try {
            action();
        } catch (error) {
            console.error(`Maryk Karma diagnostics reporter failed: ${error}`);
        }
    }

    function MarykKarmaDiagnosticsReporter() {
        this.onBrowserStart = (browser) => record(() => {
            flushTimings(browser);
            lastCompletedTests.delete(browser.id);
            writeDiagnostic('browser-start', browser, '');
        });
        this.onSpecComplete = (browser, result) => {
            record(() => {
                const description = Array.isArray(result.description) ? result.description.join(' > ') : result.description;
                lastCompletedTests.set(browser.id, description);
                if (!result.success && !result.skipped) {
                    writeDiagnostic('test-failed', browser, description);
                }
                const key = browser.id || browser.name;
                const rows = pendingTimings.get(key) || [];
                const status = result.skipped ? 'skipped' : result.success ? 'passed' : 'failed';
                const durationMs = Number.isFinite(result.time) && result.time >= 0 ? result.time : null;
                const test = [...(result.suite || []), description].join(' > ');
                rows.push(JSON.stringify({ suite, target, browser: browser.name, test, status, durationMs }) + '\n');
                pendingTimings.set(key, rows);
                if (rows.length >= 64 || status === 'failed' || durationMs >= 5000) flushTimings(browser);
            });
        };
        this.onBrowserError = (browser, error) => {
            record(() => flushTimings(browser));
            record(() => writeDiagnostic('browser-error', browser, `${error}; last-test=${lastCompletedTests.get(browser.id) || 'none'}`));
        };
        this.onBrowserComplete = (browser, result) => {
            record(() => flushTimings(browser));
            record(() => {
                const { success, failed, skipped } = browser.lastResult;
                writeDiagnostic('browser-complete', browser,
                    `passed=${success} failed=${failed} skipped=${skipped} ${JSON.stringify(result)}; last-test=${lastCompletedTests.get(browser.id) || 'none'}`);
            });
        };
    }

    MarykKarmaDiagnosticsReporter.$inject = [];
    config.plugins = config.plugins || [];
    config.plugins.push({ 'reporter:maryk-karma-diagnostics': ['type', MarykKarmaDiagnosticsReporter] });
    config.reporters = config.reporters || [];
    config.reporters.push('maryk-karma-diagnostics');
}

// Karma's webpack framework includes runtime.js as a classic script. Kotlin/Wasm
// 2.4 emits direct import.meta references in Node-only branches; normalize those
// references before webpack turns the browser test bundle into a classic script.
config.webpack = config.webpack || {};
config.webpack.module = config.webpack.module || {};
config.webpack.module.rules = config.webpack.module.rules || [];
config.webpack.module.rules.push({
    test: /\.mjs$/,
    use: [{ loader: require('path').resolve(__dirname, '../../../../build-logic/wasm-import-meta-loader.cjs') }],
});
