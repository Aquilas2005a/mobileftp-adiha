package com.mobileftp.ui.client

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileftp.data.local.SettingsStore
import com.mobileftp.data.repository.ConnectionProfileRepository
import com.mobileftp.data.repository.FtpClientRepository
import com.mobileftp.data.repository.FtpServerRepository
import com.mobileftp.data.repository.ServerStatus
import com.mobileftp.domain.model.ConnectionProfile
import com.mobileftp.service.FtpServerService
import com.mobileftp.util.FtpsIdentityStore
import com.mobileftp.domain.usecase.ConnectClientUseCase
import com.mobileftp.util.NetworkUtils
import com.mobileftp.util.ConfigValidators
import com.mobileftp.util.FtpErrors
import com.mobileftp.util.DevicePairingQr
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.security.SecureRandom
import javax.inject.Inject

data class ClientScreenState(
    val profiles: List<ConnectionProfile> = emptyList(),
    /** Id of the profile currently connecting, or null. Only that card shows "Connecting…". */
    val connectingProfileId: Long? = null,
    val connectedProfile: ConnectionProfile? = null,
    val error: String? = null,
    val showSheet: Boolean = false,
    val editingProfile: ConnectionProfile? = null,
    /** True while the connection editor is saving — blocks duplicate inserts from repeated taps. */
    val saving: Boolean = false,
    /** Error shown inside the connection editor (e.g. database failure). */
    val sheetError: String? = null,
    /** Profile waiting for the user to confirm deletion. */
    val pendingDelete: ConnectionProfile? = null,
    val pendingTlsTrust: PendingTlsTrust? = null,
    val reciprocalAccessReady: Boolean = false
) {
    val connecting: Boolean get() = connectingProfileId != null
}

data class PendingTlsTrust(val profile: ConnectionProfile, val fingerprint: String)

@HiltViewModel
class ClientViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val profileRepo: ConnectionProfileRepository,
    private val clientRepo: FtpClientRepository,
    private val connectUseCase: ConnectClientUseCase,
    private val settingsStore: SettingsStore,
    private val serverRepo: FtpServerRepository
) : ViewModel() {

    val profiles: StateFlow<List<ConnectionProfile>> =
        profileRepo.observeAll().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    val connectedProfile: StateFlow<ConnectionProfile?> = clientRepo.connectedProfile

    private val _state = MutableStateFlow(ClientScreenState())
    val state: StateFlow<ClientScreenState> = _state.asStateFlow()

    private var connectJob: Job? = null
    private var pairedServerStartedBySession = false

    fun connect(profile: ConnectionProfile) {
        // Ignore repeated taps while a connection attempt is running.
        if (connectJob?.isActive == true) return
        connectJob = viewModelScope.launch {
            _state.value = _state.value.copy(connectingProfileId = profile.id, error = null, reciprocalAccessReady = false)
            if (profile.ftps && profile.tlsFingerprint.isBlank()) {
                runCatching { clientRepo.discoverTlsFingerprint(profile) }
                    .onSuccess { fingerprint ->
                        _state.value = _state.value.copy(
                            connectingProfileId = null,
                            pendingTlsTrust = PendingTlsTrust(profile, fingerprint)
                        )
                    }
                    .onFailure { error ->
                        _state.value = _state.value.copy(
                            connectingProfileId = null,
                            error = FtpErrors.describe(error, profile)
                        )
                    }
                return@launch
            }
            val result = runCatching {
                connectUseCase(profile).getOrThrow()
                configureReturnAccessIfSupported(profile)
            }
            _state.value = _state.value.copy(
                connectingProfileId = null,
                error = result.exceptionOrNull()?.let { FtpErrors.describe(it, profile) },
                reciprocalAccessReady = result.getOrDefault(false)
            )
        }
    }

    fun confirmTlsTrust() {
        val pending = _state.value.pendingTlsTrust ?: return
        if (connectJob?.isActive == true) return
        val trustedProfile = pending.profile.copy(tlsFingerprint = pending.fingerprint)
        _state.value = _state.value.copy(pendingTlsTrust = null, connectingProfileId = trustedProfile.id, error = null, reciprocalAccessReady = false)
        connectJob = viewModelScope.launch {
            runCatching {
                val id = profileRepo.upsert(trustedProfile)
                val saved = trustedProfile.copy(id = id)
                connectUseCase(saved).getOrThrow()
                configureReturnAccessIfSupported(saved)
            }.onFailure { error ->
                _state.value = _state.value.copy(error = FtpErrors.describe(error, trustedProfile))
            }.onSuccess { reciprocal ->
                _state.value = _state.value.copy(reciprocalAccessReady = reciprocal)
            }
            _state.value = _state.value.copy(connectingProfileId = null)
        }
    }

    fun cancelTlsTrust() {
        _state.value = _state.value.copy(pendingTlsTrust = null)
    }

    /** Scan-to-pair: validate the FTPS pin, save the profile, then connect immediately. */
    fun pairFromQr(contents: String) {
        if (connectJob?.isActive == true) return
        val profile = runCatching { DevicePairingQr.parse(contents) }
            .getOrElse { error ->
                _state.value = _state.value.copy(error = error.message ?: "Code QR invalide.")
                return
            }
        connectJob = viewModelScope.launch {
            _state.value = _state.value.copy(connectingProfileId = -1L, error = null, reciprocalAccessReady = false)
            runCatching {
                val id = profileRepo.upsert(profile)
                connectUseCase(profile.copy(id = id)).getOrThrow()
                configureReturnAccessIfSupported(profile)
            }.onFailure { error ->
                val prefix = if (clientRepo.connectedProfile.value != null)
                    "Connecté au PC, mais l’accès retour vers le téléphone n’a pas pu être configuré : "
                else ""
                _state.value = _state.value.copy(error = prefix + FtpErrors.describe(error, profile))
            }.onSuccess { reciprocal ->
                _state.value = _state.value.copy(reciprocalAccessReady = reciprocal)
            }
            _state.value = _state.value.copy(connectingProfileId = null)
        }
    }

    /** QR is optional: any manually saved FTPS profile is paired if the peer is our PC companion. */
    private suspend fun configureReturnAccessIfSupported(profile: ConnectionProfile): Boolean {
        if (!profile.ftps || !clientRepo.isMobileFtpCompanion()) return false
        publishPhoneReturnPath()
        return true
    }

    fun disconnect() {
        viewModelScope.launch {
            runCatching { clientRepo.disconnect() }
            _state.value = _state.value.copy(reciprocalAccessReady = false)
            if (pairedServerStartedBySession) {
                FtpServerService.stop(context)
                pairedServerStartedBySession = false
            }
        }
    }

    /** Starts Android FTPS and sends its endpoint through the already paired PC session. */
    private suspend fun publishPhoneReturnPath() {
        var config = settingsStore.serverConfigFlow.first()
        val runningSecure = serverRepo.status.value == ServerStatus.RUNNING &&
            serverRepo.config.value.ftpsEnabled && serverRepo.config.value.password.isNotBlank()
        if (!runningSecure) {
            if (serverRepo.status.value == ServerStatus.RUNNING || serverRepo.status.value == ServerStatus.ERROR) {
                FtpServerService.stop(context)
                withTimeout(10_000L) {
                    serverRepo.status.first { it == ServerStatus.STOPPED }
                }
            }
            if (!config.ftpsEnabled || config.password.isBlank()) {
                val passwordBytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
                val generatedPassword = android.util.Base64.encodeToString(
                    passwordBytes,
                    android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
                )
                config = config.copy(
                    username = config.username.ifBlank { "mobile" },
                    password = generatedPassword,
                    ftpsEnabled = true,
                    anonymousAccess = false
                )
                settingsStore.saveServerConfig(config)
            }
            FtpServerService.start(context)
            withTimeout(20_000L) {
                serverRepo.status.first { it == ServerStatus.RUNNING || it == ServerStatus.ERROR }
            }
            if (serverRepo.status.value != ServerStatus.RUNNING) {
                error(serverRepo.lastError.value ?: "Le serveur FTPS du téléphone n’a pas démarré.")
            }
            pairedServerStartedBySession = true
        } else {
            config = serverRepo.config.value
        }

        val host = NetworkUtils.primaryLanIpv4(context)
            ?: error("Adresse locale du téléphone introuvable. Connecte les deux appareils au même Wi-Fi ou hotspot.")
        val endpoint = JSONObject()
            .put("version", 1)
            .put("host", host)
            .put("port", config.port)
            .put("username", config.username)
            .put("password", config.password)
            .put("fingerprint", FtpsIdentityStore.sha256Fingerprint(context).replace(":", ""))
            .put("read_only", config.readOnly)
            .toString()
            .toByteArray(Charsets.UTF_8)
        clientRepo.publishPairedEndpoint(endpoint)
    }

    fun dismissError() {
        _state.value = _state.value.copy(error = null)
    }

    /**
     * Validates and persists [profile]. Previously each tap on Save launched
     * another insert, so double-tapping created duplicate profiles, and a DB
     * error crashed the app.
     */
    fun saveProfile(profile: ConnectionProfile) {
        if (_state.value.saving) return
        val invalid = validate(profile)
        if (invalid != null) {
            _state.value = _state.value.copy(sheetError = invalid)
            return
        }
        _state.value = _state.value.copy(saving = true, sheetError = null)
        viewModelScope.launch {
            runCatching { profileRepo.upsert(profile) }
                .onSuccess {
                    _state.value = _state.value.copy(
                        saving = false,
                        showSheet = false,
                        editingProfile = null,
                        sheetError = null
                    )
                }
                .onFailure {
                    _state.value = _state.value.copy(
                        saving = false,
                        sheetError = "Could not save: ${it.message ?: it.javaClass.simpleName}"
                    )
                }
        }
    }

    fun requestDelete(profile: ConnectionProfile) {
        _state.value = _state.value.copy(pendingDelete = profile)
    }

    fun cancelDelete() {
        _state.value = _state.value.copy(pendingDelete = null)
    }

    fun confirmDelete() {
        val profile = _state.value.pendingDelete ?: return
        _state.value = _state.value.copy(pendingDelete = null)
        viewModelScope.launch {
            runCatching { profileRepo.delete(profile) }
                .onFailure {
                    _state.value = _state.value.copy(error = "Could not delete: ${it.message}")
                }
        }
    }

    fun openSheet(existing: ConnectionProfile? = null) {
        if (_state.value.showSheet) return
        _state.value = _state.value.copy(showSheet = true, editingProfile = existing, sheetError = null)
    }

    fun closeSheet() {
        // Don't drop the sheet mid-save; the save result closes it.
        if (_state.value.saving) return
        _state.value = _state.value.copy(showSheet = false, editingProfile = null, sheetError = null)
    }

    private fun validate(p: ConnectionProfile): String? =
        ConfigValidators.validateProfileName(p.name)
            ?: ConfigValidators.validateHost(p.host)
            ?: ConfigValidators.validatePort(p.port.toString())
            ?: ConfigValidators.validateClientUsername(p.username)
            ?: ConfigValidators.validateClientPassword(p.password)
            ?: ConfigValidators.validateChunks(p.chunkCount.toString())
}
