package com.mobileftp.ui.remote

import android.app.Application
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mobileftp.BuildConfig
import com.mobileftp.remote.RemoteEntry
import com.mobileftp.remote.RemoteGuestSession
import com.mobileftp.remote.RemoteTransferService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File

data class RemoteTransferState(
    val server: String = BuildConfig.REMOTE_SIGNALING_URL,
    val serverKey: String = BuildConfig.REMOTE_SERVER_KEY,
    val invite: String = "",
    val inviteInput: String = "",
    val pickedCount: Int = 0,
    val sharing: Boolean = false,
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val transferring: Boolean = false,
    val entries: List<RemoteEntry> = emptyList(),
    val currentPath: String = "",
    val selectedPaths: Set<String> = emptySet(),
    val pendingApproval: String? = null,
    val status: String = "Prêt. Le service MobileFTP est configuré; la connexion directe dépend du réseau.",
    val progress: Float = 0f,
    val progressLabel: String = "",
    val receivedFiles: List<File> = emptyList(),
    val receivedFolder: String = ""
)

class RemoteTransferViewModel(application: Application) : AndroidViewModel(application) {
    private val service = RemoteTransferService(application.applicationContext)
    private val _state = MutableStateFlow(RemoteTransferState())
    val state: StateFlow<RemoteTransferState> = _state.asStateFlow()
    private var shareJob: Job? = null
    private var connectJob: Job? = null
    private var downloadJob: Job? = null
    private var guest: RemoteGuestSession? = null
    private var approval: CompletableDeferred<Boolean>? = null
    private var pendingPaths: List<String> = emptyList()

    init {
        val folder = File(application.getExternalFilesDir("Download"), "MobileFTP")
        folder.mkdirs()
        _state.update { it.copy(receivedFolder = folder.absolutePath, receivedFiles = folder.listFiles()?.filter(File::isFile).orEmpty()) }
    }

    fun setServer(value: String) = _state.update { it.copy(server = value) }
    fun setServerKey(value: String) = _state.update { it.copy(serverKey = value) }
    fun setInviteInput(value: String) = _state.update { it.copy(inviteInput = value) }

    fun startShare(uris: List<Uri>, durationMinutes: Int) {
        if (shareJob?.isActive == true) return
        if (uris.isEmpty()) {
            _state.update { it.copy(status = "Choisis au moins un fichier avant de créer l’invitation.") }
            return
        }
        uris.forEach { uri ->
            runCatching {
                getApplication<Application>().contentResolver.takePersistableUriPermission(
                    uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
        _state.update { it.copy(sharing = true, invite = "", pickedCount = uris.size, status = "Création de l’invitation…") }
        shareJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                service.host(
                    server = _state.value.server.trim(),
                    serverKey = _state.value.serverKey,
                    uris = uris,
                    durationSeconds = durationMinutes * 60L,
                    onInvite = { code -> _state.update { it.copy(invite = code, status = "Invitation prête. Envoie le code ou le QR au destinataire.") } },
                    approve = { name -> requestApproval(name) },
                    onStatus = { message -> _state.update { it.copy(status = message) } }
                )
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(status = "Partage arrêté. Une nouvelle invitation sera nécessaire pour reprendre.") }
                throw cancelled
            } catch (error: Exception) {
                _state.update { it.copy(status = error.message ?: "Partage impossible.") }
            } finally {
                _state.update { it.copy(sharing = false, pendingApproval = null) }
                approval = null
            }
        }
    }

    private suspend fun requestApproval(name: String): Boolean {
        val gate = CompletableDeferred<Boolean>()
        approval = gate
        _state.update { it.copy(pendingApproval = name, status = "Demande de connexion reçue de $name.") }
        return try {
            withTimeout(240_000) { gate.await() }
        } finally {
            if (approval === gate) approval = null
            _state.update { it.copy(pendingApproval = null) }
        }
    }

    fun answerApproval(accepted: Boolean) {
        approval?.complete(accepted)
        _state.update { it.copy(pendingApproval = null, status = if (accepted) "Demande acceptée. Connexion WebRTC en cours…" else "Demande refusée.") }
    }

    fun stopShare() {
        shareJob?.cancel()
        _state.update { it.copy(status = "Arrêt du partage…", pendingApproval = null) }
        approval?.cancel()
    }

    fun connect(code: String = _state.value.inviteInput) {
        if (connectJob?.isActive == true || guest != null) return
        val cleaned = code.trim()
        if (cleaned.isBlank()) {
            _state.update { it.copy(status = "Colle ou scanne une invitation MobileFTP.") }
            return
        }
        _state.update { it.copy(inviteInput = cleaned, connecting = true, connected = false, entries = emptyList(), status = "Connexion au partageur…") }
        connectJob = viewModelScope.launch {
            try {
                val session = withContext(Dispatchers.IO) {
                    RemoteGuestSession.connect(
                        getApplication(), cleaned,
                        "${Build.MANUFACTURER} ${Build.MODEL}".trim()
                    )
                }
                guest = session
                _state.update { it.copy(connected = true, connecting = false, status = "Connecté. Lecture des fichiers partagés…") }
                loadEntries("")
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(connecting = false, status = "Connexion annulée.") }
                throw cancelled
            } catch (error: Exception) {
                _state.update { it.copy(connecting = false, connected = false, status = error.message ?: "Connexion impossible.") }
            }
        }
    }

    fun loadEntries(path: String) {
        val active = guest ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val entries = active.list(path)
                _state.update { it.copy(entries = entries, currentPath = path, selectedPaths = emptySet(), status = "${entries.size} élément(s) dans ${path.ifBlank { "/" }}.") }
            } catch (error: Exception) {
                _state.update { it.copy(status = error.message ?: "Lecture du dossier impossible.") }
            }
        }
    }

    fun toggleSelected(path: String) {
        _state.update { current ->
            val selection = current.selectedPaths.toMutableSet()
            if (!selection.add(path)) selection.remove(path)
            current.copy(selectedPaths = selection)
        }
    }

    fun downloadSelected() = download(pendingPaths = _state.value.selectedPaths.toList())

    fun resume() {
        if (! _state.value.connected) {
            _state.update { it.copy(status = "Pour reprendre, demande une nouvelle invitation, reconnecte-toi puis touche Reprendre.") }
            return
        }
        download(pendingPaths)
    }

    private fun download(pendingPaths: List<String>) {
        if (pendingPaths.isEmpty()) {
            _state.update { it.copy(status = "Sélectionne au moins un fichier à recevoir.") }
            return
        }
        val active = guest ?: run {
            _state.update { it.copy(status = "Reconnecte-toi avec une nouvelle invitation pour reprendre.") }
            return
        }
        if (downloadJob?.isActive == true) return
        this.pendingPaths = pendingPaths
        _state.update { it.copy(transferring = true) }
        downloadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val remaining = this@RemoteTransferViewModel.pendingPaths.toMutableList()
                for (path in remaining.toList()) {
                    _state.update { it.copy(progress = 0f, progressLabel = "Préparation : $path", status = "Réception de $path…") }
                    val file = active.download(path) { received, total ->
                        val percent = if (total <= 0) 0f else received.toFloat() / total.toFloat()
                        _state.update { it.copy(progress = percent, progressLabel = "${(percent * 100).toInt()} % · $path") }
                    }
                    this@RemoteTransferViewModel.pendingPaths = this@RemoteTransferViewModel.pendingPaths - path
                    _state.update { it.copy(receivedFiles = it.receivedFiles + file, status = "Fichier reçu et vérifié : ${file.name}") }
                }
                _state.update { it.copy(progress = 1f, progressLabel = "Transfert terminé", status = "Réception terminée; SHA-256 vérifié.") }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(status = "Transfert arrêté. Le fichier partiel est conservé; nouvelle invitation requise pour reprendre.") }
                throw cancelled
            } catch (error: Exception) {
                _state.update { it.copy(status = error.message ?: "Réception impossible.") }
            } finally {
                _state.update { it.copy(transferring = false) }
            }
        }
    }

    fun stopTransfer() {
        downloadJob?.cancel()
        val old = guest
        guest = null
        viewModelScope.launch(Dispatchers.IO) { runCatching { old?.close() } }
        _state.update { it.copy(connected = false, connecting = false, progressLabel = "Arrêt demandé", status = "Arrêt demandé. Le partiel reste disponible après une nouvelle invitation.") }
    }

    fun disconnect() {
        val old = guest
        guest = null
        viewModelScope.launch(Dispatchers.IO) { runCatching { old?.close() } }
        _state.update { it.copy(connected = false, connecting = false, entries = emptyList(), status = "Déconnecté.") }
    }

    override fun onCleared() {
        shareJob?.cancel()
        connectJob?.cancel()
        downloadJob?.cancel()
        val old = guest
        guest = null
        viewModelScope.launch(Dispatchers.IO) { runCatching { old?.close() } }
        super.onCleared()
    }
}
