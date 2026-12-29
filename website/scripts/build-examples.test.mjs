import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { strFromU8, unzipSync } from 'fflate';
import { exampleProjects, projectArchive } from './build-examples.mjs';

const projects = exampleProjects();
test('all guides use the same release and each project opens only its chosen store', () => {
    const versions = new Set();
    for (const [name, { main, build }] of Object.entries(projects)) {
        const dependencies = [...build.matchAll(/"io\.maryk:([^:]+):([^"]+)"/g)];
        assert.equal(dependencies.length, 1);
        const memory = ['maryk-catalog', 'maryk-tasks', 'maryk-live-list'].includes(name);
        assert.equal(dependencies[0][1], memory ? 'maryk-memory' : name);
        versions.add(dependencies[0][2]);
        assert.match(build, /mainClass.set\("MainKt"\)/);
        assert.match(main, /^fun main\((?:args: Array<String>)?\)/m);
    }
    const root = readFileSync(new URL('../../build.gradle.kts', import.meta.url), 'utf8');
    assert.equal([...versions][0], root.match(/^version = "([^"]+)"$/m)[1].replace(/-SNAPSHOT$/, ''));
    assert.equal(versions.size, 1);
    assert.match([...versions][0], /^\d+\.\d+\.\d+$/);
    const core = projects['maryk-core'];
    const memory = projects['maryk-memory'];
    const rocks = projects['maryk-rocksdb'];
    assert.doesNotMatch(core.main, /DataStore/);
    assert.match(core.person, /object Person/);
    assert.match(memory.main, /InMemoryDataStore\.open/);
    assert.doesNotMatch(memory.main, /RocksDB/);
    assert.match(rocks.main, /RocksDBDataStore\.open\(\s+relativePath = "people.db"/);
    assert.doesNotMatch(rocks.main, /InMemoryDataStore/);
    for (const project of [memory, rocks]) {
        assert.match(project.main, /keepAllVersions = true/);
        assert.match(project.main, /toVersion = added.version/);
    }
});

test('a live list uses one task model, the shared fixture and all three edit paths', () => {
    const { main } = projects['maryk-live-list'];
    assert.equal(main.match(/object Task :/g).length, 1);
    assert.equal(main.match(/Task\.add\(/g).length, 1);
    assert.doesNotMatch(main, /val page = execute|object Account/);
    assert.match(main, /keepUpdateHistoryIndex = true/);
    assert.match(main, /observeRows\(query\)/);
    assert.match(main, /original\.changeIfCurrent/);
    assert.match(main, /current\.changeIfCurrent/);
    assert.match(main, /historyStates\(edits\)/);
    assert.match(main, /"--alone"/);
    assert.match(main, /"--apply"/);
});

test('Core and Memory cannot silently publish different Maryk versions', () => {
    const source = readFileSync(new URL('../src/content/docs/getting-started.mdx', import.meta.url), 'utf8');
    assert.throws(() => exampleProjects(source.replace(/maryk-core:<maryk-version>/, 'maryk-core:0.0.1')), /same Maryk version/);
});

test('the task and catalog projects assemble the intended runnable variants', () => {
    const catalog = projects['maryk-catalog'].main;
    assert.doesNotMatch(catalog, /Insert the four queries/);
    assert.equal(catalog.match(/Product\.scan\(/g).length, 4);
    assert.equal(catalog.match(/println\(/g).length, 4);
    assert.match(catalog, /MatchesPrefix\("catalog" with "gar"\)/);
    const tasks = projects['maryk-tasks'].main;
    assert.equal(tasks.match(/object Task :/g).length, 1);
    assert.match(tasks, /indexes = \{/);
    assert.match(tasks, /import maryk\.core\.properties\.graph\.graph/);
    assert.match(tasks, /Equals\(Task\.ref \{ project \} with projectKey\)/);
});

test('each ZIP is reproducible and contains only the sample, wrapper and notices', () => {
    for (const [name, project] of Object.entries(projects)) {
        const zip = projectArchive(name, project);
        assert.deepEqual(zip, projectArchive(name, project));
        const entries = unzipSync(zip);
        const sources = ['build.gradle.kts', 'settings.gradle.kts', 'src/main/kotlin/Main.kt', 'README.md'];
        if (project.person) sources.push('src/main/kotlin/Person.kt');
        const wrapper = ['gradlew', 'gradlew.bat', 'gradle/wrapper/gradle-wrapper.jar',
            'gradle/wrapper/gradle-wrapper.properties', 'LICENSE.txt', 'NOTICE.txt'];
        assert.deepEqual(Object.keys(entries).filter(path => !path.endsWith('/')).sort(),
            [...sources, ...wrapper].map(path => name + '/' + path).sort());
        for (const file of wrapper) {
            assert.deepEqual(Buffer.from(entries[name + '/' + file]), readFileSync(new URL('../../' + file, import.meta.url)));
        }
        assert.equal(strFromU8(entries[name + '/src/main/kotlin/Main.kt']), project.main);
        if (project.person) assert.equal(strFromU8(entries[name + '/src/main/kotlin/Person.kt']), project.person);
        assert.equal(strFromU8(entries[name + '/build.gradle.kts']), project.build);
    }
});

test('missing or ambiguous code fails the build', () => {
    const guide = readFileSync(new URL('../src/content/docs/getting-started.mdx', import.meta.url), 'utf8');
    assert.throws(() => exampleProjects(guide.replace('title="Person.kt"', '')), /one Kotlin block titled "Person.kt"/);
    assert.throws(() => exampleProjects(guide + '\n' + guide), /one Kotlin block/);
});
