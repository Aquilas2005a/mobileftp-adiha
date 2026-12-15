package com.mobileftp.util

import com.mobileftp.domain.model.ConnectionProfile
import java.io.EOFException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Turns low-level FTP / socket exceptions into messages a user can act on.
 * Before this, the client screen showed raw text such as
 * "failed to connect to /10.0.0.5 (port 21) from /:: (port 0) after 30000ms"
 * or simply "null".
 */
object FtpErrors {

    fun describe(t: Throwable, profile: ConnectionProfile? = null): String {
        val target = profile?.let { "${it.host}:${it.port}" } ?: "le serveur"
        val chain = generateSequence(t) { it.cause }.toList()
        fun has(type: Class<*>) = chain.any { type.isInstance(it) }
        return when {
            t is FtpClientException -> t.message ?: "Erreur FTP"
            has(UnknownHostException::class.java) -> "Hôte introuvable : ${profile?.host ?: ""}. Vérifiez l’adresse."
            has(SocketTimeoutException::class.java) -> "Délai de connexion dépassé pour $target. Vérifiez que le serveur est démarré et accessible."
            has(NoRouteToHostException::class.java) -> "Aucune route vers $target. Êtes-vous sur le même réseau ?"
            has(ConnectException::class.java) -> "Connexion refusée par $target. Vérifiez l’hôte et le port."
            has(SSLException::class.java) -> "Échec de la négociation TLS. Vérifiez que le serveur prend en charge FTPS explicite."
            has(EOFException::class.java) -> "Le serveur a fermé la connexion de manière inattendue."
            else -> t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        }
    }
}

/** An FTP-level failure whose message is already user friendly. */
class FtpClientException(message: String) : Exception(message)
