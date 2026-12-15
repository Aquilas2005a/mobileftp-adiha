package com.mobileftp.data.repository

import android.content.Context
import android.util.Log
import com.mobileftp.domain.model.ServerConfig
import com.mobileftp.util.StorageUtils
import com.mobileftp.util.FtpsIdentityStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.ftpserver.DataConnectionConfigurationFactory
import org.apache.ftpserver.FtpServer
import org.apache.ftpserver.FtpServerFactory
import org.apache.ftpserver.ftplet.Authority
import org.apache.ftpserver.ftplet.Ftplet
import org.apache.ftpserver.ftplet.FtpException
import org.apache.ftpserver.listener.ListenerFactory
import org.apache.ftpserver.ssl.SslConfigurationFactory
import org.apache.ftpserver.usermanager.PropertiesUserManagerFactory
import org.apache.ftpserver.usermanager.SaltedPasswordEncryptor
import org.apache.ftpserver.usermanager.impl.BaseUser
import org.apache.ftpserver.usermanager.impl.ConcurrentLoginPermission
import org.apache.ftpserver.usermanager.impl.WritePermission
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

enum class ServerStatus { STOPPED, STARTING, RUNNING, ERROR }

data class ConnectedClient(
    val sessionId: String,
    val ip: String,
    val username: String,
    val connectedAt: Long,
    /** Latest FTP command from this client, e.g. "LIST" or "RETR movie.mp4". */
    val lastCommand: String? = null,
    val lastActivityAt: Long = connectedAt,
    /** Upload or download running on this session right now, if any. */
    val currentTransfer: ServerTransfer? = null
)

@Singleton
class FtpServerRepository @Inject constructor(
    @ApplicationContext private val context: Context
) {
    @Volatile
    private var ftpServer: FtpServer? = null

    /**
     * Serialises start/stop. Without it, tapping Start repeatedly (or Start
     * then Stop quickly) ran several start() calls in parallel: they raced to
     * bind the same port, one failed with "Address already in use", and the
     * service tore itself down into the ERROR state.
     */
    private val lifecycleMutex = Mutex()

    private val _status = MutableStateFlow(ServerStatus.STOPPED)
    val status: StateFlow<ServerStatus> = _status.asStateFlow()

    private val _config = MutableStateFlow(ServerConfig())
    val config: StateFlow<ServerConfig> = _config.asStateFlow()

    private val _bytesTransferred = MutableStateFlow(0L)
    val bytesTransferred: StateFlow<Long> = _bytesTransferred.asStateFlow()

    private val _connectedClients = MutableStateFlow<List<ConnectedClient>>(emptyList())
    val connectedClients: StateFlow<List<ConnectedClient>> = _connectedClients.asStateFlow()

    private val _transfers = MutableStateFlow<List<ServerTransfer>>(emptyList())
    /** Active server-side transfers first, then the most recent finished ones. */
    val transfers: StateFlow<List<ServerTransfer>> = _transfers.asStateFlow()

    private val _lastListing = MutableStateFlow<ListingEvent?>(null)
    val lastListing: StateFlow<ListingEvent?> = _lastListing.asStateFlow()

    private val activity = ServerActivityTracker(
        historyFile = File(context.filesDir, "server-transfer-history.json")
    )
    private val publishScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var publishJob: Job? = null

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    suspend fun start(config: ServerConfig): Result<Unit> = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock { startLocked(config) }
    }

    private fun startLocked(config: ServerConfig): Result<Unit> =
        runCatching {
            stopInternal()
            _status.value = ServerStatus.STARTING
            _config.value = config

            val rootDir = resolveRoot(config)
            if (!rootDir.exists()) rootDir.mkdirs()

            val serverFactory = FtpServerFactory()
            val listenerFactory = ListenerFactory().apply {
                port = config.port
                idleTimeout = 300
                if (config.ftpsEnabled) {
                    val ssl = SslConfigurationFactory().apply {
                        keystoreFile = FtpsIdentityStore.ensure(context)
                        keystorePassword = FtpsIdentityStore.password()
                        keyPassword = FtpsIdentityStore.password()
                        keystoreType = "PKCS12"
                        keystoreAlgorithm = javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()
                        keyAlias = "mobileftp-server"
                        setSslProtocol("TLSv1.2")
                    }
                    sslConfiguration = ssl.createSslConfiguration()
                    setImplicitSsl(false) // Explicit FTPS (AUTH TLS); plain FTP remains available.
                }
                // Previously the PASV range from the config screen was never applied.
                if (config.pasvPortStart in 1024..65535 && config.pasvPortEnd >= config.pasvPortStart) {
                    dataConnectionConfiguration = DataConnectionConfigurationFactory().apply {
                        passivePorts = "${config.pasvPortStart}-${config.pasvPortEnd.coerceAtMost(65535)}"
                    }.createDataConnectionConfiguration()
                }
            }
            serverFactory.addListener("default", listenerFactory.createListener())

            val userMgrFactory = PropertiesUserManagerFactory().apply {
                passwordEncryptor = SaltedPasswordEncryptor()
            }
            val userManager = userMgrFactory.createUserManager()
            val authorities: List<Authority> = buildList {
                if (!config.readOnly) add(WritePermission())
                add(ConcurrentLoginPermission(config.maxConnections, config.maxConnectionsPerIp))
            }
            val user = BaseUser().apply {
                name = config.username
                password = config.password
                homeDirectory = rootDir.absolutePath
                this.authorities = authorities
                maxIdleTime = 300
            }
            try { userManager.save(user) } catch (e: FtpException) { _lastError.value = e.message }

            if (config.anonymousAccess) {
                val anon = BaseUser().apply {
                    name = "anonymous"
                    password = ""
                    homeDirectory = rootDir.absolutePath
                    this.authorities = authorities
                }
                try { userManager.save(anon) } catch (e: FtpException) { _lastError.value = e.message }
            }
            serverFactory.userManager = userManager

            // Client activity: the ftplet sees connections, commands and transfer
            // start/end; the file system wrapper counts bytes while they flow.
            serverFactory.ftplets = mutableMapOf<String, Ftplet>("stats" to ServerStatsFtplet(activity))
            serverFactory.fileSystem = TrackingFileSystemFactory(activity)

            val server = serverFactory.createServer()
            server.start()
            ftpServer = server
            startPublishing()
            _status.value = ServerStatus.RUNNING
            _lastError.value = null
        }.onFailure {
            ftpServer?.let { s -> runCatching { s.stop() } }
            ftpServer = null
            _status.value = ServerStatus.ERROR
            _lastError.value = friendlyStartError(it, config)
        }

    suspend fun stop(): Result<Unit> = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock { runCatching { stopInternal() } }
    }

    private fun friendlyStartError(t: Throwable, config: ServerConfig): String {
        val chain = generateSequence(t) { it.cause }.toList()
        return when {
            chain.any { it is java.net.BindException } ->
                "Port ${config.port} is already in use. Choose another port."
            chain.any { it is SecurityException || it.message?.contains("EACCES") == true } ->
                "Permission denied for port ${config.port}. Use a port between 1024 and 65535."
            chain.any { it.message?.contains("DefaultSsl.configure", ignoreCase = true) == true } ->
                "Échec de configuration TLS : ${chain.drop(1).firstNotNullOfOrNull { it.message } ?: "erreur de certificat"}"
            else -> t.message ?: t.javaClass.simpleName
        }
    }

    private fun stopInternal() {
        ftpServer?.let {
            runCatching { it.stop() }
        }
        ftpServer = null
        publishJob?.cancel()
        publishJob = null
        activity.clearSessions()
        publish()
        _status.value = ServerStatus.STOPPED
    }

    fun resetCounters() {
        activity.resetCounters()
        publish()
    }

    /**
     * Pushes the tracker's state to the flows a few times a second. Bytes arrive
     * per network chunk, far too often to emit each one to the UI.
     */
    private fun startPublishing() {
        publishJob?.cancel()
        publishJob = publishScope.launch {
            while (isActive) {
                publish()
                delay(PUBLISH_INTERVAL_MS)
            }
        }
    }

    // Synchronized so a tick that raced with stop() can't overwrite the cleared state.
    @Synchronized
    private fun publish() {
        val snap = activity.snapshot()
        _connectedClients.value = snap.clients
        _transfers.value = snap.transfers
        _bytesTransferred.value = snap.totalBytes
        _lastListing.value = snap.lastListing
    }

    private fun resolveRoot(config: ServerConfig): File {
        if (config.rootDirectoryPath.isNotBlank()) {
            val f = File(config.rootDirectoryPath)
            if (f.exists() || f.mkdirs()) {
                Log.i(TAG, "FTP root (configured): ${f.absolutePath}")
                return f
            }
            Log.w(TAG, "Configured FTP root not usable, falling back: ${f.absolutePath}")
        }
        val root = if (StorageUtils.hasAllFilesAccess()) {
            StorageUtils.sharedStorageRoot()
        } else {
            StorageUtils.appPrivateRoot(context)
        }
        Log.i(TAG, "FTP root (default): ${root.absolutePath}; readOnly=${config.readOnly}")
        return root
    }

    companion object {
        private const val TAG: String = "FtpServerRepository"
        private const val PUBLISH_INTERVAL_MS: Long = 250L
    }
}
