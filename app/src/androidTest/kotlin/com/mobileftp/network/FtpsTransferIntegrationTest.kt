package com.mobileftp.network

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileftp.data.repository.FtpClientRepository
import com.mobileftp.data.repository.FtpServerRepository
import com.mobileftp.domain.model.ConnectionProfile
import com.mobileftp.domain.model.ServerConfig
import com.mobileftp.util.FtpsIdentityStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Exercises MobileFTP's own FTPS server and client, including the protected data channel. */
@RunWith(AndroidJUnit4::class)
class FtpsTransferIntegrationTest {
    @Test
    fun androidFtpsUploadListAndDownloadRoundTrip() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val server = FtpServerRepository(context)
        val username = "integration"
        val password = "Integration-test-FTP-2026!"
        val config = ServerConfig(
            port = 22991,
            username = username,
            password = password,
            pasvPortStart = 53000,
            pasvPortEnd = 53020,
            maxConnections = 3,
            maxConnectionsPerIp = 3,
            ftpsEnabled = true,
            readOnly = false
        )
        val source = File(context.cacheDir, "ftps-roundtrip-source.bin")
        val downloaded = File(context.cacheDir, "ftps-roundtrip-downloaded.bin")
        val payload = ByteArray(96 * 1024) { index -> ((index * 31 + 17) and 0xff).toByte() }
        source.writeBytes(payload)
        downloaded.delete()

        try {
            server.start(config).getOrThrow()
            val profile = ConnectionProfile(
                name = "Integration FTPS",
                host = "127.0.0.1",
                port = config.port,
                username = username,
                password = password,
                passive = true,
                ftps = true,
                tlsFingerprint = FtpsIdentityStore.sha256Fingerprint(context),
                chunkCount = 1
            )
            val client = FtpClientRepository()
            try {
                client.connect(profile).getOrThrow()
                assertTrue(client.list("/").isEmpty())
                val control = checkNotNull(client.activePool()).borrow()
                try {
                    assertNotNull("The FTPS server must support MLSD used by the PC companion", control.mlistDir("."))
                } finally {
                    checkNotNull(client.activePool()).release(control)
                }
                val engine = ChunkTransferEngine(
                    pool = checkNotNull(client.activePool()),
                    throughputMonitor = ThroughputMonitor(),
                    bufferEngine = AdaptiveBufferEngine(),
                    compressionEngine = Lz4CompressionEngine(false)
                )
                engine.upload("/${source.name}", source, chunkCount = 1)
                assertTrue(client.list("/").any { it.name == source.name && !it.isDirectory })
                engine.download("/${source.name}", downloaded, payload.size.toLong(), chunkCount = 1)
                assertArrayEquals(payload, downloaded.readBytes())
            } finally {
                client.disconnect()
            }
        } finally {
            server.stop()
            source.delete()
            downloaded.delete()
        }
    }
}
