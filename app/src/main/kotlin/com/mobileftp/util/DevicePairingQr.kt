package com.mobileftp.util

import android.net.Uri
import com.mobileftp.domain.model.ConnectionProfile

/** Parses the local-only MobileFTP QR format. Credentials are accepted only over pinned FTPS. */
object DevicePairingQr {
    fun parse(raw: String): ConnectionProfile {
        val uri = Uri.parse(raw.trim())
        require(uri.scheme.equals("mobileftp", ignoreCase = true) && uri.host == "pair") {
            "Ce QR n’est pas un code d’appairage MobileFTP."
        }
        require(uri.getQueryParameter("v") == "1") { "Version du code QR non prise en charge." }
        uri.getQueryParameter("expires")?.let { rawExpiry ->
            require((rawExpiry.toLongOrNull() ?: 0L) > System.currentTimeMillis() / 1000L) {
                "Ce code QR a expiré. Régénère-le sur l’appareil à connecter."
            }
        }
        val host = uri.getQueryParameter("host")?.trim().orEmpty()
        val port = uri.getQueryParameter("port")?.toIntOrNull()
        val username = uri.getQueryParameter("username")?.trim().orEmpty()
        val password = uri.getQueryParameter("password").orEmpty()
        val fingerprint = uri.getQueryParameter("fingerprint")?.replace(":", "")?.replace(" ", "")?.uppercase().orEmpty()
        val name = uri.getQueryParameter("name")?.trim().orEmpty().ifBlank { host }
        require(host.isNotBlank() && port != null && port in 1..65535) {
            "Adresse ou port absent du code QR."
        }
        require(username.isNotBlank() && password.isNotBlank()) {
            "Le code QR ne contient pas les identifiants requis."
        }
        require(uri.getQueryParameter("ftps") == "1" && fingerprint.matches(Regex("[0-9A-F]{64}"))) {
            "Le code QR doit contenir FTPS et une empreinte TLS SHA-256 valide."
        }
        return ConnectionProfile(
            name = name,
            host = host,
            port = port,
            username = username,
            password = password,
            passive = uri.getQueryParameter("passive") != "0",
            ftps = true,
            tlsFingerprint = fingerprint
        )
    }
}
