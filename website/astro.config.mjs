// @ts-check
import {defineConfig, passthroughImageService} from 'astro/config';
import {unified} from '@astrojs/markdown-remark';
import starlight from '@astrojs/starlight';
import remarkGfm from 'remark-gfm';
import propertyReference from './scripts/rehype-property-reference.mjs';
import comparisonTables from './scripts/rehype-comparison-tables.mjs';
import {fileURLToPath} from 'node:url';
import {resolve} from 'node:path';

// https://astro.build/config
export default defineConfig({
    site: 'https://maryk.io/',
    base: '/',
    image: {
        service: passthroughImageService(),
    },
    markdown: {
        processor: unified({remarkPlugins: [remarkGfm], rehypePlugins: [propertyReference, comparisonTables]}),
    },
    vite: {
        resolve: {
            alias: {
                // Alias to reuse markdown from the repo's core/docs
                '@coredocs': resolve(fileURLToPath(new URL('.', import.meta.url)), '../core/docs'),
            },
        },
    },
    integrations: [
        starlight({
            title: 'Maryk',
            disable404Route: true,
            favicon: '/brand/favicon.svg',
            logo: {src: './src/generated/brand/maryk-logo.svg', alt: ''},
            description: 'Kotlin Multiplatform data modeling, versioned storage, and querying.',
            customCss: ['./src/styles/override.css'],
            expressiveCode: {
                defaultProps: {
                    overridesByLang: { 'kotlin,bash,sh,sql,text,json,yaml': { wrap: true } },
                },
            },
            components: {
                Header: './src/components/Header.astro',
                PageTitle: './src/components/PageTitle.astro',
                MarkdownContent: './src/components/MarkdownContent.astro',
            },
            social: [
                {icon: 'github', label: 'GitHub', href: 'https://github.com/marykdb/maryk'},
            ],
            sidebar: [
                {
                    label: 'Start here',
                    items: [
                        {label: 'What is Maryk?', slug: 'what'},
                        {label: 'Getting Started', slug: 'getting-started'},
                        {label: 'First Store Tutorial', slug: 'tutorials/first-store'},
                        {label: 'In Practice', slug: 'in-practice'},
                        {label: 'Why choose Maryk?', slug: 'why'},
                        {label: 'Tradeoffs', slug: 'tradeoffs'},
                    ],
                },
                {
                    label: 'Guides',
                    collapsed: true,
                    items: [
                        {label: 'Overview', slug: 'guides'},
                        {label: 'Model a Local-First App', slug: 'guides/model-a-local-first-app'},
                        {label: 'Build an Editable Live List', slug: 'guides/build-an-editable-list'},
                        {label: 'Design Sync-Friendly Keys', slug: 'guides/design-sync-friendly-keys'},
                        {label: 'Build a Searchable Catalog', slug: 'guides/build-searchable-catalog'},
                        {label: 'Typed Queries and Projections', slug: 'guides/typed-queries'},
                        {label: 'Services, Clients and Sync', slug: 'guides/services-and-sync'},
                        {label: 'Adopt Records Gradually', slug: 'guides/adopt-records'},
                        {label: 'Changing Models Safely', slug: 'guides/change-models-safely'},
                        {label: 'Inspect a Remote Store', slug: 'guides/expose-remote-store-and-inspect-it'},
                    ],
                },
                {
                    label: 'Data Modeling',
                    collapsed: true,
                    items: [
                        {label: 'Overview', slug: 'data-modeling'},
                        {label: 'Data Design', slug: 'data-modeling/data-design'},
                        {label: 'Kotlin Records', slug: 'data-modeling/records'},
                        {label: 'Data Models', slug: 'data-modeling/datamodels'},
                        {label: 'Keys', slug: 'data-modeling/keys'},
                        {label: 'Index Design', slug: 'data-modeling/index-design'},
                        {label: 'Index operators', slug: 'data-modeling/index-reference'},
                        {label: 'Index query examples', slug: 'data-modeling/index-recipes'},
                        {label: 'Versioning', slug: 'data-modeling/versioning'},
                        {label: 'Properties', slug: 'data-modeling/properties'},
                        {label: 'Property References', slug: 'data-modeling/properties/references'},
                        {label: 'Property Operations', slug: 'data-modeling/properties/operations'},
                        {
                            label: 'Property types',
                            collapsed: true,
                            items: [
                                // Types (common primitives first)
                                {label: 'String', slug: 'data-modeling/properties/types/string'},
                                {label: 'Number', slug: 'data-modeling/properties/types/number'},
                                {label: 'Decimal', slug: 'data-modeling/properties/types/decimal'},
                                {label: 'Boolean', slug: 'data-modeling/properties/types/boolean'},
                                {label: 'Enum', slug: 'data-modeling/properties/types/enum'},
                                {label: 'Date', slug: 'data-modeling/properties/types/date'},
                                {label: 'Time', slug: 'data-modeling/properties/types/time'},
                                {label: 'DateTime', slug: 'data-modeling/properties/types/datetime'},
                                {label: 'GeoPoint', slug: 'data-modeling/properties/types/geopoint'},
                                {label: 'Reference', slug: 'data-modeling/properties/types/reference'},
                                {label: 'FixedBytes', slug: 'data-modeling/properties/types/fixedbytes'},
                                {label: 'FlexBytes', slug: 'data-modeling/properties/types/flexbytes'},
                                {label: 'List', slug: 'data-modeling/properties/types/list'},
                                {label: 'Set', slug: 'data-modeling/properties/types/set'},
                                {label: 'Map', slug: 'data-modeling/properties/types/map'},
                                {label: 'Incrementing Map', slug: 'data-modeling/properties/types/incrementing-map'},
                                {label: 'Embedded Object', slug: 'data-modeling/properties/types/embedded-object'},
                                {label: 'Embedded Values', slug: 'data-modeling/properties/types/embedded-values'},
                                {label: 'Multi Type', slug: 'data-modeling/properties/types/multi-type'},
                                {label: 'Value Object', slug: 'data-modeling/properties/types/value-object'},
                            ],
                        },
                    ]
                },
                {
                    label: 'Querying',
                    collapsed: true,
                    items: [
                        {label: 'Overview', slug: 'querying'},
                        {label: 'Reading and writing', slug: 'querying/reads-writes'},
                        {label: 'History and revisions', slug: 'querying/history'},
                        {label: 'Sync and live views', slug: 'querying/updates'},
                        {label: 'Atomic requests', slug: 'querying/atomic'},
                        {label: 'Transactions', slug: 'querying/transactions'},
                        {label: 'Field selections', slug: 'querying/field-selections'},
                        {label: 'Filters', slug: 'querying/filters'},
                        {label: 'Aggregations', slug: 'querying/aggregations'},
                        {label: 'Collect & Inject', slug: 'querying/collect-inject'},
                        {
                            label: 'SQL (optional)',
                            collapsed: true,
                            items: [
                                {label: 'Overview', slug: 'querying/sql'},
                                {label: 'Queries and values', slug: 'querying/sql/queries'},
                                {label: 'Writes and transactions', slug: 'querying/sql/writes'},
                                {label: 'Execution and limits', slug: 'querying/sql/execution'},
                            ],
                        },
                    ],
                },
                {
                    label: 'Serialization',
                    collapsed: true,
                    items: [
                        {label: 'Overview', slug: 'serialization'},
                        {label: 'JSON', slug: 'serialization/json'},
                        {label: 'YAML', slug: 'serialization/yaml'},
                        {label: 'ProtoBuf', slug: 'serialization/protobuf'},
                        {label: 'ProtoBuf compatibility', slug: 'serialization/protobuf-compatibility'},
                    ],
                },
                {
                    label: 'Stores',
                    collapsed: true,
                    items: [
                        {label: 'Overview', slug: 'stores'},
                        {label: 'Performance', slug: 'stores/performance'},
                        {
                            label: 'Shared store',
                            collapsed: true,
                            items: [
                                {label: 'Overview', slug: 'stores/shared'},
                                {label: 'Encryption key rotation', slug: 'stores/shared/encryption-key-rotation'},
                                {
                                    label: 'Backup and restore',
                                    collapsed: true,
                                    items: [
                                        {label: 'Choose a backup', slug: 'stores/shared/backup-restore'},
                                        {label: 'State backup', slug: 'stores/shared/state-backups'},
                                        {label: 'History backup', slug: 'stores/shared/history-backups'},
                                        {label: 'Reference', slug: 'stores/shared/backup-reference'},
                                    ],
                                },
                                {label: 'Store behavior', slug: 'stores/shared/store-behavior'},
                                {label: 'Model migrations', slug: 'stores/shared/migrations'},
                                {label: 'Storage format upgrades', slug: 'stores/shared/storage-format-upgrades'},
                            ],
                        },
                        {label: 'Memory Store', slug: 'stores/memory'},
                        {
                            label: 'IndexedDB',
                            collapsed: true,
                            items: [
                                {label: 'Overview', slug: 'stores/indexeddb'},
                                {label: 'Architecture', slug: 'stores/indexeddb/architecture'},
                                {label: 'Storage Layout', slug: 'stores/indexeddb/storage'},
                                {label: 'Migrations', slug: 'stores/indexeddb/migrations'},
                            ],
                        },
                        {
                            label: 'RocksDB',
                            collapsed: true,
                            items: [
                                {label: 'Overview', slug: 'stores/rocksdb'},
                                {label: 'Configuration and tuning', slug: 'stores/rocksdb/configuration'},
                                {label: 'History and transactions', slug: 'stores/rocksdb/history-and-transactions'},
                                {label: 'Field encryption', slug: 'stores/rocksdb/encryption'},
                                {label: 'Migrations and upgrades', slug: 'stores/rocksdb/migrations'},
                                {label: 'Backup and recovery', slug: 'stores/rocksdb/backups'},
                                {label: 'Architecture', slug: 'stores/rocksdb/architecture'},
                                {label: 'Storage layout', slug: 'stores/rocksdb/storage'},
                            ],
                        },
                        {
                            label: 'FoundationDB',
                            collapsed: true,
                            items: [
                                {label: 'Overview', slug: 'stores/foundationdb'},
                                {label: 'Configuration and limits', slug: 'stores/foundationdb/configuration'},
                                {label: 'Architecture', slug: 'stores/foundationdb/architecture'},
                                {label: 'Cluster-wide live updates', slug: 'stores/foundationdb/cluster-updates'},
                                {label: 'Migrations', slug: 'stores/foundationdb/migrations'},
                                {label: 'Local Testing', slug: 'stores/foundationdb/local-testing'},
                                {label: 'Backup and Recovery', slug: 'stores/foundationdb/backups'},
                                {label: 'Storage Layout', slug: 'stores/foundationdb/storage'},
                            ],
                        },
                        {
                            label: 'Remote Store',
                            collapsed: true,
                            items: [
                                {label: 'Overview', slug: 'stores/remote'},
                                {label: 'Server configuration', slug: 'stores/remote/server'},
                                {label: 'Clients and recovery', slug: 'stores/remote/client'},
                                {label: 'HTTP protocol', slug: 'stores/remote/protocol'},
                            ],
                        },
                        {label: 'Store Test Suite', slug: 'stores/test'},
                    ],
                },
                {
                    label: 'Tools',
                    items: [
                        {label: 'Desktop data browser', slug: 'app'},
                        {label: 'CLI', slug: 'cli'},
                        {label: 'CLI commands', slug: 'cli/commands'},
                        {label: 'Generator', slug: 'generator'},
                    ],
                },
            ],
        }),
    ],
});
