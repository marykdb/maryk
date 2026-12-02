package io.maryk.app

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.maryk.app.config.StoreDefinition
import io.maryk.app.config.StoreKind
import io.maryk.app.config.remoteStoreEndpoint
import io.maryk.app.data.pickDirectory
import io.maryk.app.data.pickFile
import io.maryk.app.state.BrowserState
import io.maryk.app.state.StoresState
import io.maryk.app.ui.DesktopCheckboxOption
import io.maryk.app.ui.DesktopLazyList
import io.maryk.app.ui.DesktopScrollColumn
import io.maryk.app.ui.DiscardChangesDialog
import io.maryk.app.ui.ModalPrimaryButton
import io.maryk.app.ui.ModalSecondaryButton
import io.maryk.app.ui.ModalSurface
import io.maryk.app.ui.browser.Browser
import io.maryk.app.ui.dismissEditorOnEscape
import io.maryk.app.ui.handPointer
import maryk.datastore.shared.runCatchingNonFatal
import kotlin.random.Random

private val denseFieldHeight = 28.dp
private val denseButtonPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
private val denseIconSize = 14.dp
private val denseIconButtonSize = 26.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StoresWindowContent(
    storesState: StoresState,
    openStoreIds: Set<String>,
    onOpenBrowser: (StoreDefinition) -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Stores", style = MaterialTheme.typography.titleLarge) },
                expandedHeight = 54.dp,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                actions = {
                    SmallOutlinedButton(
                        label = "Add store",
                        icon = Icons.Default.Add,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(end = 14.dp),
                        onClick = { storesState.openStoreEditor(null) },
                    )
                }
            )
        }
    ) { padding ->
        Surface(
            modifier = Modifier.fillMaxSize().padding(padding),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                storesState.loadError?.let { error ->
                    Text(error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    OutlinedButton(onClick = storesState::loadStores) { Text("Retry loading stores") }
                }
                if (storesState.stores.isEmpty() && storesState.loadError == null) {
                    EmptyState(
                        title = "No stores yet",
                        message = "Add a local store or connect to a remote store to get started.",
                    )
                } else if (storesState.stores.isNotEmpty()) {
                    DesktopLazyList(
                        scrollDescription = "Scroll saved stores",
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(storesState.stores, key = { it.id }) { store ->
                            StoreRow(
                                store = store,
                                isOpen = openStoreIds.contains(store.id),
                                onOpen = { onOpenBrowser(store) },
                                onEdit = { storesState.openStoreEditor(store) },
                                onRemove = { storesState.requestStoreRemoval(store) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (storesState.showStoreEditor) {
        StoreEditorDialog(storesState)
    }
    storesState.pendingRemovalStore?.let { store ->
        var error by remember(store.id) { mutableStateOf<String?>(null) }
        ModalSurface(onDismiss = { storesState.cancelStoreRemoval() }) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Remove store?", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Remove \"${store.name}\" from the saved connection list? This does not delete store data.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    ModalSecondaryButton(label = "Cancel", onClick = { storesState.cancelStoreRemoval() })
                    Spacer(modifier = Modifier.width(8.dp))
                    ModalPrimaryButton(
                        label = "Remove",
                        onClick = {
                            runCatchingNonFatal { storesState.confirmStoreRemoval() }.onFailure {
                                error = "Could not remove store. ${it.message ?: it::class.simpleName}"
                            }
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserWindowContent(
    state: BrowserState,
    onClose: () -> Unit,
) {
    if (state.isClosing) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Closing store…", style = MaterialTheme.typography.bodyMedium)
        }
    } else {
        Browser(
            state = state,
            onClose = onClose,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StoreRow(
    store: StoreDefinition,
    isOpen: Boolean,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    val connectedColor = MaterialTheme.colorScheme.primary
    var menuOpen by remember { mutableStateOf(false) }
    val actions = if (isOpen) {
        listOf(ContextMenuItem("Close the browser before editing or removing", enabled = false, onClick = {}))
    } else {
        listOf(ContextMenuItem("Edit", onEdit), ContextMenuItem("Remove", onRemove))
    }
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        ContextMenuArea(items = { actions }) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f).handPointer().clickable(
                        onClickLabel = if (isOpen) "Show browser window" else "Open store",
                        onClick = onOpen,
                    ).padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.extraSmall,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Storage,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(6.dp).size(18.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(store.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            "${store.type.label} • ${store.displayLocation()}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (isOpen) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .background(connectedColor, shape = CircleShape)
                                .border(1.dp, connectedColor.copy(alpha = 0.4f), shape = CircleShape),
                        )
                        Text(
                            "Show window",
                            style = MaterialTheme.typography.labelSmall,
                            color = connectedColor,
                        )
                    } else {
                        Text("Open", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Box {
                    IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(36.dp).handPointer()) {
                        Icon(Icons.Default.MoreVert, contentDescription = "Actions for ${store.name}", modifier = Modifier.size(18.dp))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        actions.forEach { action ->
                            DropdownMenuItem(
                                text = { Text(action.label) },
                                enabled = action.enabled,
                                onClick = {
                                    menuOpen = false
                                    action.onClick()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyState(title: String, message: String) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Spacer(modifier = Modifier.height(4.dp))
        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun StoreEditorDialog(storesState: StoresState) {
    val editing = storesState.editingStore
    val name = remember(editing) { TextFieldState(editing?.name.orEmpty()) }
    var type by remember(editing) { mutableStateOf(editing?.type ?: StoreKind.ROCKS_DB) }
    val locations = remember(editing) {
        StoreKind.entries.associateWith { kind -> TextFieldState(editing?.takeIf { it.type == kind }?.directory.orEmpty()) }
    }
    val directory = locations.getValue(type)
    val clusterFile = remember(editing) { TextFieldState(editing?.clusterFile.orEmpty()) }
    val sshHost = remember(editing) { TextFieldState(editing?.sshHost.orEmpty()) }
    val sshUser = remember(editing) { TextFieldState(editing?.sshUser.orEmpty()) }
    val sshPort = remember(editing) { TextFieldState(editing?.sshPort?.toString().orEmpty()) }
    val sshLocalPort = remember(editing) { TextFieldState(editing?.sshLocalPort?.toString().orEmpty()) }
    val sshIdentityFile = remember(editing) { TextFieldState(editing?.sshIdentityFile.orEmpty()) }
    val bearerTokenFile = remember(editing) { TextFieldState(editing?.bearerTokenFile.orEmpty()) }
    val initialUseSsh = editing?.let {
        it.sshHost?.isNotBlank() == true ||
            it.sshUser?.isNotBlank() == true ||
            it.sshPort != null ||
            it.sshLocalPort != null ||
            it.sshIdentityFile?.isNotBlank() == true
    } == true
    var useSsh by remember(editing) { mutableStateOf(initialUseSsh) }
    var error by remember(editing) { mutableStateOf<String?>(null) }
    var discardChanges by remember(editing) { mutableStateOf<(() -> Unit)?>(null) }
    val nameFocusRequester = remember { FocusRequester() }

    fun confirmDismiss(proceed: () -> Unit): Boolean {
        val credentialsChanged = useSsh != initialUseSsh || useSsh && (
            sshHost.text.toString() != editing?.sshHost.orEmpty() ||
                sshUser.text.toString() != editing?.sshUser.orEmpty() ||
                sshPort.text.toString() != editing?.sshPort?.toString().orEmpty() ||
                sshLocalPort.text.toString() != editing?.sshLocalPort?.toString().orEmpty() ||
                sshIdentityFile.text.toString() != editing?.sshIdentityFile.orEmpty()
            )
        val changed = name.text.toString() != editing?.name.orEmpty() ||
            type != (editing?.type ?: StoreKind.ROCKS_DB) ||
            locations.any { (kind, field) ->
                field.text.toString() != editing?.takeIf { it.type == kind }?.directory.orEmpty()
            } ||
            clusterFile.text.toString() != editing?.clusterFile.orEmpty() ||
            bearerTokenFile.text.toString() != editing?.bearerTokenFile.orEmpty() ||
            credentialsChanged
        if (!changed) return false
        discardChanges = proceed
        return true
    }
    fun dismissEditor() {
        if (!confirmDismiss(storesState::closeStoreEditor)) storesState.closeStoreEditor()
    }
    val confirmWindowClose by rememberUpdatedState<(proceed: () -> Unit) -> Boolean>(::confirmDismiss)
    DisposableEffect(storesState) {
        val handler: ((() -> Unit) -> Boolean) = { confirmWindowClose(it) }
        storesState.confirmWindowClose = handler
        onDispose {
            if (storesState.confirmWindowClose === handler) storesState.confirmWindowClose = null
        }
    }

    ModalSurface(onDismiss = ::dismissEditor) {
        LaunchedEffect(editing) { nameFocusRequester.requestFocus() }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dismissEditorOnEscape(::dismissEditor)
                .heightIn(max = 580.dp)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (editing == null) "Add store" else "Edit store", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                SmallIconButton(modifier = Modifier.handPointer(),
                    icon = Icons.Default.Close,
                    contentDescription = "Close",
                    onClick = ::dismissEditor,
                )
            }
            DesktopScrollColumn(
                scrollDescription = "Scroll store settings",
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SmallOutlinedTextField(
                    state = name,
                    label = "Name",
                    modifier = Modifier.fillMaxWidth().focusRequester(nameFocusRequester),
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Store type", style = MaterialTheme.typography.labelMedium)
                    StoreTypeTabs(
                        selected = type,
                        onSelected = { selected ->
                            if (type != selected) {
                                type = selected
                                error = null
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                val locationLabel = when (type) {
                    StoreKind.ROCKS_DB -> "RocksDB directory"
                    StoreKind.FOUNDATION_DB -> "FDB directory path (slash-separated)"
                    StoreKind.REMOTE -> "Remote URL (HTTP or HTTPS)"
                }
                SmallOutlinedTextField(
                    state = directory,
                    label = locationLabel,
                    modifier = Modifier.fillMaxWidth(),
                    onBrowse = if (type == StoreKind.ROCKS_DB) {
                        { pickDirectory("Choose RocksDB directory")?.let(directory::setTextAndPlaceCursorAtEnd) }
                    } else null,
                )
                if (type == StoreKind.FOUNDATION_DB) {
                    SmallOutlinedTextField(
                        state = clusterFile,
                        label = "Cluster file (optional)",
                        modifier = Modifier.fillMaxWidth(),
                        onBrowse = { pickFile("Choose FoundationDB cluster file")?.let(clusterFile::setTextAndPlaceCursorAtEnd) },
                    )
                }
                if (type == StoreKind.REMOTE) {
                    SmallOutlinedTextField(
                        state = bearerTokenFile,
                        label = "Bearer token file (optional)",
                        modifier = Modifier.fillMaxWidth(),
                        onBrowse = { pickFile("Choose bearer token file")?.let(bearerTokenFile::setTextAndPlaceCursorAtEnd) },
                    )
                    DesktopCheckboxOption(
                        label = "Use SSH tunnel",
                        checked = useSsh,
                        onCheckedChange = { enabled ->
                            useSsh = enabled
                            if (enabled) {
                                if (sshHost.text.isBlank()) {
                                    runCatchingNonFatal { remoteStoreEndpoint(directory.text.toString(), useSsh = true) }
                                        .getOrNull()?.suggestedSshHost?.let { sshHost.setTextAndPlaceCursorAtEnd(it) }
                                }
                                if (sshPort.text.isBlank()) {
                                    sshPort.setTextAndPlaceCursorAtEnd("22")
                                }
                            }
                        },
                    )
                    if (useSsh) {
                        SmallOutlinedTextField(
                            state = sshHost,
                            label = "SSH host",
                            modifier = Modifier.fillMaxWidth(),
                        )
                        SmallOutlinedTextField(
                            state = sshUser,
                            label = "SSH user (optional)",
                            modifier = Modifier.fillMaxWidth(),
                        )
                        SmallOutlinedTextField(
                            state = sshPort,
                            label = "SSH port (default 22)",
                            modifier = Modifier.fillMaxWidth(),
                        )
                        SmallOutlinedTextField(
                            state = sshLocalPort,
                            label = "Local port (optional)",
                            modifier = Modifier.fillMaxWidth(),
                        )
                        SmallOutlinedTextField(
                            state = sshIdentityFile,
                            label = "Identity file (optional)",
                            modifier = Modifier.fillMaxWidth(),
                            onBrowse = { pickFile("Choose SSH identity file")?.let(sshIdentityFile::setTextAndPlaceCursorAtEnd) },
                        )
                    }
                }
            }
            error?.let { message ->
                Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ModalSecondaryButton(
                    label = "Cancel",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    onClick = ::dismissEditor,
                )
                ModalPrimaryButton(
                    label = "Save",
                    onClick = {
                        val trimmedName = name.text.toString().trim()
                        val location = directory.text.toString().let { if (type == StoreKind.ROCKS_DB) it else it.trim() }
                        val trimmedSshHost = sshHost.text.toString().trim()
                        val trimmedSshUser = sshUser.text.toString().trim()
                        val trimmedSshPort = sshPort.text.toString().trim()
                        val trimmedSshLocalPort = sshLocalPort.text.toString().trim()
                        val identityPath = sshIdentityFile.text.toString()
                        val tokenPath = bearerTokenFile.text.toString()
                        if (trimmedName.isBlank()) {
                            error = "Name is required."
                            return@ModalPrimaryButton
                        }
                        if (location.isBlank()) {
                            error = if (type == StoreKind.REMOTE) "Remote URL is required." else "Directory is required."
                            return@ModalPrimaryButton
                        }
                        val sshEnabled = type == StoreKind.REMOTE && useSsh
                        if (type == StoreKind.REMOTE) {
                            val endpoint = runCatchingNonFatal { remoteStoreEndpoint(location, sshEnabled) }
                            if (endpoint.isFailure) {
                                error = endpoint.exceptionOrNull()?.message
                                return@ModalPrimaryButton
                            }
                        }
                        val resolvedSshPort = if (sshEnabled) trimmedSshPort.toIntOrNull() else null
                        if (sshEnabled && trimmedSshHost.isBlank()) {
                            error = "SSH host is required."
                            return@ModalPrimaryButton
                        }
                        if (sshEnabled && trimmedSshPort.isNotBlank() && resolvedSshPort == null) {
                            error = "SSH port must be a number."
                            return@ModalPrimaryButton
                        }
                        if (resolvedSshPort != null && resolvedSshPort !in 1..65535) {
                            error = "SSH port must be between 1 and 65535."
                            return@ModalPrimaryButton
                        }
                        val resolvedSshLocalPort = if (sshEnabled) trimmedSshLocalPort.toIntOrNull() else null
                        if (sshEnabled && trimmedSshLocalPort.isNotBlank() && resolvedSshLocalPort == null) {
                            error = "Local port must be a number."
                            return@ModalPrimaryButton
                        }
                        if (resolvedSshLocalPort != null && resolvedSshLocalPort !in 1..65535) {
                            error = "Local port must be between 1 and 65535."
                            return@ModalPrimaryButton
                        }
                        val cluster = if (type == StoreKind.FOUNDATION_DB) clusterFile.text.toString().ifBlank { null } else null
                        val sshHostValue = if (sshEnabled) trimmedSshHost.ifBlank { null } else null
                        val sshUserValue = if (sshEnabled) trimmedSshUser.ifBlank { null } else null
                        val sshIdentityValue = if (sshEnabled) identityPath.ifBlank { null } else null
                        val newStore = StoreDefinition(
                            id = editing?.id ?: generateStoreId(),
                            name = trimmedName,
                            type = type,
                            directory = location,
                            clusterFile = cluster,
                            sshHost = sshHostValue,
                            sshUser = sshUserValue,
                            sshPort = if (sshEnabled) resolvedSshPort else null,
                            sshLocalPort = if (sshEnabled) resolvedSshLocalPort else null,
                            sshIdentityFile = sshIdentityValue,
                            bearerTokenFile = if (type == StoreKind.REMOTE) tokenPath.ifBlank { null } else null,
                        )
                        runCatchingNonFatal { storesState.upsertStore(newStore) }
                            .onSuccess { storesState.closeStoreEditor() }
                            .onFailure { error = "Could not save store. ${it.message ?: it::class.simpleName}" }
                    },
                )
            }
        }
    }
    discardChanges?.let { discard ->
        DiscardChangesDialog(
            message = "Your changes to this connection have not been saved.",
            onKeepEditing = { discardChanges = null },
            onDiscard = {
                discardChanges = null
                discard()
            },
        )
    }
}

@Composable
private fun StoreTypeTabs(
    selected: StoreKind,
    onSelected: (StoreKind) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = MaterialTheme.shapes.small
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .border(1.dp, colors.outline.copy(alpha = 0.35f), shape)
            .padding(2.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StoreTypeTab(
            label = "RocksDB",
            selected = selected == StoreKind.ROCKS_DB,
            onClick = { onSelected(StoreKind.ROCKS_DB) },
            modifier = Modifier.weight(1f),
        )
        StoreTypeTab(
            label = "FoundationDB",
            selected = selected == StoreKind.FOUNDATION_DB,
            onClick = { onSelected(StoreKind.FOUNDATION_DB) },
            modifier = Modifier.weight(1f),
        )
        StoreTypeTab(
            label = "Remote",
            selected = selected == StoreKind.REMOTE,
            onClick = { onSelected(StoreKind.REMOTE) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun StoreTypeTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.extraSmall
    val background = if (selected) colors.primaryContainer else Color.Transparent
    val textColor = if (selected) colors.onPrimaryContainer else colors.onSurface
    Box(
        modifier = modifier
            .height(26.dp)
            .background(background, shape)
            .handPointer().selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = textColor)
    }
}

@Composable
private fun SmallOutlinedButton(
    label: String,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    tint: Color = MaterialTheme.colorScheme.primary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.handPointer(enabled),
        shape = MaterialTheme.shapes.small,
        contentPadding = denseButtonPadding,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = tint),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(denseIconSize))
            Spacer(modifier = Modifier.width(4.dp))
        }
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun SmallIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    modifier: Modifier = Modifier,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.size(denseIconButtonSize).handPointer(enabled),
    ) {
        Icon(icon, contentDescription = contentDescription, tint = tint, modifier = Modifier.size(denseIconSize))
    }
}

@Composable
private fun SmallOutlinedTextField(
    state: TextFieldState,
    label: String? = null,
    placeholder: String? = null,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    onBrowse: (() -> Unit)? = null,
) {
    val shape = MaterialTheme.shapes.small
    val colors = MaterialTheme.colorScheme
    val textStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp)
    var focused by remember { mutableStateOf(false) }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (label != null) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
        Surface(
            shape = shape,
            color = colors.surface,
            tonalElevation = 0.dp,
            modifier = Modifier
                .fillMaxWidth()
                .height(denseFieldHeight)
                .border(
                    if (focused) 2.dp else 1.dp,
                    if (focused) colors.primary else colors.outline.copy(alpha = 0.85f),
                    shape,
                ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(denseFieldHeight)
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (leadingIcon != null) {
                    Icon(leadingIcon, contentDescription = null, modifier = Modifier.size(denseIconSize))
                }
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    BasicTextField(
                        state = state,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        textStyle = textStyle.copy(color = colors.onSurface),
                        modifier = Modifier.fillMaxWidth()
                            .onFocusChanged { focused = it.isFocused }
                            .semantics { label?.let { contentDescription = it } },
                    )
                    if (state.text.isBlank() && placeholder != null) {
                        Text(
                            placeholder,
                            modifier = Modifier.clearAndSetSemantics {},
                            style = textStyle,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                if (onBrowse != null) {
                    SmallIconButton(
                        icon = Icons.Default.FolderOpen,
                        contentDescription = "Browse for ${label?.substringBefore(" (").orEmpty()}",
                        onClick = onBrowse,
                    )
                }
            }
        }
    }
}

private fun generateStoreId(): String {
    val bytes = ByteArray(8)
    repeat(bytes.size) { idx ->
        bytes[idx] = Random.nextInt(0, 256).toByte()
    }
    return bytes.joinToString(separator = "") { byte ->
        (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
    }
}

@Composable
fun MarykTheme(
    useDark: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val darkScheme = darkColorScheme(
        surface = Color(0xFF181E28),
        background = Color(0xFF151B24),
        onSurface = Color(0xFFE8EDF6),
        onSurfaceVariant = Color(0xFFAAB8CD),
        surfaceVariant = Color(0xFF252F3E),
        surfaceContainerLowest = Color(0xFF111721),
        surfaceContainerLow = Color(0xFF1A222E),
        surfaceContainer = Color(0xFF202A38),
        surfaceContainerHigh = Color(0xFF263244),
        surfaceContainerHighest = Color(0xFF2F3D51),
        outline = Color(0xFF8496AE),
        outlineVariant = Color(0xFF3B4A61),
        primary = Color(0xFFA4C1FF),
        onPrimary = Color(0xFF122A50),
        primaryContainer = Color(0xFF293F64),
        onPrimaryContainer = Color(0xFFD9E7FF),
        secondary = Color(0xFFA6BAD6),
        onSecondary = Color(0xFF1A304B),
        secondaryContainer = Color(0xFF25354D),
        onSecondaryContainer = Color(0xFFD5E4F9),
        tertiary = Color(0xFFFFBD76),
        onTertiary = Color(0xFF40260E),
        tertiaryContainer = Color(0xFF4A321A),
        onTertiaryContainer = Color(0xFFFFE2BF),
        error = Color(0xFFFFB3B7),
        onError = Color(0xFF59191F),
        errorContainer = Color(0xFF482930),
        onErrorContainer = Color(0xFFFFDEE0),
    )
    val lightScheme = lightColorScheme(
        surface = Color(0xFFFFFFFF),
        background = Color(0xFFF7F9FC),
        onSurface = Color(0xFF182336),
        onSurfaceVariant = Color(0xFF46566B),
        surfaceVariant = Color(0xFFEDF1F6),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFF7F9FC),
        surfaceContainer = Color(0xFFF0F3F8),
        surfaceContainerHigh = Color(0xFFE8EDF4),
        surfaceContainerHighest = Color(0xFFE0E7F0),
        outline = Color(0xFF748399),
        outlineVariant = Color(0xFFCDD6E2),
        primary = Color(0xFF2856A3),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFE7EFFD),
        onPrimaryContainer = Color(0xFF173D7C),
        secondary = Color(0xFF465B75),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFEAF0F8),
        onSecondaryContainer = Color(0xFF223B58),
        tertiary = Color(0xFF8D5308),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFFFF0D7),
        onTertiaryContainer = Color(0xFF563402),
        error = Color(0xFFAD3138),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFFBE9EA),
        onErrorContainer = Color(0xFF781E24),
    )
    val colorScheme = if (useDark) darkScheme else lightScheme

    MaterialTheme(
        colorScheme = colorScheme,
        shapes = Shapes(
            extraSmall = RoundedCornerShape(3.dp),
            small = RoundedCornerShape(5.dp),
            medium = RoundedCornerShape(6.dp),
            large = RoundedCornerShape(8.dp),
            extraLarge = RoundedCornerShape(8.dp),
        ),
        typography = MaterialTheme.typography.copy(
            bodySmall = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.SansSerif, fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp),
            bodyMedium = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.SansSerif, fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
            labelSmall = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
            labelMedium = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
            titleSmall = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
            titleMedium = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
            titleLarge = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.SansSerif, fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        ),
    ) {
        val scrollbar = LocalScrollbarStyle.current
        val thumb = colorScheme.onSurface
        CompositionLocalProvider(
            LocalContentColor provides colorScheme.onSurface,
            LocalScrollbarStyle provides scrollbar.copy(
                thickness = 6.dp,
                shape = RoundedCornerShape(3.dp),
                unhoverColor = thumb.copy(alpha = 0.48f),
                hoverColor = thumb.copy(alpha = 0.78f),
            ),
            content = content,
        )
    }
}
