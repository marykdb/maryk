import assert from 'node:assert/strict';
import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs';
import { relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { fromHtml } from 'hast-util-from-html';
import sharp from 'sharp';
import { exampleProjects, projectArchive } from './build-examples.mjs';

const dist = fileURLToPath(new URL('../dist/', import.meta.url));
function files(directory) {
    return readdirSync(directory, { withFileTypes: true }).flatMap(entry => {
        const path = resolve(directory, entry.name);
        return entry.isDirectory() ? files(path) : [path];
    });
}
const home = readFileSync(resolve(dist, 'index.html'), 'utf8');
const canonical = home.match(/<link\b[^>]*rel="canonical"[^>]*href="([^"]+)"/);
assert.ok(canonical, 'Homepage must have a canonical URL');
const site = new URL(canonical[1]);
assert.equal(site.protocol, 'https:', 'Published canonical URLs must use HTTPS');
assert.equal(site.pathname, '/', 'The website must be built at the domain root');
const pages = files(dist).filter(path => path.endsWith('.html'));
const oldSelections = resolve(dist, 'querying/reference-graphs/index.html');
assert.ok(pages.includes(oldSelections), 'Keep the original graph URLs working');
const notFoundPage = resolve(dist, '404.html');
assert.ok(pages.includes(notFoundPage), 'The host needs a top-level 404.html');
let checked = 0;
const missing = [];
const find = (node, predicate) => predicate(node) ? node : (node.children ?? []).map(child => find(child, predicate)).find(Boolean);
const checkedImages = new Set();
const anchors = new Map();
const fragmentLinks = [];
const titles = new Map();
const descriptions = new Map();
const downloads = new Set();
const projects = exampleProjects();
const linkedProjects = new Set();

function checkPageStructure(tree, page) {
    const ids = new Set();
    let titles = 0;
    let lastHeading = 0;
    function visit(node, inMain = false) {
        const id = node.properties?.id;
        if (id) {
            assert.ok(!ids.has(id), `Duplicate id in ${page}: ${id}`);
            ids.add(id);
        }
        if (node.tagName === 'img') {
            // Decorative images explicitly opt out with alt="".
            assert.ok('alt' in node.properties, `Missing image alt in ${page}: ${node.properties.src}`);
        }
        // Starlight renders a separate navigation heading before the article.
        if (inMain && /^h[1-6]$/.test(node.tagName)) {
            const level = Number(node.tagName[1]);
            assert.ok(level <= lastHeading + 1, `Skipped heading level in ${page}: h${lastHeading} to h${level}`);
            if (level === 1) titles++;
            lastHeading = level;
        }
        for (const child of node.children ?? []) visit(child, inMain || node.tagName === 'main');
    }
    visit(tree);
    assert.equal(titles, 1, `Expected a single h1 in ${page}`);
    return ids;
}

let exportsChecked = 0;
for (const page of pages) {
    const html = readFileSync(page, 'utf8');
    const pageURL = new URL(relative(dist, page).replaceAll('\\', '/'), site);
    const tree = fromHtml(html);
    if (page === oldSelections) {
        const target = '/querying/field-selections/';
        assert.equal(find(tree, n => n.tagName === 'meta' && n.properties.httpEquiv?.includes('refresh'))?.properties.content, '0;url=' + target);
        assert.equal(find(tree, n => n.tagName === 'a')?.properties.href, target);
        assert.ok(pages.includes(resolve(dist, '.' + target, 'index.html')));
        continue;
    }
    anchors.set(page, checkPageStructure(tree, page));
    if (page === notFoundPage) {
        const robots = find(tree, node => node.tagName === 'meta' && node.properties.name === 'robots');
        assert.equal(robots?.properties.content, 'noindex');
        const main = find(tree, node => node.tagName === 'main');
        for (const href of ['/getting-started/', '/tutorials/first-store/', '/app/']) {
            assert.ok(find(main, node => node.tagName === 'a' && node.properties.href === href),
                `Missing recovery link on 404 page: ${href}`);
        }
    } else {
        const metadata = key => find(tree, node => node.tagName === 'meta' && (node.properties.property === key || node.properties.name === key))?.properties.content;
        for (const [name, seen] of [['og:title', titles], ['description', descriptions]]) {
            const value = metadata(name)?.trim();
            assert.ok(value, `Missing ${name} in ${page}`);
            assert.ok(!seen.has(value), `Duplicate ${name} in ${page} and ${seen.get(value)}`);
            seen.set(value, page);
        }
        const card = metadata('og:image');
        assert.ok(card, `Missing social preview: ${page}`);
        assert.equal(metadata('twitter:image'), card);
        assert.equal(metadata('twitter:card'), 'summary_large_image');
        assert.ok(metadata('og:image:alt'));
        assert.equal(metadata('og:image:width'), '1200');
        assert.equal(metadata('og:image:height'), '630');
        assert.equal(new URL(card).origin, site.origin);
        assert.equal(new URL(card).protocol, 'https:');
        const cardPath = resolve(dist, `.${new URL(card).pathname}`);
        if (!checkedImages.has(cardPath)) {
            const image = await sharp(cardPath).metadata();
            assert.equal(image.width, 1200);
            assert.equal(image.height, 630);
            assert.equal(image.format, 'jpeg');
            checkedImages.add(cardPath);
        }
        const alternate = find(tree, node => node.tagName === 'link' && node.properties.type === 'text/markdown')?.properties.href;
        assert.ok(alternate, `Missing Markdown discovery link: ${page}`);
        const markdown = readFileSync(resolve(dist, `.${new URL(alternate).pathname}`), 'utf8');
        const canonicalPage = find(tree, node => node.tagName === 'link' && node.properties.rel?.includes('canonical'))?.properties.href;
        assert.ok(markdown.includes(`Canonical: ${canonicalPage}\n`));
        if (new URL(canonicalPage).pathname !== '/') {
            const download = find(tree, node => node.tagName === 'a' && node.properties.type === 'text/markdown')?.properties;
            assert.ok(download?.download?.endsWith('.md'), `Missing Markdown download in ${page}`);
            assert.equal(new URL(download.href, canonicalPage).href, alternate);
            assert.ok(!downloads.has(download.download), `Duplicate download name: ${download.download}`);
            downloads.add(download.download);
        }
        const discovery = find(tree, node => node.tagName === 'link' && node.properties.rel?.includes('describedby'))?.properties.href;
        assert.equal(discovery, `${site.origin}/llms.txt`);
        assert.ok(markdown.includes('Source: https://github.com/marykdb/maryk/blob/main/'));
        // The export links are generated outside code examples; ignore fenced sample Markdown.
        const prose = markdown.replace(/^(`{3,}|~{3,})[^\n]*\n[\s\S]*?^\1\s*$/gm, '');
        for (const [name, project] of Object.entries(projects)) {
            if (new URL(canonicalPage).pathname !== '/' + project.guide.split('#')[0]) continue;
            const path = `/examples/${name}.zip`;
            const link = find(tree, node => node.tagName === 'a' && node.properties.href === path);
            assert.ok(link && 'download' in link.properties, `Missing ${name} project download in ${page}`);
            assert.ok(prose.includes(`(${site.origin}${path})`), `Missing project link in ${alternate}`);
            assert.deepEqual(readFileSync(resolve(dist, '.' + path)), Buffer.from(projectArchive(name, project)),
                `Rebuild the ${name} project from the current guide`);
            linkedProjects.add(name);
        }
        for (const link of prose.matchAll(/\]\((https?:\/\/[^)\s]+)\)/g)) {
            const url = new URL(link[1]);
            if (url.origin !== site.origin) continue;
            const target = resolve(dist, `.${decodeURIComponent(url.pathname)}`);
            assert.ok(existsSync(target) && statSync(target).isFile(), `Broken Markdown link in ${alternate}: ${url.href}`);
        }
        exportsChecked++;
    }
    for (const tag of html.matchAll(/<(?:a|link|script|img|source)\b[^>]*>/g)) {
        // Canonicals describe the public route, including the host's special 404 route.
        if (/\brel="canonical"/.test(tag[0])) continue;
        for (const attribute of tag[0].matchAll(/\b(?:href|src)="([^"]+)"/g)) {
            const url = new URL(attribute[1].replaceAll('&amp;', '&'), pageURL);
            if (url.origin !== site.origin) continue;
            assert.ok(!url.pathname.startsWith('/maryk/'), `Old project prefix in ${page}: ${url.pathname}`);
            const target = resolve(dist, `.${decodeURIComponent(url.pathname)}`);
            assert.ok(relative(dist, target) !== '..' && !relative(dist, target).startsWith('../'), 'Local URL escapes the build');
            const file = existsSync(target) && statSync(target).isFile() ? target : resolve(target, 'index.html');
            if (!existsSync(file)) missing.push(`${relative(dist, page)} → ${url.pathname}`);
            else if (url.hash && file.endsWith('.html')) fragmentLinks.push({ page, file, url });
            checked++;
        }
    }
}
// Resolve fragments after all pages have been parsed, including forward references.
for (const { page, file, url } of fragmentLinks) {
    if (!anchors.get(file)?.has(decodeURIComponent(url.hash.slice(1)))) {
        missing.push(`${relative(dist, page)} → ${url.pathname}${url.hash}`);
    }
}
assert.deepEqual(missing, [], 'Broken internal links or assets in the built website');
assert.equal(linkedProjects.size, Object.keys(projects).length, 'Expected a guide for every starter project');
const llms = readFileSync(resolve(dist, 'llms.txt'), 'utf8');
assert.equal((llms.match(/^- \[/gm) ?? []).length, exportsChecked, 'Every exported page must appear in llms.txt');
for (const link of llms.matchAll(/\]\((https?:\/\/[^)\s]+)\)/g)) {
    const url = new URL(link[1]);
    assert.equal(url.origin, site.origin);
    assert.ok(existsSync(resolve(dist, `.${url.pathname}`)), `Broken llms.txt link: ${url.href}`);
}
assert.ok(readFileSync(resolve(dist, 'robots.txt'), 'utf8').includes(`Sitemap: ${site.origin}/sitemap-index.xml`));
console.log(`Verified ${exportsChecked} Markdown exports, social metadata, and agent discovery files.`);
console.log(`Verified ${pages.length} pages and ${checked} local links/assets including ${fragmentLinks.length} fragments at ${site.origin}/`);
