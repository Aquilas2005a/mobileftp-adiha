package com.mobileftp.remote

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

private const val INVITE_PREFIX = "MFTP1."
private const val CHUNK_SIZE = 16 * 1024
private const val HIGH_WATER = 1024L * 1024L

data class RemoteEntry(val name: String, val path: String, val directory: Boolean, val size: Long)

data class SharedUri(val uri: Uri, val name: String, val size: Long)

class RemoteTransferException(message: String, cause: Throwable? = null) : Exception(message, cause)

private data class Invite(val server: String, val session: String, val secret: String) {
    fun encode(): String {
        val json = JSONArray().put(server).put(session).put(secret).toString()
        return INVITE_PREFIX + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toByteArray(StandardCharsets.UTF_8))
    }

    companion object {
        fun decode(value: String): Invite {
            val code = value.filterNot(Char::isWhitespace)
            require(code.startsWith(INVITE_PREFIX)) { "Ce code n’est pas une invitation MobileFTP." }
            val body = code.removePrefix(INVITE_PREFIX)
            val bytes = runCatching {
                Base64.getUrlDecoder().decode(body + "=".repeat((4 - body.length % 4) % 4))
            }.getOrElse { throw RemoteTransferException("Invitation illisible ou incomplète.", it) }
            val json = runCatching { JSONArray(String(bytes, StandardCharsets.UTF_8)) }
                .getOrElse { throw RemoteTransferException("Invitation illisible ou incomplète.", it) }
            val invite = Invite(json.getString(0), json.getString(1), json.getString(2))
            checkServerUrl(invite.server)
            if (invite.session.isBlank() || invite.secret.length < 24) {
                throw RemoteTransferException("Invitation invalide.")
            }
            return invite
        }
    }
}

private fun checkServerUrl(value: String) {
    val uri = runCatching { URI(value.trim()) }.getOrNull()
        ?: throw RemoteTransferException("Adresse du serveur de signalisation invalide.")
    val host = uri.host?.lowercase().orEmpty()
    val isLoopback = host in setOf("localhost", "127.0.0.1", "::1")
    val isPrivateIpv4 = runCatching {
        val bytes = InetAddress.getByName(host).address.map { it.toInt() and 0xff }
        bytes.size == 4 && (bytes[0] == 10 || bytes[0] == 192 && bytes[1] == 168 ||
            bytes[0] == 172 && bytes[1] in 16..31)
    }.getOrDefault(false)
    val secure = uri.scheme.equals("wss", true)
    val localTest = uri.scheme.equals("ws", true) && (isLoopback || isPrivateIpv4)
    if (!secure && !localTest) {
        throw RemoteTransferException("Utilise wss:// pour Internet. ws:// est réservé aux essais sur un réseau local.")
    }
    if (uri.path != "/ws") throw RemoteTransferException("L’adresse doit se terminer par /ws.")
}

private fun proof(secret: String, label: String, value: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
    val signed = "$label\n$value".toByteArray(StandardCharsets.UTF_8)
    return mac.doFinal(signed).joinToString("") { "%02x".format(it) }
}

private fun verify(secret: String, label: String, value: String, received: String?): Boolean {
    if (received == null) return false
    val expected = proof(secret, label, value).toByteArray(StandardCharsets.UTF_8)
    return MessageDigest.isEqual(expected, received.toByteArray(StandardCharsets.UTF_8))
}

private class SignalConnection(private val url: String) {
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val messages = Channel<JSONObject>(Channel.UNLIMITED)
    private val opened = CompletableDeferred<Unit>()
    private val socket: WebSocket

    init {
        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val parsed = runCatching { JSONObject(text) }.getOrNull()
                if (parsed == null) messages.close(RemoteTransferException("Réponse de signalisation invalide."))
                else messages.trySend(parsed)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                opened.completeExceptionally(t)
                messages.close(t)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                messages.close(RemoteTransferException("Serveur de signalisation déconnecté."))
            }
        })
    }

    suspend fun connect() {
        withTimeout(25_000) { opened.await() }
    }

    fun send(message: JSONObject) {
        if (!socket.send(message.toString())) throw RemoteTransferException("Envoi au serveur de signalisation impossible.")
    }

    suspend fun expect(vararg kinds: String, timeoutMs: Long = 60_000): JSONObject = withTimeout(timeoutMs) {
        while (true) {
            val item = messages.receive()
            when (item.optString("type")) {
                "error" -> throw RemoteTransferException(item.optString("message", "Erreur du serveur."))
                "reject" -> throw RemoteTransferException("La demande a été refusée.")
                "peer-left" -> throw RemoteTransferException("L’autre appareil s’est déconnecté.")
                in kinds -> return@withTimeout item
            }
        }
        @Suppress("UNREACHABLE_CODE")
        JSONObject()
    }

    fun close() {
        socket.close(1000, "session terminée")
        client.dispatcher.executorService.shutdown()
    }
}

private object WebRtcRuntime {
    @Volatile private var factory: PeerConnectionFactory? = null

    @Synchronized fun factory(context: Context): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions()
        )
        return PeerConnectionFactory.builder().createPeerConnectionFactory().also { factory = it }
    }

    fun iceServers(json: JSONArray): List<PeerConnection.IceServer> {
        val result = mutableListOf<PeerConnection.IceServer>()
        for (index in 0 until json.length()) {
            val item = json.optJSONObject(index) ?: continue
            val urls = item.opt("urls")
            val urlList = when (urls) {
                is JSONArray -> (0 until urls.length()).map { urls.optString(it) }.filter(String::isNotBlank)
                is String -> listOf(urls)
                else -> emptyList()
            }
            for (url in urlList) {
                val builder = PeerConnection.IceServer.builder(url)
                if (item.has("username")) builder.setUsername(item.optString("username"))
                if (item.has("credential")) builder.setPassword(item.optString("credential"))
                result += builder.createIceServer()
            }
        }
        return result
    }

    fun peer(context: Context, ice: JSONArray, onChannel: (DataChannel) -> Unit): PeerConnection {
        val observer = java.lang.reflect.Proxy.newProxyInstance(
            PeerConnection.Observer::class.java.classLoader,
            arrayOf(PeerConnection.Observer::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "onDataChannel" -> (args?.getOrNull(0) as? DataChannel)?.let(onChannel)
                "toString" -> "MobileFTP WebRTC observer"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> null
            }
        } as PeerConnection.Observer
        val config = PeerConnection.RTCConfiguration(iceServers(ice))
        return factory(context).createPeerConnection(config, observer)
            ?: throw RemoteTransferException("Création de la connexion WebRTC impossible.")
    }
}

private class DataPipe(private val channel: DataChannel) {
    data class Frame(val binary: Boolean, val bytes: ByteArray)
    private val inbound = Channel<Frame>(Channel.UNLIMITED)
    private val ready = CompletableDeferred<Unit>()

    init {
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() {
                if (channel.state() == DataChannel.State.OPEN) ready.complete(Unit)
                if (channel.state() == DataChannel.State.CLOSED) inbound.close(RemoteTransferException("Canal WebRTC fermé."))
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                val data = ByteArray(buffer.data.remaining())
                buffer.data.get(data)
                inbound.trySend(Frame(buffer.binary, data))
            }
        })
        if (channel.state() == DataChannel.State.OPEN) ready.complete(Unit)
    }

    suspend fun awaitOpen() = withTimeout(45_000) { ready.await() }

    suspend fun sendText(value: String) = send(value.toByteArray(StandardCharsets.UTF_8), binary = false)

    suspend fun send(bytes: ByteArray, binary: Boolean) {
        while (channel.bufferedAmount() > HIGH_WATER) {
            if (channel.state() != DataChannel.State.OPEN) throw RemoteTransferException("Connexion WebRTC fermée.")
            delay(15)
        }
        val sent = channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), binary))
        if (!sent) throw RemoteTransferException("Envoi du bloc WebRTC impossible.")
    }

    suspend fun receive(): Frame = withTimeout(30 * 60 * 1000L) { inbound.receive() }

    fun close() {
        runCatching { channel.unregisterObserver() }
        runCatching { channel.close() }
        inbound.close()
    }
}

private suspend fun createDescription(peer: PeerConnection, offer: Boolean): SessionDescription =
    suspendCancellableCoroutine { continuation ->
        val observer = object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                if (continuation.isActive) continuation.resume(description)
            }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(error: String) {
                if (continuation.isActive) continuation.resumeWithException(RemoteTransferException(error))
            }
            override fun onSetFailure(error: String) = Unit
        }
        if (offer) peer.createOffer(observer, MediaConstraints()) else peer.createAnswer(observer, MediaConstraints())
        continuation.invokeOnCancellation { runCatching { peer.close() } }
    }

private suspend fun setDescription(peer: PeerConnection, local: Boolean, description: SessionDescription) {
    suspendCancellableCoroutine<Unit> { continuation ->
        val observer = object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) = Unit
            override fun onSetSuccess() { if (continuation.isActive) continuation.resume(Unit) }
            override fun onCreateFailure(error: String) = Unit
            override fun onSetFailure(error: String) {
                if (continuation.isActive) continuation.resumeWithException(RemoteTransferException(error))
            }
        }
        if (local) peer.setLocalDescription(observer, description) else peer.setRemoteDescription(observer, description)
    }
}

private suspend fun createLocalDescription(peer: PeerConnection, offer: Boolean): SessionDescription {
    val description = createDescription(peer, offer)
    setDescription(peer, true, description)
    withTimeout(40_000) {
        while (peer.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) delay(50)
    }
    return peer.localDescription ?: throw RemoteTransferException("Description WebRTC locale absente.")
}

private fun JSONObject.message(type: String) = put("type", type)

private suspend fun sha256(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
    val digest = MessageDigest.getInstance("SHA-256")
    val stream = context.contentResolver.openInputStream(uri)
        ?: throw RemoteTransferException("Lecture du fichier sélectionné impossible.")
    stream.use { input ->
        val buffer = ByteArray(1024 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    digest.digest().joinToString("") { "%02x".format(it) }
}

private fun sharedUris(context: Context, uris: List<Uri>): List<SharedUri> {
    val usedNames = mutableSetOf<String>()
    return uris.mapNotNull { uri ->
        var name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf(String::isNotBlank) ?: "fichier"
        var size = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameColumn >= 0) name = cursor.getString(nameColumn) ?: name
                if (sizeColumn >= 0) size = cursor.getLong(sizeColumn)
            }
        }
        var unique = name
        var suffix = 2
        while (!usedNames.add(unique)) unique = "${name.substringBeforeLast('.', name)} ($suffix).${name.substringAfterLast('.', "")}".trimEnd('.')
        SharedUri(uri, unique, size)
    }
}

class RemoteTransferService(private val context: Context) {
    suspend fun host(
        server: String,
        serverKey: String,
        uris: List<Uri>,
        durationSeconds: Long,
        onInvite: (String) -> Unit,
        approve: suspend (String) -> Boolean,
        onStatus: (String) -> Unit
    ) {
        checkServerUrl(server)
        val files = sharedUris(context, uris).associateBy { it.name }
        if (files.isEmpty()) throw RemoteTransferException("Choisis au moins un fichier à partager.")
        val secretBytes = ByteArray(24).also(SecureRandom()::nextBytes)
        val secret = Base64.getUrlEncoder().withoutPadding().encodeToString(secretBytes)
        val signal = SignalConnection(server)
        var peer: PeerConnection? = null
        var pipe: DataPipe? = null
        try {
            signal.connect()
            signal.send(JSONObject().message("create").put("key", serverKey))
            val created = signal.expect("created")
            onInvite(Invite(server, created.getString("session"), secret).encode())
            val request = signal.expect("request", timeoutMs = 610_000)
            val name = request.optString("name", "Appareil inconnu")
            if (!verify(secret, "join", name, request.optString("proof"))) {
                signal.send(JSONObject().message("reject"))
                throw RemoteTransferException("Demande refusée : preuve d’invitation invalide.")
            }
            if (!approve(name)) {
                signal.send(JSONObject().message("reject"))
                onStatus("Demande refusée.")
                return
            }
            val peerConnection = WebRtcRuntime.peer(context, created.getJSONArray("ice")) { }
            peer = peerConnection
            val dataChannel = peerConnection.createDataChannel("mobileftp", DataChannel.Init())
                ?: throw RemoteTransferException("Création du canal de transfert impossible.")
            val dataPipe = DataPipe(dataChannel)
            pipe = dataPipe
            signal.send(JSONObject().message("accept"))
            val offer = createLocalDescription(peerConnection, offer = true)
            val offerSdp = offer.description
            signal.send(JSONObject().message("offer").put("sdp", offerSdp).put("proof", proof(secret, "offer", offerSdp)))
            val answer = signal.expect("answer", timeoutMs = 90_000)
            val answerSdp = answer.getString("sdp")
            if (!verify(secret, "answer", answerSdp, answer.optString("proof"))) {
                throw RemoteTransferException("Réponse non authentifiée : connexion annulée.")
            }
            setDescription(peerConnection, local = false, SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
            dataPipe.awaitOpen()
            onStatus("Appareil connecté; partage en lecture seule.")
            withTimeout(durationSeconds * 1000) {
                serve(dataPipe, files, onStatus)
            }
        } finally {
            pipe?.close()
            peer?.close()
            signal.close()
        }
    }

    private suspend fun serve(pipe: DataPipe, files: Map<String, SharedUri>, onStatus: (String) -> Unit) {
        while (true) {
            val frame = pipe.receive()
            if (frame.binary) throw RemoteTransferException("Commande WebRTC invalide.")
            val request = runCatching { JSONObject(String(frame.bytes, StandardCharsets.UTF_8)) }
                .getOrElse { throw RemoteTransferException("Commande distante invalide.") }
            val type = request.optString("type")
            val path = request.optString("path")
            when (type) {
                "bye" -> return
                "list" -> {
                    if (path.isNotEmpty()) {
                        pipe.sendText(JSONObject().message("error").put("message", "Ce partage contient uniquement des fichiers sélectionnés.").toString())
                        continue
                    }
                    val entries = JSONArray()
                    files.values.forEach { file ->
                        entries.put(JSONObject().put("name", file.name).put("path", file.name).put("dir", false).put("size", file.size.coerceAtLeast(0)))
                    }
                    pipe.sendText(JSONObject().message("entries").put("entries", entries).put("more", false).toString())
                }
                "stat" -> {
                    val file = files[path] ?: throw RemoteTransferException("Fichier non partagé.")
                    val digest = sha256(context, file.uri)
                    pipe.sendText(JSONObject().message("meta").put("size", file.size.coerceAtLeast(0)).put("sha256", digest).toString())
                }
                "get" -> {
                    val file = files[path] ?: throw RemoteTransferException("Fichier non partagé.")
                    val offset = request.optLong("offset", 0)
                    if (offset < 0 || file.size >= 0 && offset > file.size) throw RemoteTransferException("Point de reprise invalide.")
                    onStatus("Envoi : ${file.name}")
                    val input = context.contentResolver.openInputStream(file.uri)
                        ?: throw RemoteTransferException("Lecture du fichier impossible.")
                    input.use { stream ->
                        skipFully(stream, offset)
                        val buffer = ByteArray(CHUNK_SIZE)
                        while (true) {
                            val count = withContext(Dispatchers.IO) { stream.read(buffer) }
                            if (count < 0) break
                            pipe.send(buffer.copyOf(count), binary = true)
                        }
                    }
                    pipe.sendText(JSONObject().message("end").toString())
                }
                else -> pipe.sendText(JSONObject().message("error").put("message", "Commande non reconnue.").toString())
            }
        }
    }
}

private suspend fun skipFully(input: InputStream, offset: Long) = withContext(Dispatchers.IO) {
    var remaining = offset
    while (remaining > 0) {
        val skipped = input.skip(remaining)
        if (skipped <= 0) {
            if (input.read() < 0) throw RemoteTransferException("Point de reprise hors du fichier.")
            remaining--
        } else remaining -= skipped
    }
}

class RemoteGuestSession private constructor(
    private val context: Context,
    private val invite: Invite,
    private val signal: SignalConnection,
    private val peer: PeerConnection,
    private val pipe: DataPipe
) {
    private val requestLock = Mutex()
    private val receivedFolder = File(context.getExternalFilesDir("Download"), "MobileFTP").apply { mkdirs() }

    suspend fun list(path: String = ""): List<RemoteEntry> = requestLock.withLock {
        pipe.sendText(JSONObject().message("list").put("path", path).toString())
        val result = mutableListOf<RemoteEntry>()
        while (true) {
            val response = nextJson()
            if (response.optString("type") == "error") throw RemoteTransferException(response.optString("message"))
            if (response.optString("type") != "entries") throw RemoteTransferException("Réponse de liste inattendue.")
            val entries = response.optJSONArray("entries") ?: JSONArray()
            for (index in 0 until entries.length()) {
                val entry = entries.getJSONObject(index)
                result += RemoteEntry(entry.optString("name"), entry.optString("path"), entry.optBoolean("dir"), entry.optLong("size"))
            }
            if (!response.optBoolean("more")) return@withLock result
        }
        @Suppress("UNREACHABLE_CODE") emptyList()
    }

    suspend fun download(path: String, progress: (Long, Long) -> Unit): File = requestLock.withLock {
        pipe.sendText(JSONObject().message("stat").put("path", path).toString())
        val meta = nextJson()
        if (meta.optString("type") == "error") throw RemoteTransferException(meta.optString("message"))
        val size = meta.optLong("size", -1)
        val expected = meta.optString("sha256").lowercase()
        if (size < 0 || expected.length != 64 || expected.any { it !in "0123456789abcdef" }) {
            throw RemoteTransferException("Métadonnées de fichier invalides.")
        }
        val parts = File(receivedFolder, ".mobileftp-parts").apply { mkdirs() }
        val partial = File(parts, "${expected.take(24)}.part")
        var done = partial.takeIf(File::exists)?.length() ?: 0L
        if (done > size) {
            partial.delete()
            done = 0
        }
        pipe.sendText(JSONObject().message("get").put("path", path).put("offset", done).toString())
        FileOutputStream(partial, done > 0).buffered().use { output ->
            while (true) {
                val frame = pipe.receive()
                if (!frame.binary) {
                    val message = runCatching { JSONObject(String(frame.bytes, StandardCharsets.UTF_8)) }.getOrNull()
                        ?: throw RemoteTransferException("Réponse de transfert invalide.")
                    if (message.optString("type") == "error") throw RemoteTransferException(message.optString("message"))
                    if (message.optString("type") == "end") break
                    throw RemoteTransferException("Fin de fichier inattendue.")
                }
                output.write(frame.bytes)
                done += frame.bytes.size
                if (done > size) throw RemoteTransferException("Le fichier distant a changé pendant le transfert.")
                progress(done, size)
            }
        }
        if (done != size || digestFile(partial) != expected) {
            partial.delete()
            throw RemoteTransferException("Vérification SHA-256 échouée; fichier rejeté.")
        }
        val name = safeFileName(path.substringAfterLast('/'))
        var target = File(receivedFolder, name)
        var suffix = 2
        while (target.exists()) target = File(receivedFolder, "${name.substringBeforeLast('.', name)} ($suffix).${name.substringAfterLast('.', "")}".trimEnd('.').also { suffix++ })
        if (!partial.renameTo(target)) throw RemoteTransferException("Déplacement du fichier reçu impossible.")
        target
    }

    suspend fun close() {
        runCatching { pipe.sendText(JSONObject().message("bye").toString()) }
        pipe.close()
        peer.close()
        signal.close()
    }

    private suspend fun nextJson(): JSONObject {
        val frame = pipe.receive()
        if (frame.binary) throw RemoteTransferException("Réponse binaire inattendue.")
        return runCatching { JSONObject(String(frame.bytes, StandardCharsets.UTF_8)) }
            .getOrElse { throw RemoteTransferException("Réponse WebRTC invalide.", it) }
    }

    companion object {
        suspend fun connect(context: Context, code: String, deviceName: String): RemoteGuestSession {
            val invite = Invite.decode(code)
            val signal = SignalConnection(invite.server)
            var peer: PeerConnection? = null
            var pipe: DataPipe? = null
            try {
                signal.connect()
                val name = deviceName.take(60)
                signal.send(JSONObject().message("join").put("session", invite.session)
                    .put("name", name).put("proof", proof(invite.secret, "join", name)))
                val joined = signal.expect("joined")
                signal.expect("accept", timeoutMs = 300_000)
                val offer = signal.expect("offer", timeoutMs = 90_000)
                val offerSdp = offer.getString("sdp")
                if (!verify(invite.secret, "offer", offerSdp, offer.optString("proof"))) {
                    throw RemoteTransferException("Offre non authentifiée; connexion refusée.")
                }
                val channelReady = CompletableDeferred<DataPipe>()
                val peerConnection = WebRtcRuntime.peer(context, joined.getJSONArray("ice")) { channel ->
                    channelReady.complete(DataPipe(channel))
                }
                peer = peerConnection
                setDescription(peerConnection, false, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
                val answer = createLocalDescription(peerConnection, offer = false)
                val answerSdp = answer.description
                signal.send(JSONObject().message("answer").put("sdp", answerSdp)
                    .put("proof", proof(invite.secret, "answer", answerSdp)))
                val dataPipe = withTimeout(50_000) { channelReady.await() }
                pipe = dataPipe
                dataPipe.awaitOpen()
                return RemoteGuestSession(context.applicationContext, invite, signal, peerConnection, dataPipe)
            } catch (error: Throwable) {
                pipe?.close()
                peer?.close()
                signal.close()
                throw error
            }
        }
    }
}

private fun safeFileName(raw: String): String {
    val cleaned = raw.map { if (it in "<>:\"/\\|?*" || it.code < 32) '_' else it }.joinToString("").trim(' ', '.')
    val stem = cleaned.substringBefore('.').uppercase()
    val reserved = stem in setOf("CON", "PRN", "AUX", "NUL") || stem.matches(Regex("(COM|LPT)[1-9]"))
    return ((if (reserved) "_" else "") + cleaned).take(180).ifBlank { "fichier" }
}

private suspend fun digestFile(file: File): String = withContext(Dispatchers.IO) {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(1024 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    digest.digest().joinToString("") { "%02x".format(it) }
}
