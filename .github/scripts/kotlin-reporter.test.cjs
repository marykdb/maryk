const assert = require('node:assert/strict');
const { EventEmitter } = require('node:events');
const { mkdtempSync, readFileSync, rmSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { Writable } = require('node:stream');
const { test } = require('node:test');
const { runInNewContext } = require('node:vm');

test('browser timings retain the Mocha duration, suite, status and last partial batch per browser', t => {
    const directory = mkdtempSync(join(tmpdir(), 'maryk-karma-'));
    t.after(() => rmSync(directory, { recursive: true, force: true }));
    const config = { basePath: join(directory, 'wasm', 'packages', 'maryk-store-test') };
    const source = readFileSync('karma.config.d/ci-diagnostics.js', 'utf8');
    runInNewContext(source, {
        config, require, __dirname: directory, console,
        process: { env: { MARYK_KARMA_DIAGNOSTICS_DIR: directory } },
    });
    const Reporter = config.plugins[0]['reporter:maryk-karma-diagnostics'][1];
    const reporter = new Reporter();
    const first = { id: 'one', name: 'Firefox', lastResult: { success: 65, failed: 1, skipped: 1 } };
    const other = { id: 'two', name: 'WebKit' };
    const sample = { suite: ['storage', 'scan'], description: 'pages', success: true, time: 23 };
    const timings = id => readFileSync(join(directory, id + '.timings.jsonl'), 'utf8').trim().split('\n').map(line => JSON.parse(line));
    reporter.onBrowserStart(first);
    reporter.onBrowserStart(other);
    reporter.onSpecComplete(other, { ...sample, description: 'slow', time: 1200 });
    for (let i = 0; i < 64; i++) reporter.onSpecComplete(first, sample);
    assert.equal(timings('one').length, 64);
    reporter.onSpecComplete(first, { ...sample, success: false, description: 'bad\ninput', time: 7 });
    reporter.onSpecComplete(first, { ...sample, success: false, skipped: true, time: 0 });
    reporter.onSpecComplete(first, { ...sample, time: undefined });
    reporter.onBrowserComplete(first, {});
    reporter.onBrowserError(other, 'connection closed');
    const recorded = timings('one');
    assert.equal(recorded.length, 67);
    assert.deepEqual(recorded[0], {
        suite: 'maryk-store-test', target: 'wasm', browser: 'Firefox',
        test: 'storage > scan > pages', status: 'passed', durationMs: 23,
    });
    assert.equal(recorded[64].test, 'storage > scan > bad\ninput');
    assert.equal(recorded[64].status, 'failed');
    assert.equal(recorded[65].status, 'skipped');
    assert.equal(recorded[65].durationMs, 0);
    assert.equal(recorded[66].durationMs, null);
    assert.equal(timings('two').length, 1);
    assert.equal(timings('two')[0].durationMs, 1200);
});

test('Karma can exit only after Gradle receives every TeamCity line', async () => {
    const received = [];
    const stdout = new Writable({
        highWaterMark: 128,
        write(chunk, encoding, done) {
            setImmediate(() => {
                received.push(chunk.toString());
                done();
            });
        }
    });
    const key = 'reporter:karma-kotlin-reporter';
    function KotlinReporter(decorate) { decorate(this); }
    const config = { plugins: [{ [key]: ['type', KotlinReporter] }] };
    const fragment = readFileSync('karma.config.d/kotlin-reporter-lines.js', 'utf8');
    runInNewContext(fragment, { config, process: { stdout } });

    const emitter = new EventEmitter();
    const Reporter = config.plugins[0][key][1];
    const reporter = new Reporter(base => {
        base.write = message => stdout.write(message);
    }, config, emitter);
    const messages = Array.from({ length: 64 }, (_, i) => `##teamcity[testFinished name='test${i}']`);
    messages.forEach(message => reporter.write(message));
    assert.ok(stdout.writableNeedDrain);

    // Like Karma's emitExitAsync, wait for the exit listeners, then take
    // whatever made it out of the pipe before process.exit would run.
    const codes = await Promise.all(emitter.listeners('exit').map(listener => new Promise(listener)));
    assert.ok(codes.every(code => !code));
    assert.equal(received.join(''), messages.join('\n') + '\n');
});
