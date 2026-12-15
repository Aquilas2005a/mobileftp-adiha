package com.mobileftp.ui.transfers

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import android.webkit.MimeTypeMap
import java.io.File
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.mobileftp.domain.model.ChunkProgress
import com.mobileftp.domain.model.ChunkState
import com.mobileftp.domain.model.TransferJob
import com.mobileftp.ui.components.RaycastButton
import com.mobileftp.ui.components.RaycastButtonStyle
import com.mobileftp.ui.components.TransferCard
import com.mobileftp.ui.theme.LocalRaycastColors
import com.mobileftp.ui.theme.RaycastSpacing
import com.mobileftp.ui.theme.RaycastType
import com.mobileftp.util.HumanReadableUtils

@Composable
fun TransferQueueScreen(
    viewModel: TransferQueueViewModel = hiltViewModel()
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val state by viewModel.state.collectAsState()
    val colors = LocalRaycastColors.current

    val totalActive = state.active.size
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.Surface),
        contentPadding = PaddingValues(RaycastSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(RaycastSpacing.md)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text("Transferts", style = RaycastType.DisplayLarge.copy(color = colors.TextPrimary))
                    Text("File des transferts", style = RaycastType.LabelMono.copy(color = colors.TextSecondary))
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.AccentBlue.copy(alpha = 0.15f))
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(
                        "$totalActive en cours · ${HumanReadableUtils.bytesPerSecond(state.totalSpeedBps)}",
                        style = RaycastType.LabelMono.copy(color = colors.AccentBlue)
                    )
                }
            }
        }

        if (state.active.isEmpty() && state.pending.isEmpty() && state.completed.isEmpty()) {
            item { EmptyState() }
        }

        if (state.active.isNotEmpty()) {
            item { SectionHeader("EN COURS", state.active.size) }
            items(state.active, key = { it.id }) { job ->
                TransferRow(job = job, viewModel = viewModel, isActive = true)
            }
        }

        if (state.pending.isNotEmpty()) {
            item { SectionHeader("EN ATTENTE", state.pending.size) }
            items(state.pending, key = { it.id }) { job ->
                TransferRow(
                    job = job,
                    viewModel = viewModel,
                    isActive = false
                )
            }
        }

        if (state.completed.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "HISTORIQUE DES TRANSFERTS · ${state.completed.size}",
                        modifier = Modifier.weight(1f),
                        style = RaycastType.LabelMono.copy(color = colors.TextSecondary)
                    )
                    RaycastButton(
                        text = "Effacer l’historique",
                        onClick = { viewModel.clearFinished() },
                        style = RaycastButtonStyle.Secondary
                    )
                }
            }
            val availableDownloads = state.completed.filter {
                it.state == com.mobileftp.domain.model.TransferState.COMPLETED &&
                    it.direction == com.mobileftp.domain.model.TransferDirection.DOWNLOAD &&
                    File(it.localPath).isFile
            }
            val otherFinished = state.completed - availableDownloads.toSet()
            if (availableDownloads.isNotEmpty()) {
                item { SectionHeader("FICHIERS DISPONIBLES SUR LE TÉLÉPHONE", availableDownloads.size) }
                items(availableDownloads, key = { "download-${it.id}" }) { job ->
                    TransferRow(
                        job = job,
                        viewModel = viewModel,
                        isActive = false,
                        onOpen = { openDownloadedFile(context, job) },
                        onReveal = { showDownloadedFolder(context, File(job.localPath)) }
                    )
                }
            }
            if (otherFinished.isNotEmpty()) {
                item { SectionHeader("AUTRES TRANSFERTS TERMINÉS", otherFinished.size) }
                items(otherFinished, key = { "finished-${it.id}" }) { job ->
                    TransferRow(job = job, viewModel = viewModel, isActive = false)
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(label: String, count: Int) {
    val colors = LocalRaycastColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = RaycastSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(label, style = RaycastType.LabelMono.copy(color = colors.TextSecondary))
        Text("$count", style = RaycastType.LabelMono.copy(color = colors.TextTertiary))
    }
}

@Composable
private fun TransferRow(
    job: TransferJob,
    viewModel: TransferQueueViewModel,
    isActive: Boolean,
    onOpen: (() -> Unit)? = null,
    onReveal: (() -> Unit)? = null
) {
    val chunks by viewModel.observeChunks(job.id).collectAsState(initial = emptyList())
    val chunkProgress = chunks.map {
        ChunkProgress(
            index = it.index,
            state = it.state,
            transferredBytes = it.transferredBytes,
            totalBytes = it.endOffset - it.startOffset,
            speedBytesPerSec = it.speedBytesPerSec
        )
    }
    val totalSpeed = chunkProgress.filter { it.state == ChunkState.ACTIVE }.sumOf { it.speedBytesPerSec }
    val eta = if (totalSpeed > 0L) {
        val remaining = (job.totalBytes - job.transferredBytes).coerceAtLeast(0L)
        (remaining * 1000L) / totalSpeed
    } else 0L
    Column {
        TransferCard(
            job = job,
            chunks = chunkProgress,
            speedBps = totalSpeed,
            etaMillis = eta
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = RaycastSpacing.xs),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (onOpen != null && job.direction == com.mobileftp.domain.model.TransferDirection.DOWNLOAD &&
                job.state == com.mobileftp.domain.model.TransferState.COMPLETED) {
                RaycastButton(
                    text = "Ouvrir",
                    onClick = onOpen,
                    style = RaycastButtonStyle.Primary
                )
            }
            if (onReveal != null && job.direction == com.mobileftp.domain.model.TransferDirection.DOWNLOAD &&
                job.state == com.mobileftp.domain.model.TransferState.COMPLETED) {
                RaycastButton(
                    text = "Afficher le dossier",
                    onClick = onReveal,
                    style = RaycastButtonStyle.Secondary
                )
            }
            if (isActive) {
                RaycastButton(
                    text = "Annuler",
                    onClick = { viewModel.cancel(job.id) },
                    style = RaycastButtonStyle.Destructive
                )
            } else {
                if (job.state == com.mobileftp.domain.model.TransferState.FAILED ||
                    job.state == com.mobileftp.domain.model.TransferState.PAUSED) {
                    RaycastButton(
                        text = "Réessayer",
                        onClick = { viewModel.retry(job.id) },
                        style = RaycastButtonStyle.Primary
                    )
                }
                RaycastButton(
                    text = "Retirer",
                    onClick = { viewModel.delete(job.id) },
                    style = RaycastButtonStyle.Secondary
                )
            }
        }
    }
}

private fun openDownloadedFile(context: android.content.Context, job: TransferJob) {
    val file = File(job.localPath)
    if (!file.isFile) {
        android.widget.Toast.makeText(context, "Le fichier téléchargé est introuvable.", android.widget.Toast.LENGTH_SHORT).show()
        return
    }
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val mime = context.contentResolver.getType(uri)
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
            ?: "*/*"
        context.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.onFailure { error ->
        val message = if (error is ActivityNotFoundException)
            "Aucune application ne peut ouvrir ce type de fichier."
        else "Impossible d’ouvrir le fichier : ${error.localizedMessage ?: "erreur inconnue"}"
        android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
    }
}

private fun showDownloadedFolder(context: android.content.Context, file: File) {
    val directory = file.parentFile
    if (directory == null || !directory.isDirectory) {
        android.widget.Toast.makeText(context, "Le dossier du téléchargement est introuvable.", android.widget.Toast.LENGTH_SHORT).show()
        return
    }
    val documentUri = runCatching {
        val relative = directory.relativeTo(android.os.Environment.getExternalStorageDirectory()).invariantSeparatorsPath
        DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:$relative"
        )
    }.getOrNull()
    if (documentUri != null) {
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(documentUri, DocumentsContract.Document.MIME_TYPE_DIR)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (viewIntent.resolveActivity(context.packageManager) != null) {
            runCatching { context.startActivity(viewIntent) }
                .onSuccess { return }
        }
    }
    // Use Android's document picker as a reliable fallback, opened at Download/MobileFTP.
    val picker = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        if (documentUri != null) putExtra(DocumentsContract.EXTRA_INITIAL_URI, documentUri)
    }
    runCatching { context.startActivity(picker) }
        .onFailure {
            android.widget.Toast.makeText(context, "Dossier des fichiers : ${directory.absolutePath}", android.widget.Toast.LENGTH_LONG).show()
        }
}

@Composable
private fun EmptyState() {
    val colors = LocalRaycastColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 64.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(RaycastSpacing.md)
    ) {
        Icon(
            Icons.Filled.Bolt,
            contentDescription = null,
            tint = colors.AccentStart,
            modifier = Modifier.size(32.dp)
        )
        Text("Aucun transfert pour le moment", style = RaycastType.BodyMedium.copy(color = colors.TextSecondary))
        Text(
            "Parcourez les fichiers dans l’onglet Appareils pour démarrer un transfert",
            style = RaycastType.MetaMono.copy(color = colors.TextTertiary)
        )
    }
}
