package com.mobileftp.ui.client

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileftp.data.repository.FtpClientRepository
import com.mobileftp.domain.model.RemoteFile
import com.mobileftp.domain.usecase.DownloadFileUseCase
import com.mobileftp.domain.usecase.ListDirectoryUseCase
import com.mobileftp.domain.usecase.UploadFileUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.mobileftp.util.FtpClientException
import com.mobileftp.util.FtpErrors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject

enum class SortField { NAME, SIZE, DATE }
enum class SortOrder { ASC, DESC }

data class FileBrowserState(
    val path: String = "/",
    val files: List<RemoteFile> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val selected: Set<String> = emptySet(),
    val multiSelectMode: Boolean = false,
    val sortField: SortField = SortField.NAME,
    val sortOrder: SortOrder = SortOrder.ASC,
    val searchQuery: String = "",
    val refreshing: Boolean = false,
    /** Persistent status for the most recent remote-directory listing. */
    val listingStatus: String = "",
    /** True while mkdir / rename / delete is running. */
    val busy: Boolean = false,
    /** One-shot message (operation result) shown as a Toast. */
    val message: String? = null
)

@HiltViewModel
class FileBrowserViewModel @Inject constructor(
    private val listUseCase: ListDirectoryUseCase,
    private val downloadUseCase: DownloadFileUseCase,
    private val uploadUseCase: UploadFileUseCase,
    private val clientRepo: FtpClientRepository,
    @ApplicationContext private val context: Context
) : ViewModel() {

    private val _state = MutableStateFlow(FileBrowserState())
    val state: StateFlow<FileBrowserState> = _state.asStateFlow()

    private var loadJob: Job? = null

    /**
     * Loads [path]. Any in-flight load is cancelled first: previously each tap
     * (folder row, breadcrumb, refresh) started another listing in parallel and
     * whichever finished last won, so the list could show a different folder
     * than the breadcrumb and pile up pooled connections.
     */
    fun load(path: String, isRefresh: Boolean = false) {
        loadJob?.cancel()
        val previousPath = _state.value.path
        val hadListing = _state.value.files.isNotEmpty() || previousPath != path
        loadJob = viewModelScope.launch {
            _state.value = _state.value.copy(
                path = path,
                loading = true,
                refreshing = isRefresh,
                error = null,
                listingStatus = "Lecture de ${path.ifBlank { "/" }}…"
            )
            val result = listUseCase(path)
            ensureActive()
            result.onSuccess { list ->
                _state.value = _state.value.copy(
                    loading = false,
                    refreshing = false,
                    files = sort(list, _state.value.sortField, _state.value.sortOrder),
                    selected = emptySet(),
                    multiSelectMode = false,
                    listingStatus = if (list.isEmpty()) {
                        "Listage terminé : dossier vide (${path.ifBlank { "/" }})."
                    } else {
                        "Listage terminé : ${list.size} élément(s) dans ${path.ifBlank { "/" }}."
                    }
                )
            }.onFailure {
                if (it is CancellationException) throw it
                _state.value = _state.value.copy(
                    // Keep the breadcrumb in sync with the list still on screen.
                    path = if (hadListing && previousPath != path) previousPath else path,
                    loading = false,
                    refreshing = false,
                    error = FtpErrors.describe(it),
                    listingStatus = "Échec du listage de ${path.ifBlank { "/" }} : ${FtpErrors.describe(it)}"
                )
            }
        }
    }

    /** Re-list the current folder. Taps while a refresh is already running are ignored. */
    fun refresh() {
        if (_state.value.refreshing) return
        load(_state.value.path, isRefresh = true)
    }

    fun consumeMessage() {
        _state.value = _state.value.copy(message = null)
    }

    fun navigate(path: String) = load(path)

    fun navigateInto(file: RemoteFile) {
        if (file.isDirectory) load(file.path)
    }

    fun navigateUp() {
        val parent = parentPath(_state.value.path)
        load(parent)
    }

    fun toggleSelect(file: RemoteFile) {
        val cur = _state.value.selected.toMutableSet()
        if (cur.contains(file.path)) cur.remove(file.path) else cur.add(file.path)
        _state.value = _state.value.copy(selected = cur, multiSelectMode = cur.isNotEmpty())
    }

    fun enterMultiSelect(file: RemoteFile) {
        _state.value = _state.value.copy(multiSelectMode = true, selected = setOf(file.path))
    }

    fun exitMultiSelect() {
        _state.value = _state.value.copy(multiSelectMode = false, selected = emptySet())
    }

    fun setSort(field: SortField) {
        val newOrder = if (_state.value.sortField == field && _state.value.sortOrder == SortOrder.ASC)
            SortOrder.DESC else SortOrder.ASC
        _state.value = _state.value.copy(
            sortField = field,
            sortOrder = newOrder,
            files = sort(_state.value.files, field, newOrder)
        )
    }

    fun setSearchQuery(query: String) {
        _state.value = _state.value.copy(searchQuery = query)
    }

    fun move(file: RemoteFile, destinationDirectory: String) {
        val directory = destinationDirectory.trim().ifBlank { "/" }.let {
            if (it.startsWith("/")) it else "/$it"
        }.replace(Regex("/{2,}"), "/").trimEnd('/').ifBlank { "/" }
        if (file.isDirectory && directory.startsWith(file.path.trimEnd('/') + "/")) {
            _state.value = _state.value.copy(message = "Un dossier ne peut pas être déplacé dans lui-même.")
            return
        }
        val destination = if (directory == "/") "/${file.name}" else "$directory/${file.name}"
        if (destination == file.path) {
            _state.value = _state.value.copy(message = "Le fichier est déjà dans ce dossier.")
            return
        }
        runOperation("Déplacement terminé : ${file.name}") {
            clientRepo.move(file.path, destination)
        }
    }

    fun mkdir(name: String) = runOperation("Folder created") {
        clientRepo.mkdir(_state.value.path, name.trim())
    }

    fun rename(file: RemoteFile, newName: String) = runOperation("Renamed to ${newName.trim()}") {
        clientRepo.rename(_state.value.path, file.name, newName.trim())
    }

    fun delete(files: List<RemoteFile>) = runOperation(
        if (files.size == 1) "Deleted ${files.first().name}" else "Deleted ${files.size} items"
    ) {
        // Keep going on individual failures, then report the first one.
        val failures = files.mapNotNull { f -> runCatching { clientRepo.delete(f) }.exceptionOrNull() }
        if (failures.isNotEmpty()) {
            throw FtpClientException(
                "${failures.size} of ${files.size} could not be deleted: ${FtpErrors.describe(failures.first())}"
            )
        }
    }

    /**
     * Runs a remote file operation one at a time. Failures used to be swallowed
     * by runCatching, so a rejected mkdir/rename/delete looked like it "did nothing".
     */
    private fun runOperation(successMessage: String, block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.value = _state.value.copy(busy = true)
        viewModelScope.launch {
            val result = runCatching { block() }
            _state.value = _state.value.copy(
                busy = false,
                message = result.fold({ successMessage }, { FtpErrors.describe(it) }),
                multiSelectMode = if (result.isSuccess) false else _state.value.multiSelectMode,
                selected = if (result.isSuccess) emptySet() else _state.value.selected
            )
            load(_state.value.path, isRefresh = true)
        }
    }

    fun downloadSelected(profileId: Long, chunkCount: Int) {
        val targetFiles = _state.value.files.filter { it.path in _state.value.selected && !it.isDirectory }
        if (targetFiles.isEmpty()) {
            _state.value = _state.value.copy(message = "Sélectionne au moins un fichier (le téléchargement des dossiers n’est pas disponible).")
            return
        }
        exitMultiSelect()
        viewModelScope.launch {
            val result = runCatching {
                val localDir = withContext(Dispatchers.IO) { prepareDownloadDirectory() }
                targetFiles.forEach { remote ->
                    val localFile = File(localDir, remote.name)
                    downloadUseCase(profileId, remote, localFile.absolutePath, chunkCount)
                }
                localDir
            }
            _state.value = _state.value.copy(
                message = result.fold(
                    { directory -> "${targetFiles.size} téléchargement(s) ajouté(s). Destination : ${directory.absolutePath}" },
                    { "Échec du téléchargement : ${FtpErrors.describe(it)}" }
                )
            )
        }
    }

    fun downloadSingle(profileId: Long, file: RemoteFile, chunkCount: Int) {
        viewModelScope.launch {
            val result = runCatching {
                val directory = withContext(Dispatchers.IO) { prepareDownloadDirectory() }
                val localPath = File(directory, file.name).absolutePath
                downloadUseCase(profileId, file, localPath, chunkCount)
                directory
            }
            _state.value = _state.value.copy(
                message = result.fold(
                    { directory -> "${file.name} ajouté aux transferts. Destination : ${directory.absolutePath}" },
                    { "Échec du téléchargement : ${FtpErrors.describe(it)}" }
                )
            )
        }
    }

    /** Prefer the shared Downloads folder when Android grants access; otherwise use app-scoped storage. */
    private fun prepareDownloadDirectory(): File {
        val publicDirectory = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "MobileFTP"
        )
        val canWritePublicStorage = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
        if (canWritePublicStorage && ensureDirectory(publicDirectory)) return publicDirectory

        val appDownloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.filesDir, Environment.DIRECTORY_DOWNLOADS)
        val fallback = File(appDownloads, "MobileFTP")
        if (ensureDirectory(fallback)) return fallback

        throw FtpClientException("Impossible de créer le dossier de téléchargement MobileFTP.")
    }

    private fun ensureDirectory(directory: File): Boolean =
        (directory.isDirectory || directory.mkdirs()) && directory.isDirectory

    fun uploadFiles(files: List<File>, profileId: Long, chunkCount: Int) {
        viewModelScope.launch {
            val targetPath = _state.value.path
            runCatching { files.forEach { f -> uploadUseCase(profileId, f, targetPath, 1) } }
                .onSuccess { _state.value = _state.value.copy(message = "Envoi ajouté à Transferts.") }
                .onFailure { _state.value = _state.value.copy(message = "Envoi impossible : ${FtpErrors.describe(it)}") }
        }
    }

    /** Copies picker URIs to app-private staging, then queues uploads to the open remote folder. */
    fun uploadUris(uris: List<Uri>, profileId: Long, chunkCount: Int) {
        val targetPath = _state.value.path
        if (_state.value.busy) return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true, message = null)
            val queued = mutableSetOf<File>()
            try {
                val staged = withContext(Dispatchers.IO) {
                    val root = File(context.cacheDir, UPLOAD_STAGING_DIR).apply { mkdirs() }
                    uris.map { uri ->
                        val displayName = context.contentResolver.query(
                            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                        )?.use { cursor ->
                            if (cursor.moveToFirst()) cursor.getString(0) else null
                        } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "fichier"
                        val safeName = displayName.substringAfterLast('/').substringAfterLast('\\')
                            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                            .ifBlank { "fichier" }
                        val itemDir = File(root, UUID.randomUUID().toString()).apply { mkdirs() }
                        val target = File(itemDir, safeName)
                        val input = context.contentResolver.openInputStream(uri)
                            ?: throw FtpClientException("Impossible de lire $displayName")
                        input.use { source -> target.outputStream().use { output -> source.copyTo(output) } }
                        target
                    }
                }
                staged.forEach { file ->
                    uploadUseCase(profileId, file, targetPath, 1)
                    queued += file
                }
                _state.value = _state.value.copy(
                    busy = false,
                    message = "${queued.size} envoi(s) ajouté(s) à Transferts."
                )
            } catch (error: Exception) {
                withContext(Dispatchers.IO) {
                    // Queued files belong to their workers; remove only staged files not queued.
                    val root = File(context.cacheDir, UPLOAD_STAGING_DIR)
                    root.listFiles()?.forEach { dir ->
                        val stagedFile = dir.listFiles()?.firstOrNull()
                        if (stagedFile != null && stagedFile !in queued) dir.deleteRecursively()
                    }
                }
                _state.value = _state.value.copy(
                    busy = false,
                    message = "Envoi impossible : ${FtpErrors.describe(error)}"
                )
            }
        }
    }

    companion object {
        const val UPLOAD_STAGING_DIR = "mobileftp-upload-staging"
    }

    private fun parentPath(path: String): String {
        if (path == "/" || path.isBlank()) return "/"
        val trimmed = path.trimEnd('/')
        val idx = trimmed.lastIndexOf('/')
        return if (idx <= 0) "/" else trimmed.substring(0, idx)
    }

    private fun sort(list: List<RemoteFile>, field: SortField, order: SortOrder): List<RemoteFile> {
        val cmp: Comparator<RemoteFile> = when (field) {
            SortField.NAME -> compareBy { it.name.lowercase() }
            SortField.SIZE -> compareBy { it.size }
            SortField.DATE -> compareBy { it.modifiedTimestamp }
        }
        // Folders always first
        val withFolders = compareByDescending<RemoteFile> { it.isDirectory }.then(cmp)
        val sorted = list.sortedWith(withFolders)
        return if (order == SortOrder.DESC) sorted.reversed().sortedByDescending { it.isDirectory } else sorted
    }
}
