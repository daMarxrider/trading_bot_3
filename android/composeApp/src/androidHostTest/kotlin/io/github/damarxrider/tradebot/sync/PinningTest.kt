// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.sync

import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** A certificate made by the desktop's `Identity` (a test one), and its fingerprint as the desktop computes it. */
private const val PEM = """-----BEGIN CERTIFICATE-----
MIIBPDCB4qADAgECAhRCnud6j+8uYiW1ltQYwzewWbA51zAKBggqhkjOPQQDAjAd
MRswGQYDVQQDDBJ0cmFkZWJvdCBzeW5jIHRlc3QwIBcNMjYxMjA4MDA0NjI5WhgP
MjA1NjEyMDEwMDQ2MjlaMB0xGzAZBgNVBAMMEnRyYWRlYm90IHN5bmMgdGVzdDBZ
MBMGByqGSM49AgEGCCqGSM49AwEHA0IABLQcYEF+rezz8bo8VKZvqj1Ek0Pnvu69
k40uOnHW9NoVl//XT487uaHDmIFuhP+7cSyJpBFhSh1ayKo0A4DaYaAwCgYIKoZI
zj0EAwIDSQAwRgIhAI3v4+ZjyaTm0NL6LPjvlpsIXWYbzMjGET1DCBWbaikHAiEA
k2p6rCIf1jMDNeVMoxVp2lHQ4rh5Aztk1v4xp81XAVo=
-----END CERTIFICATE-----"""
private const val FP = "9a5e07ccedbad0654b564b2f479ad2e60cd0997eacee61de6b81b0ed06b33d75"

class PinningTest {
    private val cert = CertificateFactory.getInstance("X.509").generateCertificate(PEM.byteInputStream()) as X509Certificate

    @Test
    fun thePinnedCertificateIsTrustedAndNoOther() {
        PinningTrustManager(FP) {}.checkServerTrusted(arrayOf(cert), "ECDHE_ECDSA")
        assertFailsWith<CertificateException> { PinningTrustManager("00".repeat(32)) {}.checkServerTrusted(arrayOf(cert), "ECDHE_ECDSA") }
    }

    @Test
    fun withoutAPinTheFirstCertificateIsReportedAndThenPinned() {
        var seen: String? = null
        val trust = PinningTrustManager(null) { seen = it }
        trust.checkServerTrusted(arrayOf(cert), "ECDHE_ECDSA")
        assertEquals(FP, seen, "the desktop's fingerprint, for the pairing code")
        seen = null
        trust.checkServerTrusted(arrayOf(cert), "ECDHE_ECDSA")
        assertNull(seen, "reported once")
    }

    @Test
    fun aDiscoveryAnswerIsReadOrIgnored() {
        assertEquals(FoundDesktop("desk", "192.168.1.5", 4433, FP), parseDiscovery("""{"service":"tradebot-sync","name":"desk","port":4433,"fingerprint":"$FP"}""", "192.168.1.5"))
        assertNull(parseDiscovery("""{"service":"other","port":1}""", "x"))
        assertNull(parseDiscovery("garbage", "x"))
        assertNull(parseDiscovery("""{"service":"tradebot-sync","port":0}""", "x"))
    }
}
