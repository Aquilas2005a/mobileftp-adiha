package com.mobileftp.ui.client

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Upload
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.mobileftp.domain.model.ConnectionProfile
import com.mobileftp.domain.model.RemoteFile
import com.mobileftp.ui.components.BreadcrumbBar
import com.mobileftp.ui.components.FileBrowserRow
import com.mobileftp.ui.components.RaycastButton
import com.mobileftp.ui.components.RaycastButtonStyle
import com.mobileftp.ui.components.RaycastCard
import com.mobileftp.ui.components.RaycastInput
import com.mobileftp.ui.theme.LocalRaycastColors
import com.mobileftp.ui.theme.RaycastSpacing
import com.mobileftp.ui.theme.RaycastType
import com.mobileftp.util.ConfigValidators
import java.io.File

@Composable
fun FileBrowserScreen(
    profile: ConnectionProfile,
    reciprocalAccessReady: Boolean,
    onDisconnect: () -> Unit,
    viewModel: FileBrowserViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsState()
    val colors = LocalRaycastColors.current
    val visibleFiles = remember(state.files, state.searchQuery) {
        if (state.searchQuery.isBlank()) state.files
        else state.files.filter { it.name.contains(state.searchQuery.trim(), ignoreCase = true) }
    }

    LaunchedEffect(profile.id) {
        viewModel.load("/")
    }

    val context = androidx.compose.ui.platform.LocalContext.current
    val uploadPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) viewModel.uploadUris(uris, profile.id, profile.chunkCount)
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show()
            viewModel.consumeMessage()
        }
    }

    // System back: leave multi-select, then go up a folder, instead of closing the app.
    BackHandler(enabled = state.multiSelectMode || state.path != "/") {
        if (state.multiSelectMode) viewModel.exitMultiSelect() else viewModel.navigateUp()
    }

    var showContextSheet by remember { mutableStateOf<RemoteFile?>(null) }
    var pendingDelete by remember { mutableStateOf<List<RemoteFile>?>(null) }
    var showRenameDialog by remember { mutableStateOf<RemoteFile?>(null) }
    var showMoveDialog by remember { mutableStateOf<RemoteFile?>(null) }
    var showMkdirDialog by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.Surface)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            RaycastCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = RaycastSpacing.lg, vertical = RaycastSpacing.xs)
            ) {
                Text(
                    text = if (reciprocalAccessReady) {
                        "Appairage MobileFTP actif dans les deux sens : tu parcours le PC ici ; le compagnon PC peut parcourir les fichiers accessibles du téléphone."
                    } else {
                        "Tu parcours les fichiers de cet appareil distant. Pour l’accès automatique dans les deux sens, appaire le compagnon MobileFTP avec son QR."
                    },
                    style = RaycastType.MetaMono.copy(color = colors.TextSecondary)
                )
            }
            // Header — title takes the remaining width (ellipsized) so the action
            // buttons are never pushed off-screen on narrow phones.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = RaycastSpacing.lg, vertical = RaycastSpacing.md),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        profile.name,
                        style = RaycastType.HeadlineMedium.copy(color = colors.TextPrimary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "${profile.username.ifBlank { "anonymous" }}@${profile.host}:${profile.port}",
                        style = RaycastType.LabelMono.copy(color = colors.TextSecondary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                // Sync: re-list the current folder. Disabled while a listing is running,
                // so repeated taps can't stack requests.
                HeaderIconButton(
                    icon = Icons.Filled.Sync,
                    contentDescription = "Synchroniser le dossier",
                    enabled = !state.loading,
                    onClick = { viewModel.refresh() }
                )
                HeaderIconButton(
                    icon = Icons.Filled.CreateNewFolder,
                    contentDescription = "Nouveau dossier",
                    enabled = !state.busy && !state.loading,
                    onClick = { showMkdirDialog = true }
                )
                HeaderIconButton(
                    icon = Icons.Filled.Upload,
                    contentDescription = "Envoyer des fichiers dans ce dossier",
                    enabled = !state.busy && !state.loading,
                    onClick = { uploadPicker.launch(arrayOf("*/*")) }
                )
                HeaderIconButton(
                    icon = Icons.AutoMirrored.Filled.Logout,
                    contentDescription = "Déconnecter",
                    tint = colors.AccentStart,
                    onClick = onDisconnect
                )
            }

            // Breadcrumb
            BreadcrumbBar(
                path = state.path,
                onNavigate = { viewModel.navigate(it) }
            )
            RaycastInput(
                value = state.searchQuery,
                onValueChange = viewModel::setSearchQuery,
                placeholder = "Rechercher dans ce dossier",
                modifier = Modifier.fillMaxWidth().padding(horizontal = RaycastSpacing.lg)
            )
            if (profile.name == "PC MobileFTP" && state.path == "/") {
                Text(
                    "Pour envoyer des fichiers vers le PC, ouvre MobileFTP-Copies puis touche l’icône d’envoi.",
                    style = RaycastType.MetaMono.copy(color = colors.TextSecondary),
                    modifier = Modifier.padding(horizontal = RaycastSpacing.lg, vertical = RaycastSpacing.sm)
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(colors.BorderSubtle)
            )

            // Sort row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = RaycastSpacing.lg, vertical = RaycastSpacing.sm),
                horizontalArrangement = Arrangement.spacedBy(RaycastSpacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = null, tint = colors.TextSecondary, modifier = Modifier.height(16.dp))
                SortChip("Nom", state.sortField == SortField.NAME) { viewModel.setSort(SortField.NAME) }
                SortChip("Taille", state.sortField == SortField.SIZE) { viewModel.setSort(SortField.SIZE) }
                SortChip("Date", state.sortField == SortField.DATE) { viewModel.setSort(SortField.DATE) }
                Box(modifier = Modifier.weight(1f))
                Text(
                    "${visibleFiles.size} fichier(s)",
                    style = RaycastType.MetaMono.copy(color = colors.TextTertiary)
                )
            }

            Text(
                state.listingStatus,
                style = RaycastType.MetaMono.copy(
                    color = when {
                        state.error != null -> colors.AccentStart
                        state.loading -> colors.AccentBlue
                        else -> colors.TextSecondary
                    }
                ),
                modifier = Modifier.fillMaxWidth().padding(horizontal = RaycastSpacing.lg, vertical = 2.dp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            if (state.loading || state.busy) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                    color = colors.AccentBlue,
                    trackColor = colors.BorderSubtle
                )
            }

            state.error?.let { err ->
                RaycastCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = RaycastSpacing.lg, vertical = RaycastSpacing.sm),
                    background = colors.AccentStart.copy(alpha = 0.10f)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(RaycastSpacing.sm)
                    ) {
                        Text(
                            err,
                            style = RaycastType.BodySmall.copy(color = colors.AccentStart),
                            modifier = Modifier.weight(1f)
                        )
                        RaycastButton(
                            text = "Réessayer",
                            onClick = { viewModel.refresh() },
                            style = RaycastButtonStyle.Secondary,
                            enabled = !state.loading
                        )
                    }
                }
            }

            // File list
            if (state.loading && state.files.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Chargement…", style = RaycastType.BodyMedium.copy(color = colors.TextSecondary))
                }
            } else if (state.files.isEmpty() && state.error == null) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Dossier vide", style = RaycastType.BodyMedium.copy(color = colors.TextTertiary))
                }
            } else if (visibleFiles.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Aucun fichier ne correspond à la recherche.", style = RaycastType.BodyMedium.copy(color = colors.TextTertiary))
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 88.dp)
                ) {
                    items(visibleFiles, key = { it.path }) { file ->
                        FileBrowserRow(
                            file = file,
                            selected = file.path in state.selected,
                            multiSelectMode = state.multiSelectMode,
                            onClick = {
                                if (state.multiSelectMode) viewModel.toggleSelect(file)
                                else if (file.isDirectory) viewModel.navigateInto(file)
                                else showContextSheet = file
                            },
                            onLongPress = {
                                if (state.multiSelectMode) viewModel.toggleSelect(file)
                                else showContextSheet = file
                            }
                        )
                    }
                }
            }
        }

        // Multi-select FAB row
        AnimatedVisibility(
            visible = state.multiSelectMode,
            enter = slideInVertically { it },
            exit = slideOutVertically { it },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            MultiSelectBar(
                count = state.selected.size,
                busy = state.busy,
                onDownload = {
                    viewModel.downloadSelected(downloadDir(), profile.id, profile.chunkCount)
                },
                onDelete = {
                    val toDelete = state.files.filter { it.path in state.selected }
                    if (toDelete.isNotEmpty()) pendingDelete = toDelete
                },
                onCancel = { viewModel.exitMultiSelect() }
            )
        }
    }

    showContextSheet?.let { file ->
        val sheetState = rememberModalBottomSheetState()
        ModalBottomSheet(
            onDismissRequest = { showContextSheet = null },
            sheetState = sheetState,
            containerColor = colors.SurfaceElevated
        ) {
            ContextMenu(
                file = file,
                onDownload = {
                    val target = File(downloadDir(), file.name).absolutePath
                    if (!file.isDirectory) {
                        viewModel.exitMultiSelect()
                        viewModel.downloadSingle(profile.id, file, target, profile.chunkCount)
                    }
                    showContextSheet = null
                },
                onRename = {
                    showRenameDialog = file
                    showContextSheet = null
                },
                onMove = {
                    showMoveDialog = file
                    showContextSheet = null
                },
                onDelete = {
                    pendingDelete = listOf(file)
                    showContextSheet = null
                }
            )
        }
    }

    pendingDelete?.let { files ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = colors.SurfaceElevated,
            titleContentColor = colors.TextPrimary,
            textContentColor = colors.TextSecondary,
            title = {
                Text(
                    if (files.size == 1) "Supprimer ${files.first().name} ?" else "Supprimer ${files.size} éléments ?",
                    style = RaycastType.HeadlineMedium
                )
            },
            text = { Text("Cette action est irréversible.", style = RaycastType.BodySmall) },
            confirmButton = {
                RaycastButton(
                    text = "Supprimer",
                    onClick = {
                        viewModel.delete(files)
                        pendingDelete = null
                    },
                    style = RaycastButtonStyle.Destructive
                )
            },
            dismissButton = {
                RaycastButton(text = "Annuler", onClick = { pendingDelete = null }, style = RaycastButtonStyle.Secondary)
            }
        )
    }

    if (showMkdirDialog) {
        InputDialog(
            title = "Nouveau dossier",
            placeholder = "Nom du dossier",
            existingNames = state.files.map { it.name }.toSet(),
            onDismiss = { showMkdirDialog = false },
            onConfirm = { name ->
                viewModel.mkdir(name)
                showMkdirDialog = false
            }
        )
    }

    showRenameDialog?.let { file ->
        InputDialog(
            title = "Renommer ${file.name}",
            placeholder = "Nouveau nom",
            initial = file.name,
            existingNames = state.files.map { it.name }.toSet() - file.name,
            onDismiss = { showRenameDialog = null },
            onConfirm = { newName ->
                viewModel.rename(file, newName)
                showRenameDialog = null
            }
        )
    }

    showMoveDialog?.let { file ->
        MoveDialog(
            file = file,
            initialDirectory = file.path.substringBeforeLast('/', "/").ifBlank { "/" },
            onDismiss = { showMoveDialog = null },
            onConfirm = { directory ->
                viewModel.move(file, directory)
                showMoveDialog = null
            }
        )
    }
}

@Composable
private fun SortChip(label: String, active: Boolean, onClick: () -> Unit) {
    val colors = LocalRaycastColors.current
    Box(
        modifier = Modifier
            .background(
                if (active) colors.AccentBlue.copy(alpha = 0.15f) else colors.SurfaceCard,
                androidx.compose.foundation.shape.RoundedCornerShape(6.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(
            label,
            style = RaycastType.LabelMono.copy(color = if (active) colors.AccentBlue else colors.TextSecondary)
        )
    }
}

@Composable
private fun MultiSelectBar(
    count: Int,
    busy: Boolean,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
    onCancel: () -> Unit
) {
    val colors = LocalRaycastColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(RaycastSpacing.lg)
            .background(colors.SurfaceElevated, androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
            .padding(RaycastSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RaycastSpacing.sm)
    ) {
        Icon(
            Icons.Filled.Close,
            contentDescription = "Annuler",
            tint = colors.TextSecondary,
            modifier = Modifier.clickable(onClick = onCancel).height(20.dp)
        )
        Text(
            "$count selected",
            style = RaycastType.LabelMono.copy(color = colors.TextPrimary),
            modifier = Modifier.weight(1f)
        )
        RaycastButton(
            text = "Télécharger",
            onClick = onDownload,
            enabled = !busy && count > 0,
            style = RaycastButtonStyle.Primary,
            leading = { Icon(Icons.Filled.Download, null, modifier = Modifier.size(14.dp)) }
        )
        RaycastButton(
            text = "Supprimer",
            onClick = onDelete,
            enabled = !busy && count > 0,
            style = RaycastButtonStyle.Destructive,
            leading = { Icon(Icons.Filled.Delete, null, modifier = Modifier.size(14.dp)) }
        )
    }
}

@Composable
private fun ContextMenu(
    file: RemoteFile,
    onDownload: () -> Unit,
    onRename: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = LocalRaycastColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(RaycastSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(RaycastSpacing.sm)
    ) {
        Text(file.name, style = RaycastType.HeadlineMedium.copy(color = colors.TextPrimary))
        Text(file.path, style = RaycastType.MetaMono.copy(color = colors.TextTertiary))
        if (!file.isDirectory) {
            RaycastButton(
                text = "Télécharger",
                onClick = onDownload,
                style = RaycastButtonStyle.Primary,
                modifier = Modifier.fillMaxWidth()
            )
        }
        RaycastButton(
            text = "Renommer",
            onClick = onRename,
            style = RaycastButtonStyle.Secondary,
            modifier = Modifier.fillMaxWidth()
        )
        RaycastButton(
            text = "Déplacer vers…",
            onClick = onMove,
            style = RaycastButtonStyle.Secondary,
            modifier = Modifier.fillMaxWidth()
        )
        RaycastButton(
            text = "Supprimer",
            onClick = onDelete,
            style = RaycastButtonStyle.Destructive,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun MoveDialog(
    file: RemoteFile,
    initialDirectory: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    val colors = LocalRaycastColors.current
    var directory by remember(file.path) { mutableStateOf(initialDirectory) }
    val invalid = directory.isBlank() || directory.split('/').any { it == ".." }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.SurfaceElevated,
        titleContentColor = colors.TextPrimary,
        textContentColor = colors.TextSecondary,
        title = { Text("Déplacer ${file.name}", style = RaycastType.HeadlineMedium, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Saisis le chemin FTP du dossier de destination.", style = RaycastType.BodySmall)
                RaycastInput(
                    value = directory,
                    onValueChange = { directory = it },
                    placeholder = "/Documents",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    error = if (invalid) "Chemin invalide ou contenant '..'." else null
                )
            }
        },
        confirmButton = {
            RaycastButton(
                text = "Déplacer",
                onClick = { onConfirm(directory) },
                enabled = !invalid,
                style = RaycastButtonStyle.Primary
            )
        },
        dismissButton = {
            RaycastButton(text = "Annuler", onClick = onDismiss, style = RaycastButtonStyle.Secondary)
        }
    )
}

@Composable
private fun InputDialog(
    title: String,
    placeholder: String,
    initial: String = "",
    existingNames: Set<String> = emptySet(),
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    val colors = LocalRaycastColors.current
    var text by remember { mutableStateOf(initial) }
    var touched by remember { mutableStateOf(false) }
    val error = ConfigValidators.validateRemoteName(text)
        ?: if (text.trim() in existingNames) "Un élément portant ce nom existe déjà" else null
    val unchanged = text.trim() == initial
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.SurfaceElevated,
        titleContentColor = colors.TextPrimary,
        title = { Text(title, style = RaycastType.HeadlineMedium, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            RaycastInput(
                value = text,
                onValueChange = { text = it; touched = true },
                placeholder = placeholder,
                imeAction = ImeAction.Done,
                error = if (touched) error else null,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            RaycastButton(
                text = "OK",
                onClick = { onConfirm(text.trim()) },
                enabled = error == null && !unchanged,
                style = RaycastButtonStyle.Primary
            )
        },
        dismissButton = {
            RaycastButton(text = "Annuler", onClick = onDismiss, style = RaycastButtonStyle.Secondary)
        }
    )
}

@Composable
private fun HeaderIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    tint: androidx.compose.ui.graphics.Color = LocalRaycastColors.current.TextPrimary
) {
    val colors = LocalRaycastColors.current
    Box(
        modifier = Modifier
            .size(40.dp)
            .background(colors.SurfaceCard, androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) tint else tint.copy(alpha = 0.35f),
            modifier = Modifier.size(20.dp)
        )
    }
}

/** Public Downloads/MobileFTP — created lazily by the ViewModel, off the UI thread. */
private fun downloadDir(): File = File(
    android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
    "MobileFTP"
)
