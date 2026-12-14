import assert from 'node:assert/strict';
import test from 'node:test';
import { createMarkdownProcessor } from '@astrojs/markdown-remark';
import comparisonTables from './rehype-comparison-tables.mjs';
import propertyReference from './rehype-property-reference.mjs';

const processor = await createMarkdownProcessor({ rehypePlugins: [comparisonTables], syntaxHighlight: false });

test('a narrow comparison can show column names without duplicating text or losing links', async () => {
    const { code } = await processor.render([
        '| Store | Use *when* | Plan for |',
        '| --- | --- | --- |',
        '| [Memory](./memory/) | Tests | Volatile |',
        '| RocksDB | Apps | A lock |',
    ].join('\n'));
    assert.match(code, /data-comparison/);
    assert.match(code, /role="rowheader"><a href="\.\/memory\/">Memory<\/a>/);
    assert.equal(code.match(/data-label="Use when"/g)?.length, 2);
    assert.equal(code.match(/data-label="Plan for"/g)?.length, 2);
    assert.match(code, /Use <em>when<\/em>/);
    assert.equal(code.match(/>Volatile</g)?.length, 1);
});

test('paired references retain both headers and keep each description with its term', async () => {
    const { code } = await processor.render('Name | Meaning\n--- | ---\n[Scan](./scan/) | A page of results');
    assert.match(code, /data-comparison="pair"/);
    assert.match(code, /role="columnheader">Meaning/);
    assert.match(code, /role="rowheader"><a href="\.\/scan\/">Scan<\/a>/);
    assert.match(code, /role="cell">A page of results/);
    assert.doesNotMatch(code, /data-label/);
});

test('two-column options and numeric ranges also work inside property reference wrappers', async () => {
    const processor = await createMarkdownProcessor({ rehypePlugins: [propertyReference, comparisonTables] });
    const { code } = await processor.render([
        '## Validation Options', '', '- `required` - A value must be present.',
        '', '## Signed Integers', '', '- `SInt32` - signed integer', '  - Range: `-2147483648..2147483647`',
    ].join('\n'), { fileURL: new URL('file:///website/src/content/docs/data-modeling/properties/types/number.mdx') });
    assert.match(code, /data-comparison="pair"/);
    assert.match(code, /scope="row" role="rowheader"><code>required/);
    assert.match(code, /data-label="Range"><code>-2147483648\.\.2147483647/);
});

test('wide matrices have real row headers without stacking measurements', async () => {
    const { code } = await processor.render('Store | Read | Write | Change\n--- | --- | --- | ---\nMemory | 1 | 2 | 3');
    assert.match(code, /data-matrix/);
    assert.match(code, /<th scope="row">Memory<\/th>/);
    assert.match(code, /<th scope="col">Change<\/th>/);
    assert.doesNotMatch(code, /data-comparison|data-label/);
});

test('single columns and tables lacking a value label stay as authored', async () => {
    const { code } = await processor.render('| Label |\n| --- |\n| One |\n\n| Key | |\n| --- | --- |\n| A | B |');
    assert.doesNotMatch(code, /data-comparison|data-matrix|data-label/);
});
