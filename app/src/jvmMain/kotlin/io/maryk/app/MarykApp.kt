package io.maryk.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.size
import androidx.compose.ui.window.MenuBar
import androidx.compose.ui.window.application
import androidx.compose.ui.window.v2.Window
import androidx.compose.ui.window.v2.WindowBoundsProvider
import androidx.compose.ui.window.v2.WindowPositionProvider
import androidx.compose.ui.window.v2.WindowSizeProvider
import androidx.compose.ui.window.v2.rememberWindowState
import io.maryk.app.config.StoreConnector
import io.maryk.app.config.StoreDefinition
import io.maryk.app.config.StoreRepository
import io.maryk.app.state.BrowserState
import io.maryk.app.state.StoresState
import java.awt.Frame
import java.awt.Taskbar
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.rocksdb.RocksDBDataStore
import kotlin.uuid.Uuid

const val PACKAGED_STORE_SMOKE_SUCCESS = "MARYK_PACKAGED_STORE_SMOKE_OK"

fun main(args: Array<String>) {
    val smokeDirectory = args.getOrNull(0).takeIf { it == "--smoke-store" }?.let {
        requireNotNull(args.getOrNull(1)) { "--smoke-store requires a directory" }
    }
    if (smokeDirectory != null) {
        println(runPackagedStoreSmoke(smokeDirectory))
    } else {
        runMarykApp()
    }
}

fun runPackagedStoreSmoke(directory: String): String = runBlocking {
    val values = PackagedStoreSmokeModel.create {
        id with 1u
        value with "packaged-store-smoke"
    }
    var dataStore = RocksDBDataStore.open(
        relativePath = directory,
        dataModelsById = mapOf(1u to PackagedStoreSmokeModel),
    )
    val key = try {
        val status = dataStore.execute(PackagedStoreSmokeModel.add(values)).statuses.single()
        @Suppress("UNCHECKED_CAST")
        (status as? AddSuccess<PackagedStoreSmokeModel>)?.key
            ?: error("Smoke write failed: $status")
    } finally {
        dataStore.close()
    }

    dataStore = RocksDBDataStore.open(
        relativePath = directory,
        dataModelsById = mapOf(1u to PackagedStoreSmokeModel),
    )
    try {
        val storedValue = dataStore.execute(PackagedStoreSmokeModel.get(key)).values.single()
            .values { value }
        check(storedValue == "packaged-store-smoke") { "Smoke read returned $storedValue" }
    } finally {
        dataStore.close()
    }
    PACKAGED_STORE_SMOKE_SUCCESS
}

private object PackagedStoreSmokeModel : RootDataModel<PackagedStoreSmokeModel>(
    keyDefinition = {
        PackagedStoreSmokeModel.run { id.ref() }
    },
) {
    val id by number(index = 1u, type = UInt32, final = true)
    val value by string(index = 2u)
}

@OptIn(ExperimentalComposeUiApi::class)
private fun runMarykApp() = application {
    val appIconImage = remember {
        requireNotNull(StoreRepository::class.java.getResourceAsStream("/maryk/app-icon.png")) {
            "Generated app icon is missing from the application resources"
        }.use { requireNotNull(ImageIO.read(it)) }
    }
    val appIcon = remember(appIconImage) { BitmapPainter(appIconImage.toComposeImageBitmap()) }
    LaunchedEffect(appIconImage) {
        if (Taskbar.isTaskbarSupported()) {
            val taskbar = Taskbar.getTaskbar()
            if (taskbar.isSupported(Taskbar.Feature.ICON_IMAGE)) {
                taskbar.iconImage = appIconImage
            }
        }
    }
    val repository = remember { StoreRepository() }
    val storesState = remember { StoresState(repository) }
    val storesWindowState = rememberWindowState(
        initialBoundsProvider = WindowBoundsProvider(
            positionProvider = WindowPositionProvider.AlignedToScreenAvailableBounds(Alignment.Center),
            sizeProvider = WindowSizeProvider {
                val available = windowMetrics.screen.availableBounds.size
                DpSize(600.dp.coerceAtMost(available.width), 700.dp.coerceAtMost(available.height))
            },
        ),
    )

    val sessions = remember { mutableStateListOf<BrowserSession>() }
    val browserToShow = remember { mutableStateOf<String?>(null) }
    val storesWindowOpen = remember { mutableStateOf(true) }
    val storesWindowActivation = remember { mutableStateOf(0) }
    val isMac = remember { System.getProperty("os.name").contains("Mac", ignoreCase = true) }

    LaunchedEffect(Unit) {
        storesState.loadStores()
    }

    MarykTheme {
        val shortcutClose = remember(isMac) { if (isMac) KeyShortcut(Key.W, meta = true) else KeyShortcut(Key.W, ctrl = true) }
        val shortcutNew = remember(isMac) { if (isMac) KeyShortcut(Key.N, meta = true) else KeyShortcut(Key.N, ctrl = true) }
        val shortcutReload = remember(isMac) { if (isMac) KeyShortcut(Key.R, meta = true) else KeyShortcut(Key.R, ctrl = true) }

        fun showStoresWindow() {
            storesWindowOpen.value = true
            storesWindowActivation.value += 1
        }

        fun openStoreEditor() {
            showStoresWindow()
            if (!storesState.showStoreEditor) storesState.openStoreEditor(null)
        }

        fun closeStoresWindow() {
            if (sessions.isEmpty()) {
                exitApplication()
            } else {
                storesWindowOpen.value = false
            }
        }

        fun closeBrowserWindow(session: BrowserSession) {
            sessions.remove(session)
            if (sessions.isEmpty() && !storesWindowOpen.value) {
                exitApplication()
            }
        }

        if (storesWindowOpen.value) {
            val requestStoresClose = { storesState.requestWindowClose(::closeStoresWindow) }
            Window(
                onCloseRequest = requestStoresClose,
                title = "Maryk Stores",
                icon = appIcon,
                state = storesWindowState,
            ) {
                LaunchedEffect(storesWindowActivation.value) {
                    if (storesWindowActivation.value != 0) window.activate()
                }
                MenuBar {
                    Menu("File") {
                        Item("Close Window", onClick = requestStoresClose, shortcut = shortcutClose)
                    }
                    Menu("Stores") {
                        Item("New Store", onClick = { openStoreEditor() }, shortcut = shortcutNew)
                        Item("Reload Stores", onClick = { storesState.loadStores() }, shortcut = shortcutReload)
                    }
                }
                StoresWindowContent(
                    storesState = storesState,
                    openStoreIds = sessions.map { it.store.id }.toSet(),
                    onOpenBrowser = { store ->
                        val existing = sessions.firstOrNull { it.store.id == store.id }
                        if (existing == null) {
                            sessions.add(BrowserSession(generateSessionId(), store))
                        } else {
                            browserToShow.value = existing.id
                        }
                    },
                )
            }
        }

        BrowserSessionScopes(sessions, { it.id }) { session ->
            val scope = rememberCoroutineScope()
            val connector = remember { StoreConnector() }
            val browserState = remember(session.id) { BrowserState(connector, scope) }
            val closeWindow = { browserState.requestClose { closeBrowserWindow(session) } }
            val storesScreenId = if (storesWindowState.isInitialized) storesWindowState.screenId else null
            val sessionWindowState = rememberWindowState(
                initialScreenProvider = { screens.firstOrNull { it.id == storesScreenId } ?: defaultScreen },
                initialBoundsProvider = WindowBoundsProvider(
                    positionProvider = WindowPositionProvider.AlignedToScreenAvailableBounds(Alignment.Center),
                    sizeProvider = WindowSizeProvider {
                        val available = windowMetrics.screen.availableBounds.size
                        DpSize(
                            (available.width * 0.9f).coerceIn(1100.dp, 1600.dp).coerceAtMost(available.width),
                            (available.height * 0.9f).coerceIn(800.dp, 1200.dp).coerceAtMost(available.height),
                        )
                    },
                ),
            )
            Window(
                onCloseRequest = closeWindow,
                title = "Maryk - ${session.store.name}",
                icon = appIcon,
                state = sessionWindowState,
            ) {
                LaunchedEffect(session.id) {
                    browserState.connect(session.store)
                }

                LaunchedEffect(browserToShow.value) {
                    if (browserToShow.value == session.id) {
                        window.activate()
                        browserToShow.value = null
                    }
                }

                DisposableEffect(Unit) {
                    onDispose { browserState.disconnect() }
                }

                MenuBar {
                    val storeReady = browserState.activeConnection != null && !browserState.isClosing
                    Menu("File") {
                        Item("Close Window", onClick = closeWindow, shortcut = shortcutClose)
                    }
                    Menu("Data") {
                        Item("Reload Results", onClick = { browserState.refreshBrowser() }, shortcut = shortcutReload, enabled = storeReady)
                        Item("Import data…", onClick = { browserState.requestImportDataDialog() }, enabled = storeReady && browserState.canOpenImportDialog)
                        Item("Export all models…", onClick = { browserState.requestExportAllDialog() }, enabled = storeReady)
                        Item("Export data…", onClick = { browserState.requestExportDataDialog() }, enabled = storeReady)
                    }
                    Menu("Operations") {
                        Item("Migrations…", onClick = { browserState.requestMigrationDialog() }, enabled = storeReady)
                    }
                    Menu("Stores") {
                        Item("New Store", onClick = { openStoreEditor() }, shortcut = shortcutNew)
                        Item("Show Stores", onClick = { showStoresWindow() })
                    }
                }

                BrowserWindowContent(
                    state = browserState,
                    onClose = closeWindow,
                    onEditStore = if (browserState.connectionError != null && storesState.editableStore(session.store.id) != null) {
                        {
                            browserState.requestClose {
                                showStoresWindow()
                                closeBrowserWindow(session)
                                storesState.editableStore(session.store.id)?.let(storesState::openStoreEditor)
                            }
                        }
                    } else null,
                )
            }
        }
    }
}

private fun Frame.activate() {
    extendedState = extendedState and Frame.ICONIFIED.inv()
    toFront()
    requestFocus()
}

private data class BrowserSession(
    val id: String,
    val store: StoreDefinition,
)

@Composable
internal fun <S> BrowserSessionScopes(
    sessions: Iterable<S>,
    sessionId: (S) -> String,
    content: @Composable (S) -> Unit,
) {
    sessions.forEach { session ->
        key(sessionId(session)) {
            content(session)
        }
    }
}

private fun generateSessionId(): String {
    return Uuid.random().toString()
}
