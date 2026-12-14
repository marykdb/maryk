const elements = node => node.children.filter(child => child.type === 'element');
const text = node => node.value ?? (node.children ?? []).map(text).join('');

// Keep one semantic table for desktop, search and Markdown export. A narrow
// layout can place the descriptions below their row headings. The property
// reference plugin also produces headerless two-column definition tables.
export default function comparisonTables() {
    return tree => {
        for (const node of elements(tree)) {
            const wrapped = node.properties?.className?.includes('property-table-scroll');
            const table = wrapped ? elements(node)[0] : node;
            if (table?.tagName !== 'table') continue;
            const groups = elements(table);
            const head = groups.find(group => group.tagName === 'thead');
            const body = groups.find(group => group.tagName === 'tbody');
            if (!body || groups.length !== (head ? 2 : 1)) continue;
            const header = head && elements(head)[0];
            if (head && (!header || elements(head).length !== 1)) continue;
            const labels = header && elements(header).map(cell => text(cell).trim());
            const columns = labels?.length ?? (wrapped ? 2 : 0);
            const rows = elements(body);
            if (columns < 2 || labels?.slice(1).some(label => !label) || !rows.length) continue;
            if (rows.some(row => elements(row).length !== columns)) continue;

            if (columns > 3) {
                table.properties.dataMatrix = '';
                for (const cell of elements(header)) cell.properties.scope = 'col';
                for (const row of rows) {
                    const [key] = elements(row);
                    key.tagName = 'th';
                    key.properties.scope = 'row';
                }
                continue;
            }

            table.properties.dataComparison = columns === 2 ? 'pair' : 'columns';
            // Keep the accessibility tree when table cells switch to block layout.
            table.properties.role = 'table';
            body.properties.role = 'rowgroup';
            if (header) {
                head.properties.role = 'rowgroup';
                header.properties.role = 'row';
                for (const cell of elements(header)) cell.properties.role = 'columnheader';
            }
            for (const row of rows) {
                row.properties.role = 'row';
                elements(row).forEach((cell, index) => {
                    cell.properties.role = index === 0 ? 'rowheader' : 'cell';
                    if (index !== 0 && columns === 3) cell.properties.dataLabel = labels[index];
                });
            }
        }
    };
}
