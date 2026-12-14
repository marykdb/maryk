package io.maryk.cli.commands

import io.maryk.cli.CliEnvironment
import io.maryk.cli.CliState
import io.maryk.cli.DirectoryResolution
import io.maryk.cli.RocksDbStoreConnection
import maryk.file.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class ServeCommandTest {
    @Test
    fun walSyncIsOptInAndAppliesOnlyToRocksDb() {
        fun options(vararg arguments: String) = parseServeOptions(TestServeEnvironment, arguments.toList())
        fun sync(vararg arguments: String) = assertIs<ServeStore.RocksDb>(
            assertIs<ServeParseResult.Success>(options(*arguments)).options.store
        ).syncWal

        assertFalse(sync("rocksdb", "--dir", "/data"))
        assertTrue(sync("--sync-wal", "rocksdb", "--dir=/data"))
        assertIs<ServeParseResult.Error>(options("foundationdb", "--dir", "/data", "--sync-wal"))
        assertIs<ServeParseResult.Error>(options("rocksdb", "/data", "--sync-wal", "--sync-wal"))
        assertIs<ServeParseResult.Error>(options("rocksdb", "--dir", "--sync-wal"))
        assertIs<ConfigParseResult.Error>(parseServeConfig("sync-wal=maybe"))
        assertIs<ConfigParseResult.Error>(parseServeConfig("syncWal=true\nsync-wal=false"))

        val config = "build/tmp/sync-${Uuid.random()}.conf"
        try {
            File.writeText(config, "store: rocksdb\ndir: /data\nsync-wal: true")
            assertTrue(sync("--config", config))
            assertIs<ServeParseResult.Error>(options("--config", config, "foundationdb"))
            File.writeText(config, "store: rocksdb\ndir: /data\nsync-wal: false")
            assertFalse(sync("--config", config))
            assertTrue(sync("--config", config, "--sync-wal"))
        } finally {
            File.delete(config)
        }
    }

    @Test
    fun interactiveServeRejectsStdinFromFlagsOrConfiguration() {
        val direct = assertIs<ServeParseResult.Error>(
            parseServeOptions(TestServeEnvironment, listOf("rocksdb", "--dir", "/data", "--bearer-token-stdin"), allowStdin = false),
        )
        val config = "build/tmp/serve-interactive-stdin.conf"
        File.writeText(config, "store: rocksdb\ndir: /data\nbearer-token-stdin:")
        try {
            val fromFile = assertIs<ServeParseResult.Error>(
                parseServeOptions(TestServeEnvironment, listOf("--config", config), allowStdin = false),
            )
            assertTrue(direct.reason.contains("pipe standard input"))
            assertEquals(direct.reason, fromFile.reason)
        } finally {
            File.delete(config)
        }
    }

    @Test
    fun malformedConfigReportsLineNumberWithoutEchoingTheLine() {
        val result = assertIs<ConfigParseResult.Error>(parseServeConfig("store: rocksdb\nbearer-token test-token"))
        assertEquals("Invalid config syntax on line 2.", result.reason)
    }

    @Test
    fun configAllowsABomAndPreservesQuotesInsideAQuotedValue() {
        val result = assertIs<ConfigParseResult.Success>(
            parseServeConfig("\uFEFFstore: rocksdb\ndir: \"/data/with a quote'\"\nport: '8280'")
        )

        assertEquals("/data/with a quote'", result.input.directory)
        assertEquals(8280, result.input.port)
    }

    @Test
    fun unclosedConfigQuotesReportLineNumberWithoutEchoingTheValue() {
        val result = assertIs<ConfigParseResult.Error>(
            parseServeConfig("store: rocksdb\nbearer-token: \"test-token'")
        )

        assertEquals("Unclosed quoted value on line 2.", result.reason)
    }

    @Test
    fun rejectsClusterFileForRocksDb() {
        val result = assertIs<ServeParseResult.Error>(
            parseServeOptions(TestServeEnvironment, listOf("rocksdb", "--dir", "/data", "--cluster", "/fdb.cluster"))
        )

        assertEquals("Cluster files are only supported for FoundationDB.", result.reason)
    }

    @Test
    fun rejectsMalformedUtf8InConfigAndTokenFiles() {
        val path = "build/tmp/serve-invalid-utf8-${Uuid.random()}"
        try {
            File.writeBytes(path, "store: rocksdb\ndir: /data\n# ".encodeToByteArray() + 0xc0.toByte())
            val configResult = assertIs<ServeParseResult.Error>(
                parseServeOptions(TestServeEnvironment, listOf("--config", path))
            )
            assertEquals("Config file must contain valid UTF-8.", configResult.reason)

            File.writeBytes(path, byteArrayOf(0xc0.toByte()))
            val tokenResult = assertIs<ServeParseResult.Error>(
                parseServeOptions(TestServeEnvironment, listOf("rocksdb", "--dir", "/data", "--bearer-token-file", path))
            )
            assertEquals("Bearer token file must contain valid UTF-8.", tokenResult.reason)
        } finally {
            File.delete(path)
        }
    }

    @Test
    fun rejectsInvalidBearerTokenEnvironmentName() {
        val result = parseServeOptions(
            environment = object : CliEnvironment {
                override fun resolveDirectory(path: String) = DirectoryResolution.Success(path)
            },
            arguments = listOf("rocksdb", "--dir", "/store", "--bearer-token-env", "bad=name"),
        )

        assertIs<ServeParseResult.Error>(result)
    }

    @Test
    fun reusesMatchingActiveConnection() {
        var connectorCalled = false
        val notices = mutableListOf<String>()
        val store = FakeDataStore()
        val state = CliState().apply {
            commandNoticeRenderer = { notices.addAll(it) }
            replaceConnection(RocksDbStoreConnection("/data", store))
        }
        val command = ServeCommand(
            rocksDbConnector = RocksDbConnector {
                connectorCalled = true
                error("Matching active connection should be reused")
            },
            serverStarter = { _, _, _, _, _ ->
                assertTrue(notices.any { it.contains("127.0.0.1:8210") })
                assertTrue(notices.contains("Press Ctrl+C to stop."))
            },
        )

        val result = command.execute(
            CommandContext(CommandRegistry(state, TestServeEnvironment), state, TestServeEnvironment),
            listOf("rocksdb", "--dir", "/data"),
        )

        assertFalse(result.isError)
        assertFalse(connectorCalled)
        assertFalse(store.closed)
    }

    @Test
    fun bindsIpv6WithoutBracketsAndReportsAValidUrl() {
        for (host in listOf("::1", "[::1]")) {
            val store = FakeDataStore()
            val notices = mutableListOf<String>()
            val state = CliState().apply { commandNoticeRenderer = { notices.addAll(it) } }
            val command = ServeCommand(
                rocksDbConnector = RocksDbConnector {
                    ConnectCommand.RocksDbConnectionOutcome.Success(RocksDbStoreConnection("/data", store))
                },
                serverStarter = { _, bindHost, _, _, _ ->
                    assertEquals("::1", bindHost)
                },
            )

            val result = command.execute(
                CommandContext(CommandRegistry(state, TestServeEnvironment), state, TestServeEnvironment),
                listOf("rocksdb", "--dir", "/data", "--host", host),
            )

            assertFalse(result.isError)
            assertTrue(notices.contains("Starting RocksDB server at http://[::1]:8210"))
        }
    }

    @Test
    fun reusesTheActiveRocksDbStoreForAnotherPathToTheSameDirectory() {
        val directory = "build/tmp/serve-alias-${Uuid.random()}"
        val marker = "$directory/test-marker"
        File.writeText(marker, "fixture")
        try {
            val store = FakeDataStore()
            val state = CliState().apply { replaceConnection(RocksDbStoreConnection(directory, store)) }
            val command = ServeCommand(
                rocksDbConnector = RocksDbConnector { error("The active store must be reused for a directory alias") },
                serverStarter = { _, _, _, _, _ -> },
            )
            val result = command.execute(
                CommandContext(CommandRegistry(state, TestServeEnvironment), state, TestServeEnvironment),
                listOf("rocksdb", "--dir", "$directory/."),
            )
            assertFalse(result.isError)
            assertFalse(store.closed)
        } finally {
            File.delete(marker)
            File.delete(directory)
        }
    }

    @Test
    fun rejectsBlankFoundationDbClusterFile() {
        val result = assertIs<ServeParseResult.Error>(
            parseServeOptions(TestServeEnvironment, listOf("foundationdb", "--dir", "maryk/test", "--cluster=")),
        )

        assertTrue(result.reason.contains("cluster file cannot be blank", ignoreCase = true))
    }

    @Test
    fun reportsServerStartFailureAndClosesStore() {
        val store = FakeDataStore()
        val command = ServeCommand(
            rocksDbConnector = RocksDbConnector {
                ConnectCommand.RocksDbConnectionOutcome.Success(RocksDbStoreConnection("/data", store))
            },
            serverStarter = { _, _, _, _, _ -> throw IllegalStateException("bind boom") },
        )
        val state = CliState()

        val result = command.execute(
            CommandContext(CommandRegistry(state, TestServeEnvironment), state, TestServeEnvironment),
            listOf("rocksdb", "--dir", "/data"),
        )

        assertTrue(result.isError)
        assertEquals(listOf("Serve failed: bind boom"), result.lines)
        assertTrue(store.closed)
    }

    @Test
    fun reportsStoreCloseFailureAfterServerStops() {
        val store = object : FakeDataStore() {
            override suspend fun close() {
                throw IllegalStateException("close boom")
            }
        }
        val command = ServeCommand(
            rocksDbConnector = RocksDbConnector {
                ConnectCommand.RocksDbConnectionOutcome.Success(RocksDbStoreConnection("/data", store))
            },
            serverStarter = { _, _, _, _, _ -> },
        )
        val state = CliState()

        val result = command.execute(
            CommandContext(CommandRegistry(state, TestServeEnvironment), state, TestServeEnvironment),
            listOf("rocksdb", "--dir", "/data"),
        )

        assertTrue(result.isError)
        assertTrue(result.lines.any { it.contains("close boom") })
        assertTrue(store.listenersClosed)
    }

    @Test
    fun rejectsUnauthenticatedPublicBindBeforeOpeningStore() {
        var connectorCalled = false
        val command = ServeCommand(
            rocksDbConnector = RocksDbConnector {
                connectorCalled = true
                error("Connector should not be called for invalid server configuration")
            }
        )
        val state = CliState()
        val registry = CommandRegistry(state, TestServeEnvironment)
        val result = command.execute(
            CommandContext(registry, state, TestServeEnvironment),
            listOf("rocksdb", "--dir", "/data", "--host", "0.0.0.0"),
        )

        assertTrue(result.isError)
        assertTrue(result.lines.first().contains("Serve configuration error"))
        assertTrue(result.lines.first().contains("non-loopback"))
        assertFalse(connectorCalled)
    }

    @Test
    fun rejectsBearerProtectedPublicBindBeforeOpeningStore() {
        var connectorCalled = false
        val command = ServeCommand(
            rocksDbConnector = RocksDbConnector {
                connectorCalled = true
                error("Connector should not be called for invalid server configuration")
            }
        )
        val state = CliState()
        val registry = CommandRegistry(state, TestServeEnvironment)
        val result = command.execute(
            CommandContext(registry, state, TestServeEnvironment),
            listOf("rocksdb", "--dir", "/data", "--host", "0.0.0.0", "--bearer-token", "secret"),
        )

        assertTrue(result.isError)
        assertTrue(result.lines.first().contains("plaintext"))
        assertFalse(connectorCalled)
    }

    @Test
    fun parsesBearerTokenAndInsecureOptIn() {
        val result = assertIs<ServeParseResult.Success>(
            parseServeOptions(
                TestServeEnvironment,
                listOf(
                    "rocksdb",
                    "--dir",
                    "/data",
                    "--host",
                    "0.0.0.0",
                    "--bearer-token",
                    "secret",
                    "--allow-insecure-remote-binding",
                ),
            )
        )

        assertEquals("secret", result.options.bearerToken)
        assertTrue(result.options.allowInsecureRemoteBinding)
    }

    @Test
    fun rejectsDuplicateOrBlankBearerToken() {
        val duplicate = assertIs<ServeParseResult.Error>(
            parseServeOptions(
                TestServeEnvironment,
                listOf("rocksdb", "--dir", "/data", "--bearer-token=a", "--bearer-token=b"),
            )
        )
        assertTrue(duplicate.reason.contains("only one bearer token source"))

        val blank = assertIs<ServeParseResult.Error>(
            parseServeOptions(
                TestServeEnvironment,
                listOf("rocksdb", "--dir", "/data", "--bearer-token="),
            )
        )
        assertTrue(blank.reason.contains("cannot be blank"))
    }

    @Test
    fun loadsBearerTokenFromFileWithoutPuttingTheSecretInArguments() {
        val path = "build/tmp/serve-command-token.txt"
        File.writeText(path, "secret-from-file\n")

        val result = assertIs<ServeParseResult.Success>(
            parseServeOptions(
                TestServeEnvironment,
                listOf("rocksdb", "--dir", "/data", "--bearer-token-file", path),
            )
        )

        assertEquals("secret-from-file", result.options.bearerToken)
    }

    @Test
    fun rejectsOversizedBearerTokenFile() {
        val path = "build/tmp/serve-command-token-oversized.txt"
        File.writeText(path, "s".repeat(16 * 1024 + 1))

        val result = assertIs<ServeParseResult.Error>(
            parseServeOptions(
                TestServeEnvironment,
                listOf("rocksdb", "--dir", "/data", "--bearer-token-file", path),
            )
        )

        assertTrue(result.reason.contains("max size"))
    }

    @Test
    fun rejectsOversizedServeConfiguration() {
        val path = "build/tmp/serve-command-config-oversized.txt"
        File.writeText(path, "#".repeat(1024 * 1024 + 1))

        val result = assertIs<ServeParseResult.Error>(
            parseServeOptions(TestServeEnvironment, listOf("--config", path))
        )

        assertTrue(result.reason.contains("max size"))
    }

    @Test
    fun rejectsMoreThanOneBearerTokenSource() {
        val result = assertIs<ServeParseResult.Error>(
            parseServeOptions(
                TestServeEnvironment,
                listOf("rocksdb", "--dir", "/data", "--bearer-token", "literal", "--bearer-token-env", "MARYK_TOKEN"),
            )
        )

        assertTrue(result.reason.contains("only one bearer token source"))
    }

    @Test
    fun reportsMissingBearerTokenEnvironmentVariable() {
        val result = assertIs<ServeParseResult.Error>(
            parseServeOptions(
                TestServeEnvironment,
                listOf("rocksdb", "--dir", "/data", "--bearer-token-env", "MARYK_TEST_MISSING_TOKEN"),
            )
        )

        assertTrue(result.reason.contains("MARYK_TEST_MISSING_TOKEN"))
        assertTrue(result.reason.contains("not set"))
    }

    @Test
    fun parsesSecuritySettingsFromConfig() {
        val result = assertIs<ConfigParseResult.Success>(
            parseServeConfig(
                """
                store = rocksdb
                directory = /data
                bearer-token = secret
                allow-insecure-remote-binding = true
                """.trimIndent()
            )
        )

        assertEquals(BearerTokenSource.Literal("secret"), result.input.bearerTokenSource)
        assertEquals(true, result.input.allowInsecureRemoteBinding)
    }

    @Test
    fun rejectsDuplicateConfigAliasesAndInvalidBoolean() {
        val duplicate = assertIs<ConfigParseResult.Error>(
            parseServeConfig("bearer-token = one\nbearertoken = two")
        )
        assertTrue(duplicate.reason.contains("Duplicate"))

        val invalidBoolean = assertIs<ConfigParseResult.Error>(
            parseServeConfig("allow-insecure-remote-binding = sometimes")
        )
        assertTrue(invalidBoolean.reason.contains("Invalid boolean"))
    }
}

private object TestServeEnvironment : CliEnvironment {
    override fun resolveDirectory(path: String): DirectoryResolution = DirectoryResolution.Success(path)
}
