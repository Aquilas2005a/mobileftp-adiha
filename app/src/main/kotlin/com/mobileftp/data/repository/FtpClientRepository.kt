package com.mobileftp.data.repository

import com.mobileftp.domain.model.ConnectionProfile
import com.mobileftp.domain.model.RemoteFile
import com.mobileftp.network.FtpConnectionPool
import com.mobileftp.network.SocketTuner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import com.mobileftp.util.FtpClientException
import org.apache.commons.net.ftp.FTPSClient
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FtpClientRepository @Inject constructor() {

    private val _connectedProfile = MutableStateFlow<ConnectionProfile?>(null)
    val connectedProfile: StateFlow<ConnectionProfile?> = _connectedProfile.asStateFlow()

    private val _currentDirectory = MutableStateFlow("/")
    val currentDirectory: StateFlow<String> = _currentDirectory.asStateFlow()

    @Volatile
    private var pool: FtpConnectionPool? = null

    fun activePool(): FtpConnectionPool? = pool

    /** Reads a self-signed FTPS certificate so the user can trust it once without typing its pin. */
    suspend fun discoverTlsFingerprint(profile: ConnectionProfile): String = withContext(Dispatchers.IO) {
        require(profile.ftps) { "FTPS doit être activé pour détecter l’empreinte TLS." }
        val client = FingerprintDiscoveryClient()
        client.setTrustManager(object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (chain.isEmpty()) throw java.security.cert.CertificateException("Certificat TLS absent")
            }
        })
        SocketTuner.preConnect(client)
        try {
            client.connect(profile.host, profile.port)
            SocketTuner.postConnect(client)
            client.peerFingerprint()
        } finally {
            runCatching { if (client.isConnected) client.disconnect() }
        }
    }

    private class FingerprintDiscoveryClient : FTPSClient("TLS", false) {
        fun peerFingerprint(): String {
            val certificate = ((`_socket_` as? SSLSocket)?.session?.peerCertificates?.firstOrNull()) as? X509Certificate
                ?: throw FtpClientException("Le serveur n’a pas présenté de certificat TLS.")
            return MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
                .joinToString("") { "%02X".format(it) }
        }
    }

    suspend fun connect(profile: ConnectionProfile): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            disconnectInternal()
            val newPool = FtpConnectionPool(profile, profile.chunkCount.coerceAtLeast(1))
            // Validate by warming a single connection first.
            newPool.warmUp(1)
            pool = newPool
            _connectedProfile.value = profile
            _currentDirectory.value = "/"
        }
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) { disconnectInternal() }

    /** Detects the companion's pairing extension without relying on a QR profile name. */
    suspend fun isMobileFtpCompanion(): Boolean = withContext(Dispatchers.IO) {
        val activePool = pool ?: return@withContext false
        val client = activePool.borrow()
        try {
            val code = client.sendCommand("SITE", "MOBILEFTP_CAPABILITIES")
            FTPReply.isPositiveCompletion(code) &&
                client.replyString.orEmpty().contains("MOBILEFTP_PAIR=1", ignoreCase = true)
        } catch (_: Exception) {
            false
        } finally {
            activePool.release(client)
        }
    }

    private suspend fun disconnectInternal() {
        pool?.closeAll()
        pool = null
        _connectedProfile.value = null
    }

    suspend fun list(path: String): List<RemoteFile> = withContext(Dispatchers.IO) {
        val activePool = pool ?: throw FtpClientException("Not connected")
        val client = activePool.borrow()
        try {
            // A failed CWD used to be ignored, so a missing / forbidden folder silently
            // showed as "Empty directory". Surface the server's reason instead.
            if (!client.changeWorkingDirectory(path)) {
                throw FtpClientException("Cannot open $path: ${client.replyString?.trim().orEmpty()}")
            }
            // List the working directory (no path argument) so names containing spaces
            // or glob characters aren't misinterpreted by the server.
            val files: Array<FTPFile> = client.listFiles() ?: emptyArray()
            if (!FTPReply.isPositiveCompletion(client.replyCode)) {
                throw FtpClientException("Listing failed: ${client.replyString?.trim().orEmpty()}")
            }
            _currentDirectory.value = path
            files
                .filter { it.name != "." && it.name != ".." }
                .map { it.toRemote(path) }
                .sortedWith(compareByDescending<RemoteFile> { it.isDirectory }.thenBy { it.name.lowercase() })
        } finally {
            activePool.release(client)
        }
    }

    /** Sends the phone's FTPS endpoint to the paired PC over the already pinned session. */
    suspend fun publishPairedEndpoint(payload: ByteArray) = withContext(Dispatchers.IO) {
        val activePool = pool ?: throw FtpClientException("Not connected")
        val client = activePool.borrow()
        try {
            val encoded = android.util.Base64.encodeToString(
                payload,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
            )
            val code = client.sendCommand("SITE", "MOBILEFTP_PAIR $encoded")
            if (!FTPReply.isPositiveCompletion(code)) {
                throw replyError(client, "Publication du retour vers le téléphone impossible")
            }
        } finally {
            activePool.release(client)
        }
    }

    suspend fun mkdir(path: String, name: String): Boolean = withContext(Dispatchers.IO) {
        val activePool = pool ?: throw FtpClientException("Not connected")
        val client = activePool.borrow()
        try {
            val full = joinPath(path, name)
            client.makeDirectory(full).also { ok -> if (!ok) throw replyError(client, "Create folder failed") }
        } finally {
            activePool.release(client)
        }
    }

    suspend fun rename(path: String, oldName: String, newName: String): Boolean =
        withContext(Dispatchers.IO) {
            val activePool = pool ?: throw FtpClientException("Not connected")
            val client = activePool.borrow()
            try {
                client.rename(joinPath(path, oldName), joinPath(path, newName))
                    .also { ok -> if (!ok) throw replyError(client, "Rename failed") }
            } finally {
                activePool.release(client)
            }
        }

    suspend fun move(remotePath: String, destinationPath: String): Boolean = withContext(Dispatchers.IO) {
        val activePool = pool ?: throw FtpClientException("Not connected")
        val client = activePool.borrow()
        try {
            client.rename(remotePath, destinationPath)
                .also { ok -> if (!ok) throw replyError(client, "Move failed") }
        } finally {
            activePool.release(client)
        }
    }

    suspend fun delete(file: RemoteFile): Boolean = withContext(Dispatchers.IO) {
        val activePool = pool ?: throw FtpClientException("Not connected")
        val client = activePool.borrow()
        try {
            val ok = if (file.isDirectory) client.removeDirectory(file.path) else client.deleteFile(file.path)
            if (!ok) throw replyError(client, "Delete ${file.name} failed")
            ok
        } finally {
            activePool.release(client)
        }
    }

    /** One-off plain client for size queries, etc. */
    suspend fun fetchSize(remotePath: String): Long = withContext(Dispatchers.IO) {
        val activePool = pool ?: throw FtpClientException("Not connected")
        val client = activePool.borrow()
        try {
            client.setFileType(FTP.BINARY_FILE_TYPE)
            val size = client.sendCommand("SIZE", remotePath)
            if (size in 200..299) {
                client.replyString.trim().substringAfter(" ").trim().toLongOrNull() ?: -1L
            } else -1L
        } finally {
            activePool.release(client)
        }
    }

    /** Build a one-shot client (for control queries outside the pool). */
    fun newControlClient(profile: ConnectionProfile): FTPClient {
        val client: FTPClient = if (profile.ftps) FTPSClient("TLS", false) else FTPClient()
        SocketTuner.preConnect(client)
        return client
    }

    private fun FTPFile.toRemote(parent: String): RemoteFile {
        val full = joinPath(parent, name)
        return RemoteFile(
            name = name,
            path = full,
            size = if (isDirectory) 0L else size,
            isDirectory = isDirectory,
            modifiedTimestamp = timestamp?.timeInMillis ?: 0L,
            permissions = formatPermissions(this),
            owner = user.orEmpty(),
            group = group.orEmpty()
        )
    }

    private fun formatPermissions(file: FTPFile): String {
        val sb = StringBuilder()
        sb.append(if (file.isDirectory) 'd' else '-')
        for (access in intArrayOf(FTPFile.USER_ACCESS, FTPFile.GROUP_ACCESS, FTPFile.WORLD_ACCESS)) {
            sb.append(if (file.hasPermission(access, FTPFile.READ_PERMISSION)) 'r' else '-')
            sb.append(if (file.hasPermission(access, FTPFile.WRITE_PERMISSION)) 'w' else '-')
            sb.append(if (file.hasPermission(access, FTPFile.EXECUTE_PERMISSION)) 'x' else '-')
        }
        return sb.toString()
    }

    private fun replyError(client: FTPClient, prefix: String): FtpClientException =
        FtpClientException("$prefix: ${client.replyString?.trim().orEmpty().ifEmpty { "server refused" }}")

    private fun joinPath(parent: String, name: String): String {
        val p = if (parent.endsWith("/")) parent else "$parent/"
        return "$p$name"
    }
}
