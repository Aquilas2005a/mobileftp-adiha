package com.mobileftp.network

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mobileftp.data.repository.FtpClientRepository
import com.mobileftp.domain.model.ConnectionProfile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the Android Client FTP root listing against a running PC Companion FTPS server. */
@RunWith(AndroidJUnit4::class)
class PcCompanionListingInteropTest {
    @Test
    fun androidClientCanListPcCompanionRoot() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val host = args.getString("host")
        val port = args.getString("port")?.toIntOrNull()
        val username = args.getString("username")
        val password = args.getString("password")
        val fingerprint = args.getString("fingerprint")
        assumeTrue("Provide host, port, username, password and fingerprint instrumentation arguments",
            !host.isNullOrBlank() && port != null && !username.isNullOrBlank() &&
                password != null && !fingerprint.isNullOrBlank())

        val profile = ConnectionProfile(
            name = "PC MobileFTP",
            host = host!!,
            port = port!!,
            username = username!!,
            password = password!!,
            passive = true,
            ftps = true,
            tlsFingerprint = fingerprint!!,
            chunkCount = 1
        )
        val client = FtpClientRepository()
        try {
            client.connect(profile).getOrThrow()
            val root = client.list("/")
            assertTrue("Expected the PC root to list MobileFTP-Copies; got $root",
                root.any { it.name == "MobileFTP-Copies" && it.isDirectory })
            client.publishPairedEndpoint(
                """{"version":1,"host":"127.0.0.1","port":2121,"username":"mobile","password":"test-only","fingerprint":"${"A".repeat(64)}","read_only":true}"""
                    .toByteArray(Charsets.UTF_8)
            )
            val copyArea = client.list("/MobileFTP-Copies")
            assertTrue("The temporary pairing file should stay hidden from the normal listing",
                copyArea.none { it.name.startsWith(".mobileftp-peer.json") })
        } finally {
            client.disconnect()
        }
    }
}
