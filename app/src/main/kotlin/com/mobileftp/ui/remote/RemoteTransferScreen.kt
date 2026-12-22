package com.mobileftp.ui.remote

import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.mobileftp.remote.RemoteEntry
import java.io.File
import java.text.DecimalFormat

@Composable
fun RemoteTransferScreen(viewModel: RemoteTransferViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var duration by remember { mutableStateOf(30) }
    var durationMenu by remember { mutableStateOf(false) }
    var showQr by remember { mutableStateOf(false) }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) viewModel.startShare(uris, duration)
    }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { code ->
            viewModel.setInviteInput(code)
            viewModel.connect(code)
        }
    }
    val scanOptions = remember {
        ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("Scanne une invitation MobileFTP")
            setBeepEnabled(false)
            setCaptureActivity(com.mobileftp.ui.client.PortraitCaptureActivity::class.java)
            setOrientationLocked(true)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("Transfert à distance", style = androidx.compose.material3.MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text("Envoie une invitation à une personne de confiance. Elle ne donne accès qu’aux fichiers partagés.", style = androidx.compose.material3.MaterialTheme.typography.bodyMedium)
        }
        item {
            Card(colors = CardDefaults.cardColors()) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Partager depuis Android", fontWeight = FontWeight.Bold)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { durationMenu = true }, enabled = !state.sharing) {
                            Text("Durée : $duration min")
                        }
                        DropdownMenu(expanded = durationMenu, onDismissRequest = { durationMenu = false }) {
                            listOf(10, 30, 60).forEach { minutes ->
                                DropdownMenuItem(text = { Text("$minutes minutes") }, onClick = { duration = minutes; durationMenu = false })
                            }
                        }
                        Button(onClick = { pickFiles.launch(arrayOf("*/*")) }, enabled = !state.sharing) {
                            Icon(Icons.Filled.FolderOpen, contentDescription = null)
                            Text(if (state.pickedCount == 0) " Choisir et partager" else " ${state.pickedCount} fichier(s)")
                        }
                    }
                    Text("L’accès Android à distance est en lecture seule et ne porte que sur les fichiers choisis.", style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                    if (state.sharing) {
                        OutlinedButton(onClick = viewModel::stopShare, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Filled.Stop, contentDescription = null)
                            Text(" Arrêter le partage")
                        }
                    }
                    if (state.invite.isNotBlank()) {
                        Text("Invitation à usage unique", fontWeight = FontWeight.SemiBold)
                        Text(state.invite, modifier = Modifier.fillMaxWidth().background(androidx.compose.material3.MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)).padding(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { clipboard.setText(AnnotatedString(state.invite)) }) { Text("Copier le code") }
                            OutlinedButton(onClick = { showQr = !showQr }) {
                                Icon(Icons.Filled.QrCode2, contentDescription = null)
                                Text(if (showQr) " Masquer QR" else " Afficher QR")
                            }
                        }
                        if (showQr) InviteQr(state.invite)
                    }
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors()) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Recevoir sur Android", fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = state.inviteInput,
                        onValueChange = viewModel::setInviteInput,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Code d’invitation reçu") },
                        minLines = 2,
                        enabled = !state.connected && !state.connecting
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { scanner.launch(scanOptions) }, enabled = !state.connected && !state.connecting) {
                            Icon(Icons.Filled.QrCode2, contentDescription = null)
                            Text(" Scanner")
                        }
                        Button(onClick = { viewModel.connect() }, enabled = !state.connected && !state.connecting) {
                            if (state.connecting) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text(if (state.connecting) " Connexion…" else " Se connecter")
                        }
                        if (state.connected) OutlinedButton(onClick = viewModel::disconnect) { Text("Déconnecter") }
                    }
                    if (state.connected) RemoteBrowser(state, viewModel)
                    if (state.progressLabel.isNotBlank()) {
                        LinearProgressIndicator(progress = { state.progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        Text(state.progressLabel, style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                    }
                    Text("Dossier de réception : ${state.receivedFolder}", style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                    if (state.receivedFiles.isNotEmpty()) {
                        Text("Fichiers reçus", fontWeight = FontWeight.SemiBold)
                        state.receivedFiles.takeLast(8).forEach { file ->
                            TextButton(onClick = { openReceivedFile(context, file) }) {
                                Text("Ouvrir ${file.name}")
                            }
                        }
                    }
                }
            }
        }
        item {
            Text(state.status, style = androidx.compose.material3.MaterialTheme.typography.bodyMedium)
        }
    }

    state.pendingApproval?.let { name ->
        AlertDialog(
            onDismissRequest = { viewModel.answerApproval(false) },
            title = { Text("Demande de transfert") },
            text = { Text("« $name » demande à recevoir les fichiers que tu as choisis. Accepter le transfert en lecture seule ?") },
            confirmButton = { TextButton(onClick = { viewModel.answerApproval(true) }) { Text("Accepter") } },
            dismissButton = { TextButton(onClick = { viewModel.answerApproval(false) }) { Text("Refuser") } }
        )
    }
}

@Composable
private fun RemoteBrowser(state: RemoteTransferState, viewModel: RemoteTransferViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (state.currentPath.isNotBlank()) {
                OutlinedButton(onClick = { viewModel.loadEntries(state.currentPath.substringBeforeLast('/', "")) }) {
                    Icon(Icons.Filled.ArrowBack, contentDescription = null)
                    Text(" Dossier parent")
                }
            }
            Text("/${state.currentPath}", fontWeight = FontWeight.SemiBold)
        }
        state.entries.forEach { entry ->
            RemoteEntryRow(entry, entry.path in state.selectedPaths, viewModel)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = viewModel::downloadSelected, enabled = state.selectedPaths.isNotEmpty() && !state.transferring) {
                Icon(Icons.Filled.CloudDownload, contentDescription = null)
                Text(" Télécharger la sélection")
            }
            OutlinedButton(onClick = viewModel::stopTransfer, enabled = state.connected) {
                Icon(Icons.Filled.Stop, contentDescription = null)
                Text(" Arrêter")
            }
            OutlinedButton(onClick = viewModel::resume, enabled = state.connected && state.progressLabel == "Arrêt demandé" && !state.transferring) { Text("Reprendre") }
        }
    }
}

@Composable
private fun RemoteEntryRow(entry: RemoteEntry, checked: Boolean, viewModel: RemoteTransferViewModel) {
    Row(
        modifier = Modifier.fillMaxWidth().background(androidx.compose.material3.MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (entry.directory) {
            Text("📁 ${entry.name}", modifier = Modifier.weight(1f).clickable { viewModel.loadEntries(entry.path) }.padding(10.dp))
        } else {
            Checkbox(checked = checked, onCheckedChange = { viewModel.toggleSelected(entry.path) })
            Text(entry.name, modifier = Modifier.weight(1f).clickable { viewModel.toggleSelected(entry.path) }, maxLines = 2)
            Text(formatBytes(entry.size), style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun InviteQr(code: String) {
    val bitmap = remember(code) {
        val matrix = QRCodeWriter().encode(code, BarcodeFormat.QR_CODE, 540, 540)
        android.graphics.Bitmap.createBitmap(matrix.width, matrix.height, android.graphics.Bitmap.Config.ARGB_8888).also { image ->
            for (x in 0 until matrix.width) for (y in 0 until matrix.height) {
                image.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
            }
        }
    }
    Image(bitmap.asImageBitmap(), contentDescription = "QR d’invitation MobileFTP", modifier = Modifier.fillMaxWidth().height(260.dp))
}

private fun openReceivedFile(context: android.content.Context, file: File) {
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val extension = file.extension.lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, "Ouvrir avec"))
    }.onFailure {
        android.widget.Toast.makeText(context, "Ouverture impossible : ${it.message}", android.widget.Toast.LENGTH_LONG).show()
    }
}

private fun formatBytes(value: Long): String {
    if (value < 1024) return "$value o"
    val units = listOf("Ko", "Mo", "Go", "To")
    var size = value.toDouble()
    var unit = -1
    while (size >= 1024 && unit < units.lastIndex) { size /= 1024; unit++ }
    return "${DecimalFormat("0.0").format(size)} ${units[unit]}"
}
