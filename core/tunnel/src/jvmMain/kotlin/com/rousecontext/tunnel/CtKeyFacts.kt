package com.rousecontext.tunnel

import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap

/**
 * What the CT check needs to know about one logged certificate (issue #754).
 *
 * @property spkiSha256 lowercase hex SHA-256 of the DER `SubjectPublicKeyInfo`.
 * @property loggedAtEpochMs the latest log-assigned SCT timestamp embedded in the
 *   final certificate, or null when only a precertificate (which carries no SCTs) was
 *   seen. Deliberately NOT `notBefore`: the CA chooses that and can backdate it.
 */
data class CtKeyFact(val spkiSha256: String, val loggedAtEpochMs: Long?)

/**
 * Source of [CtKeyFact]s for a hostname, keyed by normalised certificate serial
 * (see [CtCertificates.normalizeSerial]). Certspotter provides these in its issuance
 * listing, so crt.sh entries can be classified without per-certificate downloads.
 */
fun interface CtKeyFactSource {
    suspend fun keyFacts(domain: String): Map<String, CtKeyFact>

    companion object {
        val NONE = CtKeyFactSource { emptyMap() }
    }
}

/**
 * Durable crt.sh id -> [CtKeyFact] cache, so each certificate is downloaded at most
 * once for the life of the install. A logged certificate never changes, so entries
 * never go stale; implementations bound their size.
 */
interface CtKeyFactCache {
    suspend fun get(crtShId: Long): CtKeyFact?
    suspend fun put(crtShId: Long, fact: CtKeyFact)

    companion object {
        /** Upper bound on cached ids. Live, unexpired certs for one host are a handful. */
        const val MAX_ENTRIES = 256
    }
}

/** Process-memory [CtKeyFactCache] for tests. */
class InMemoryCtKeyFactCache : CtKeyFactCache {
    private val facts = ConcurrentHashMap<Long, CtKeyFact>()

    override suspend fun get(crtShId: Long): CtKeyFact? = facts[crtShId]

    override suspend fun put(crtShId: Long, fact: CtKeyFact) {
        if (facts.size >= CtKeyFactCache.MAX_ENTRIES) facts.clear()
        facts[crtShId] = fact
    }
}

/** Parsing helpers for certificates pulled out of CT logs. */
object CtCertificates {
    /** RFC 6962 embedded SCT list extension. */
    private const val SCT_LIST_OID = "1.3.6.1.4.1.11129.2.4.2"

    /** RFC 6962 precertificate poison extension. */
    const val PRECERT_POISON_OID = "1.3.6.1.4.1.11129.2.4.3"

    private const val SCT_V1 = 0
    private const val LOG_ID_LENGTH = 32
    private const val TIMESTAMP_LENGTH = 8
    private const val DER_OCTET_STRING = 0x04
    private const val BYTE_MASK = 0xFF
    private const val BITS_PER_BYTE = 8
    private const val LONG_FORM_FLAG = 0x80
    private const val LONG_FORM_LENGTH_MASK = 0x7F
    private const val MAX_LENGTH_BYTES = 3

    fun parse(der: ByteArray): X509Certificate = CertificateFactory.getInstance("X.509")
        .generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    /** Key fact for [cert]: its SPKI digest and latest embedded SCT time. */
    fun keyFact(cert: X509Certificate): CtKeyFact =
        CtKeyFact(CertKeyHistory.spkiSha256(cert), latestSctEpochMs(cert))

    /** Lowercase hex without separators or leading zeros, for matching across sources. */
    fun normalizeSerial(serial: String): String =
        serial.replace(":", "").trim().lowercase().trimStart('0').ifEmpty { "0" }

    fun serialOf(cert: X509Certificate): String = normalizeSerial(cert.serialNumber.toString(16))

    /**
     * Latest timestamp among the v1 SCTs embedded in [cert], in epoch ms, or null if
     * there are none (precertificates never carry them) or the list is malformed.
     *
     * Latest, not earliest: SCT signatures are not verified here, so a malicious CA
     * could add a fake old-dated SCT next to the real ones. Clients drop an SCT that
     * doesn't verify, but we would not; taking the latest means a fake can only make
     * a certificate look newer, never old enough to be exempted.
     */
    fun latestSctEpochMs(cert: X509Certificate): Long? {
        val extension = cert.getExtensionValue(SCT_LIST_OID) ?: return null
        val tlsList = unwrapOctetString(extension)?.let(::unwrapOctetString) ?: return null
        return try {
            sctTimestamps(tlsList).maxOrNull()
        } catch (_: IndexOutOfBoundsException) {
            null
        }
    }

    /** TLS `SignedCertificateTimestampList`: u16 total, then u16-prefixed SCTs. */
    private fun sctTimestamps(list: ByteArray): List<Long> {
        val total = readUnsigned(list, 0, 2).toInt()
        val end = minOf(list.size, 2 + total)
        var pos = 2
        val timestamps = mutableListOf<Long>()
        while (pos + 2 <= end) {
            val length = readUnsigned(list, pos, 2).toInt()
            val sctStart = pos + 2
            val timestampAt = sctStart + 1 + LOG_ID_LENGTH
            val isV1 = (list[sctStart].toInt() and BYTE_MASK) == SCT_V1
            if (isV1 && length >= 1 + LOG_ID_LENGTH + TIMESTAMP_LENGTH) {
                timestamps += readUnsigned(list, timestampAt, TIMESTAMP_LENGTH)
            }
            pos = sctStart + length
        }
        return timestamps
    }

    private fun readUnsigned(bytes: ByteArray, offset: Int, count: Int): Long {
        var value = 0L
        for (i in 0 until count) {
            value = (value shl BITS_PER_BYTE) or (bytes[offset + i].toLong() and 0xFFL)
        }
        return value
    }

    /** Contents of a DER OCTET STRING, or null if [der] is not one. */
    private fun unwrapOctetString(der: ByteArray): ByteArray? {
        if (der.size < 2 || (der[0].toInt() and BYTE_MASK) != DER_OCTET_STRING) return null
        val first = der[1].toInt() and BYTE_MASK
        val (length, headerSize) = if (first and LONG_FORM_FLAG == 0) {
            first to 2
        } else {
            val count = first and LONG_FORM_LENGTH_MASK
            if (count == 0 || count > MAX_LENGTH_BYTES || der.size < 2 + count) return null
            readUnsigned(der, 2, count).toInt() to 2 + count
        }
        if (der.size < headerSize + length) return null
        return der.copyOfRange(headerSize, headerSize + length)
    }
}
