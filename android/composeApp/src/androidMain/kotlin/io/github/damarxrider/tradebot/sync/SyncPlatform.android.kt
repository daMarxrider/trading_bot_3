// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.sync

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** Trusts the one certificate whose SHA-256 is [pin]; the first one seen when there's none yet. */
internal class PinningTrustManager(@Volatile private var pin: String?, private val seen: (String) -> Unit) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("not a server")

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("no certificate")
        val fp = MessageDigest.getInstance("SHA-256").digest(leaf.encoded).joinToString("") { "%02x".format(it) }
        synchronized(this) {
            val want = pin
            if (want == null) {
                pin = fp
                seen(fp)
            } else if (want != fp) {
                throw CertificateException("This isn't the paired desktop: its certificate changed.")
            }
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

actual fun createPinnedHttpClient(pin: String?, seen: (String) -> Unit): HttpClient {
    val trust = PinningTrustManager(pin, seen)
    val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    return HttpClient(OkHttp) {
        install(HttpTimeout) {
            connectTimeoutMillis = 8_000
            requestTimeoutMillis = 120_000 // a large export over Wi-Fi
        }
        engine {
            config {
                sslSocketFactory(ssl.socketFactory, trust)
                hostnameVerifier { _, _ -> true } // pinned instead: the desktop has no name on the LAN
            }
        }
    }
}

actual suspend fun discoverDesktops(timeoutMs: Long): List<FoundDesktop> = withContext(Dispatchers.IO) {
    val found = LinkedHashMap<String, FoundDesktop>()
    DatagramSocket().use { socket ->
        socket.broadcast = true
        val ask = "tradebot-sync?".toByteArray()
        socket.send(DatagramPacket(ask, ask.size, InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT))
        val end = System.currentTimeMillis() + timeoutMs
        val buf = ByteArray(1024)
        while (true) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) break
            socket.soTimeout = left.toInt().coerceAtLeast(1)
            val packet = DatagramPacket(buf, buf.size)
            try {
                socket.receive(packet)
            } catch (e: SocketTimeoutException) {
                break
            }
            parseDiscovery(String(packet.data, 0, packet.length), packet.address.hostAddress ?: continue)?.let { found[it.fingerprint] = it }
        }
    }
    found.values.toList()
}

/** A desktop's answer to the search; null for anything else on that port. */
internal fun parseDiscovery(text: String, address: String): FoundDesktop? = runCatching {
    val o = Json.parseToJsonElement(text).jsonObject
    if (o["service"]?.jsonPrimitive?.contentOrNull != "tradebot-sync") return null
    FoundDesktop(
        o["name"]?.jsonPrimitive?.contentOrNull.orEmpty().take(60).ifEmpty { address },
        address,
        o["port"]?.jsonPrimitive?.intOrNull?.takeIf { it in 1..65535 } ?: return null,
        o["fingerprint"]?.jsonPrimitive?.contentOrNull.orEmpty(),
    )
}.getOrNull()
