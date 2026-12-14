import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { unzipSync } from 'fflate';
import { exampleProjects, projectArchive } from './build-examples.mjs';

const names = 'At creation: Doe\nCurrent: Lee';
const opening = '[Review the example, Draft the guide]';
const conflict = [
    opening, '[Review the diagrams, Draft the guide]',
    'Saved title: Review the diagrams', 'Your draft: Review the links',
].join('\n');
const history = 'Review the diagrams\nReview the example';
const expected = {
    'maryk-core': '{"firstName":"Jane","lastName":"Doe"}\nJane',
    'maryk-memory': names,
    'maryk-rocksdb': names,
    'maryk-catalog': [
        'Ordered: [C10, M10, M20, T30]',
        'Name prefix: [C10, M10, M20]',
        'Whole word: [C10, T30]',
        'Word prefix: [C10, M10, M20, T30]',
    ].join('\n'),
    'maryk-tasks': opening,
    'maryk-live-list': conflict + '\n' + history,
};
const projects = exampleProjects();
assert.deepEqual(Object.keys(projects).sort(), Object.keys(expected).sort());
function run(cwd, option) {
    const windows = process.platform === 'win32';
    const args = windows ? ['/d', '/c', 'gradlew.bat'] : [];
    args.push('run', '--quiet');
    if (option) args.push('--args=' + option);
    if (process.argv.includes('--offline')) args.push('--offline');
    return execFileSync(windows ? 'cmd.exe' : './gradlew', args, {
        cwd, encoding: 'utf8', stdio: ['ignore', 'pipe', 'inherit'],
    }).replaceAll('\r\n', '\n').trim();
}

function checkHomepage(cwd) {
    // All three tabs share a model. Compile them together in the temporary
    // Memory project, with a launcher that exercises each public example.
    const source = readFileSync(new URL('../src/content/docs/index.mdx', import.meta.url), 'utf8').replaceAll('\r\n', '\n');
    const tabs = [...source.matchAll(/^<TabItem label="([^"]+\.kt)"[^>]*>\s*```kotlin\n([\s\S]*?)^```$/gm)];
    assert.deepEqual(tabs.map(tab => tab[1]), ['Person.kt', 'Store.kt', 'History.kt']);
    const dir = join(cwd, 'src/main/kotlin');
    for (const [, file, body] of tabs) writeFileSync(join(dir, file), body);
    writeFileSync(join(dir, 'Main.kt'), `import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    println(toJson())
    storePerson()
    readPersonHistory()
}
`);
    assert.equal(run(cwd), expected['maryk-core'] + '\nDoe');
    console.log('Verified homepage Kotlin tabs');
}

const base = mkdtempSync(join(tmpdir(), 'maryk-examples-'));
try {
    for (const [name, project] of Object.entries(projects)) {
        const archive = projectArchive(name, project);
        for (const [path, content] of Object.entries(unzipSync(archive))) {
            if (path.endsWith('/')) continue;
            const target = join(base, path);
            mkdirSync(dirname(target), { recursive: true });
            writeFileSync(target, content, { mode: path === name + '/gradlew' ? 0o755 : 0o644 });
        }
        const cwd = join(base, name);
        assert.equal(run(cwd), expected[name], name);
        if (name === 'maryk-live-list') {
            assert.equal(run(cwd, '--alone'), opening + '\nSaved your draft\nReview the links\nReview the example');
            assert.equal(run(cwd, '--apply'), conflict + '\nReview the links\n' + history);
        }
        assert.equal(statSync(join(cwd, 'people.db'), { throwIfNoEntry: false })?.isDirectory() ?? false,
            name === 'maryk-rocksdb', name + ' persistence');
        console.log('Verified ' + name);
        if (name === 'maryk-memory') checkHomepage(cwd);
    }
} finally {
    rmSync(base, { recursive: true, force: true });
}
