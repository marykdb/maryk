import assert from 'node:assert/strict';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { strToU8, zipSync } from 'fflate';

const site = fileURLToPath(new URL('../', import.meta.url));
const readGuide = path => readFileSync(resolve(site, 'src/content/docs', path), 'utf8').replaceAll('\r\n', '\n');

// A renamed, removed or duplicated example must break the build rather than
// silently producing a download that differs from the lesson.
function snippet(guide, name) {
    const matches = [...guide.matchAll(/^```kotlin title="([^"]+)"\n([\s\S]*?)^```$/gm)]
        .filter(match => match[1] === name);
    assert.equal(matches.length, 1, `Expected one Kotlin block titled "${name}"`);
    return matches[0][2];
}

function replaceOnce(source, pattern, replacement) {
    assert.equal([...source.matchAll(pattern)].length, 1, `Expected one match for ${pattern}`);
    return source.replace(pattern, () => replacement);
}

function combine(guide, ...titles) {
    return titles.map(title => snippet(guide, title).trimEnd()).join('\n\n') + '\n';
}

export function exampleProjects(
    core = readGuide('getting-started.mdx'),
    store = readGuide('tutorials/first-store.mdx'),
    catalog = readGuide('guides/build-searchable-catalog.mdx'),
    tasks = readGuide('guides/model-a-local-first-app.mdx'),
    live = readGuide('guides/build-an-editable-list.mdx'),
) {
    const template = snippet(store, 'build.gradle.kts');
    const main = snippet(store, 'src/main/kotlin/Main.kt');
    const coreTemplate = replaceOnce(template, /^repositories \{[\s\S]*?^\}\n(?=\napplication \{)/gm, snippet(core, 'build.gradle.kts'));
    // Pages checks out the release tag. Keep the two dependency examples and all ZIPs aligned.
    const version = readFileSync(resolve(site, '../build.gradle.kts'), 'utf8').match(/^version = "([^"]+)"$/m)?.[1];
    assert.ok(version, 'Missing Maryk project version');
    const release = version.replace(/-SNAPSHOT$/, '');
    assert.ok(coreTemplate.includes('"io.maryk:maryk-core:<maryk-version>"')
        && template.includes('"io.maryk:maryk-memory:<maryk-version>"'), 'Use the same Maryk version placeholder for Core and Memory');
    const coreBuild = replaceOnce(coreTemplate, /<maryk-version>/g, release);
    const build = replaceOnce(template, /<maryk-version>/g, release);
    const diskBuild = replaceOnce(build, /io\.maryk:maryk-memory:/g, 'io.maryk:maryk-rocksdb:');
    const diskSource = replaceOnce(main, /^import maryk\.datastore\.memory\.InMemoryDataStore$/gm,
        'import maryk.datastore.rocksdb.RocksDBDataStore');
    const open = snippet(store, 'Open RocksDB').trimEnd().split('\n').map(line => '    ' + line).join('\n');
    const diskMain = replaceOnce(diskSource, /^    InMemoryDataStore\.open\([\s\S]*?^    \)\.use \{$/gm, open);
    const queries = combine(catalog, 'Ordered list', 'Name prefix', 'Whole word', 'Word prefix')
        .trimEnd().replace(/^./gm, '        $&');
    const catalogMain = replaceOnce(combine(catalog, 'Product model', 'Load the products'),
        /^        \/\/ Insert the four queries here\.$/gm, queries);
    const liveBody = combine(live, 'Task list', 'Open and observe', 'Guard the edit', 'Saved revisions')
        .trimEnd().replace(/^./gm, '        $&');
    // Share the two sample tasks and store setup. Replace the one-shot read with the live example.
    const liveSource = combine(tasks, 'Imports') + combine(live, 'Live list imports') + '\n' +
        combine(tasks, 'Project', 'Task with status index', 'Create and list tasks');
    const liveMain = replaceOnce(
        replaceOnce(liveSource, /^fun main\(\)/gm, 'fun main(args: Array<String>)'),
        /^        val page = execute\([\s\S]*?^        println\(page\.values.*$/gm, liveBody);
    return {
        'maryk-core': {
            build: coreBuild, main: snippet(core, 'Main.kt'), person: snippet(core, 'Person.kt'),
            guide: 'getting-started/', result: 'Look for the JSON record followed by Jane.',
        },
        'maryk-memory': {
            build, main, guide: 'tutorials/first-store/',
            result: 'Look for “At creation: Doe” and “Current: Lee”. Closing the program clears the store.',
        },
        'maryk-rocksdb': {
            build: diskBuild, main: diskMain, guide: 'tutorials/first-store/#keep-the-records-on-disk',
            result: 'Each run adds a person to people.db in this folder. Wait for the process to exit before opening people.db in the Maryk desktop app.',
        },
        'maryk-catalog': {
            build, main: catalogMain, guide: 'guides/build-searchable-catalog/',
            result: 'Compare the four lists of product codes. The whole-word search also finds the cup by its brand.',
        },
        'maryk-tasks': {
            build,
            main: combine(tasks, 'Imports', 'Project', 'Profile and account', 'Account selection',
                'Task with status index', 'Create and list tasks'),
            guide: 'guides/model-a-local-first-app/',
            result: 'Look for “[Review the example, Draft the guide]”. The newest task appears first.',
        },
        'maryk-live-list': {
            build, main: liveMain, guide: 'guides/build-an-editable-list/',
            result: 'The competing rename wins. Run `./gradlew run --args=--alone` for one writer or `./gradlew run --args=--apply` to apply the draft after reviewing the conflict.',
        },
    };
}

export function projectArchive(name, { build, main, person, guide, result }) {
    const files = {
        'settings.gradle.kts': strToU8(`rootProject.name = "${name}"\n`),
        'build.gradle.kts': strToU8(build),
        'src/main/kotlin/Main.kt': strToU8(main),
        'README.md': strToU8(`# Maryk example\n\nUse JDK 21. Run \`./gradlew run\` (Windows PowerShell \`.\\gradlew.bat run\`) from this folder. The first run downloads Gradle and the dependencies.\n\n${result}\n\n[Follow the guide](https://maryk.io/${guide})\n`),
    };
    if (person) files['src/main/kotlin/Person.kt'] = strToU8(person);
    // Only bundle the checked-in wrapper and license files. No local project
    // configuration, generated output, credentials or sample database.
    for (const file of ['gradlew', 'gradlew.bat', 'gradle/wrapper/gradle-wrapper.jar',
        'gradle/wrapper/gradle-wrapper.properties', 'LICENSE.txt', 'NOTICE.txt']) {
        const bytes = readFileSync(resolve(site, '..', file));
        files[file] = file === 'gradlew' ? [bytes, { os: 3, attrs: 0o100755 << 16 }] : bytes;
    }
    return zipSync({ [name]: files }, { mtime: new Date(2000, 0, 1) });
}

if (resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    const directory = resolve(site, 'public/examples');
    mkdirSync(directory, { recursive: true });
    for (const [name, project] of Object.entries(exampleProjects())) {
        writeFileSync(resolve(directory, name + '.zip'), projectArchive(name, project));
    }
}
