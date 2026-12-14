package io.maryk.app.state

import io.maryk.app.config.StoreDefinition
import io.maryk.app.config.StoreKind
import io.maryk.app.config.StoreRepository
import io.maryk.app.config.withStoreConfigLock
import io.maryk.app.matchingStores
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StoresStateTest {
    @Test
    fun failedConnectionOffersOnlyCurrentSettingsAndPreservesOpenDrafts() {
        val directory = Files.createTempDirectory("app-connection-recovery")
        try {
            val state = StoresState(StoreRepository(directory.resolve("stores.conf").toString()))
            assertNull(state.editableStore(store.id))
            state.upsertStore(store)
            val changed = store.copy(name = "Renamed")
            state.upsertStore(changed)
            assertEquals(changed, state.editableStore(store.id))
            state.openStoreEditor()
            assertNull(state.editableStore(store.id))
            state.closeStoreEditor()
            state.requestStoreRemoval(changed)
            assertNull(state.editableStore(store.id))
            state.confirmStoreRemoval()
            assertNull(state.editableStore(store.id))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun connectionChoiceOnlyAppliesToTheEditorItOpens() {
        val state = StoresState(StoreRepository())
        val existing = store.copy(type = StoreKind.FOUNDATION_DB)
        state.openStoreEditor(existing)
        assertEquals(StoreKind.FOUNDATION_DB, state.initialStoreKind)
        state.closeStoreEditor()
        state.addStore(StoreKind.REMOTE)
        assertTrue(state.showStoreEditor)
        assertEquals(StoreKind.REMOTE, state.initialStoreKind)
        assertNull(state.editingStore)
        state.closeStoreEditor()
        state.openStoreEditor()
        assertEquals(StoreKind.ROCKS_DB, state.initialStoreKind)
    }

    @Test
    fun searchMatchesTheVisibleConnectionDetailsAndPreservesOrder() {
        val remote = StoreDefinition(
            id = "remote",
            name = "Books",
            type = StoreKind.REMOTE,
            directory = "http://127.0.0.1:8210",
            sshHost = "catalog.example",
            bearerTokenFile = "/config/credentials",
        )
        val local = store.copy(name = "Book shop", directory = "library.db")
        val stores = listOf(remote, local)
        assertEquals(stores, stores.matchingStores("  "))
        assertEquals(stores, stores.matchingStores("book"))
        assertEquals(listOf(local), stores.matchingStores("rocksdb"))
        assertEquals(listOf(local), stores.matchingStores("LIBRARY"))
        assertEquals(listOf(remote), stores.matchingStores("catalog"))
        assertTrue(stores.matchingStores("credentials").isEmpty())
    }

    @Test
    fun unreadableConfigurationIsPreservedUntilASuccessfulReload() {
        val path = Files.createTempFile("maryk-store-config-", ".tsv")
        try {
            val unavailable = "#".repeat(1024 * 1024 + 1)
            Files.writeString(path, unavailable)
            val state = StoresState(StoreRepository(path.toString()))

            state.loadStores()
            assertNotNull(state.loadError)
            assertFailsWith<IllegalStateException> { state.upsertStore(store) }
            assertEquals(unavailable, Files.readString(path))

            Files.writeString(path, "# Empty configuration")
            state.loadStores()
            assertNull(state.loadError)
            state.upsertStore(store)
            assertEquals(listOf(store), state.stores)
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun malformedAndDuplicateEntriesDoNotDisappearWhenEditingAReadableStore() {
        val path = Files.createTempFile("maryk-store-config-", ".tsv")
        try {
            val repository = StoreRepository(path.toString())
            repository.save(listOf(store))
            val valid = Files.readString(path)
            val repeatedRow = valid.lineSequence().first { it.isNotBlank() && !it.startsWith("#") }
            val mixed = valid + "malformed\n" + repeatedRow + "\n"
            Files.writeString(path, mixed)
            val state = StoresState(repository)

            state.loadStores()
            assertEquals(listOf(store), state.stores)
            assertTrue(state.loadError.orEmpty().contains("4, 5"))
            assertFailsWith<IllegalStateException> { state.upsertStore(store.copy(name = "Changed")) }
            assertEquals(mixed, Files.readString(path))

            Files.writeString(path, valid)
            state.loadStores()
            assertNull(state.loadError)
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun failedSaveDoesNotPublishAnUnsavedStore() {
        val directory = Files.createTempDirectory("maryk-store-save-")
        try {
            val path = directory.resolve("stores.conf")
            Files.createDirectory(directory.resolve("stores.conf.lock"))
            val state = StoresState(StoreRepository(path.toString()))

            assertFailsWith<IOException> { state.upsertStore(store) }
            assertEquals(emptyList(), state.stores)
            assertTrue(Files.notExists(path))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun failedRemovalDoesNotHideTheSavedStore() {
        val directory = Files.createTempDirectory("maryk-store-remove-")
        try {
            val path = directory.resolve("stores.conf").toString()
            val repository = StoreRepository(path)
            val state = StoresState(repository)
            state.upsertStore(store)
            state.requestStoreRemoval(store)

            withStoreConfigLock(path) {
                assertFailsWith<IllegalStateException> { state.confirmStoreRemoval() }
            }
            assertEquals(listOf(store), state.stores)
            assertEquals(listOf(store), repository.load())
            assertEquals(store, state.pendingRemovalStore)
            state.confirmStoreRemoval()
            assertTrue(repository.load().isEmpty())
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun concurrentEditorsPreserveUnrelatedStoresAndRejectConflictingEditsAndRemovals() {
        val directory = Files.createTempDirectory("maryk-store-edit-")
        try {
            val path = directory.resolve("stores.conf").toString()
            val repository = StoreRepository(path)
            repository.save(listOf(store))
            val first = StoresState(StoreRepository(path)).also { it.loadStores() }
            val second = StoresState(StoreRepository(path)).also { it.loadStores() }
            val added = store.copy(id = "another", name = "Another")
            first.openStoreEditor(store)
            second.upsertStore(added)

            val renamed = store.copy(name = "Renamed")
            first.upsertStore(renamed)
            assertEquals(setOf(added, renamed), repository.load().toSet())

            second.openStoreEditor(store)
            assertFailsWith<IllegalStateException> { second.upsertStore(store.copy(name = "Stale edit")) }
            assertEquals(store, second.editingStore)
            assertEquals(setOf(added, renamed), second.stores.toSet())
            second.requestStoreRemoval(store)
            assertFailsWith<IllegalStateException> { second.confirmStoreRemoval() }
            assertEquals(setOf(added, renamed), repository.load().toSet())
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun editingALegacyEntryKeepsItsIdAndPreservesCommentsAndOtherRows() {
        val directory = Files.createTempDirectory("maryk-store-legacy-")
        try {
            val path = directory.resolve("stores.conf")
            val header = "\uFEFF# Personal note\r\n"
            val legacy = "\tLegacy\tROCKS_DB\t/tmp/old\r\n"
            val footer = "other\tOther\tROCKS_DB\t/tmp/other\n# Final note"
            Files.writeString(path, header + legacy + footer)
            val repository = StoreRepository(path.toString())
            val state = StoresState(repository).also { it.loadStores() }
            val original = state.stores.first { it.name == "Legacy" }
            assertEquals(original.id, StoreRepository(path.toString()).load().first().id)
            state.openStoreEditor(original)
            state.upsertStore(original.copy(name = "Renamed"))

            val modified = Files.readString(path)
            assertTrue(modified.startsWith(header + original.id + "\tRenamed\t"))
            assertTrue(modified.endsWith("\r\n" + footer))
            val saved = repository.load().first()
            assertEquals(original.id, saved.id)
            state.requestStoreRemoval(saved)
            state.confirmStoreRemoval()
            assertEquals(header + footer, Files.readString(path))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun editingThroughASymbolicLinkKeepsTheLinkAndWritesItsTarget() {
        val directory = Files.createTempDirectory("maryk-store-link-")
        try {
            val target = directory.resolve("actual.conf")
            val link = directory.resolve("stores.conf")
            StoreRepository(target.toString()).save(listOf(store))
            try {
                Files.createSymbolicLink(link, target.fileName)
            } catch (failure: IOException) {
                // Windows may require Developer Mode or elevated access for creating symlinks.
                if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return
                throw failure
            }
            val state = StoresState(StoreRepository(link.toString())).also { it.loadStores() }
            val updated = store.copy(name = "Written through link")
            state.upsertStore(updated)

            assertTrue(Files.isSymbolicLink(link))
            assertEquals(listOf(updated), StoreRepository(target.toString()).load())
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun unsupportedFieldsInvalidEncodingAndOversizedWritesLeaveTheFileUntouched() {
        val directory = Files.createTempDirectory("maryk-store-unsupported-")
        try {
            val path = directory.resolve("stores.conf")
            val repository = StoreRepository(path.toString())
            repository.save(listOf(store))
            val valid = Files.readString(path)
            val extended = valid.trimEnd('\n') + "\tnew field\n"
            Files.writeString(path, extended)
            val state = StoresState(repository).also { it.loadStores() }
            assertEquals(listOf(store), state.stores)
            assertNotNull(state.loadError)
            assertFailsWith<IllegalStateException> { state.upsertStore(store.copy(name = "Changed")) }
            assertEquals(extended, Files.readString(path))

            val invalid = byteArrayOf(0xC3.toByte(), 0x28)
            Files.write(path, invalid)
            state.loadStores()
            assertTrue(state.loadError.orEmpty().contains("UTF-8"))
            assertTrue(Files.readAllBytes(path).contentEquals(invalid))

            Files.writeString(path, valid)
            state.loadStores()
            assertFailsWith<IllegalArgumentException> { state.upsertStore(store.copy(name = "é".repeat(600_000))) }
            assertEquals(valid, Files.readString(path))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}

private val store = StoreDefinition(
    id = "store-id",
    name = "Store",
    type = StoreKind.ROCKS_DB,
    directory = "/tmp/store",
)
