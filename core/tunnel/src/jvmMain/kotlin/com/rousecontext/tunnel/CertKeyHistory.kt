package com.rousecontext.tunnel

import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference

/**
 * One certificate key this install has had certified.
 *
 * @property spkiSha256 lowercase hex SHA-256 of the DER `SubjectPublicKeyInfo`
 *   (the same digest Certspotter reports as `pubkey_sha256`). Never key material.
 * @property firstSeenEpochMs earliest time this install is known to have held a
 *   certificate for the key: the certificate's `notBefore`, or the time it was
 *   recorded if that is earlier.
 */
data class CertKeyRecord(val spkiSha256: String, val firstSeenEpochMs: Long)

/**
 * Durable, bounded history of the certificate keys this install has had certified
 * (issue #754).
 *
 * [CtLogMonitor] treats a CT log entry for the device hostname as expected only when
 * its SPKI is one of these keys. Holding the whole history, not just the current key,
 * is what keeps a renewal overlap (old and new certs both logged) from alerting --
 * the #235 false-alert class.
 *
 * The history MUST survive certificate rollback and full identity resets: a key that
 * was certified for this hostname stays expected for as long as its certificates can
 * appear in CT.
 */
interface CertKeyHistory {

    /**
     * Record [spkiSha256] as one of this install's certified keys. Idempotent: recording
     * a known key again keeps the earlier of the two [firstSeenEpochMs] values.
     */
    suspend fun record(spkiSha256: String, firstSeenEpochMs: Long)

    /** Every recorded key, oldest first. */
    suspend fun entries(): List<CertKeyRecord>

    companion object {
        /**
         * Upper bound on stored keys. The device key only changes on a full identity
         * reset, so a real install holds one or two; the cap keeps a misbehaving caller
         * from growing the file without limit.
         */
        const val MAX_ENTRIES = 32

        /**
         * Merge [spkiSha256] into [existing], keeping the earliest first-seen time for a
         * known key, and evicting the oldest keys beyond [MAX_ENTRIES]. Shared by every
         * implementation so the bounding rule is uniform.
         */
        fun merge(
            existing: List<CertKeyRecord>,
            spkiSha256: String,
            firstSeenEpochMs: Long
        ): List<CertKeyRecord> {
            val key = normalize(spkiSha256)
            val prior = existing.firstOrNull { it.spkiSha256 == key }
            val updated = if (prior == null) {
                existing + CertKeyRecord(key, firstSeenEpochMs)
            } else {
                existing.map {
                    if (it.spkiSha256 == key) {
                        it.copy(firstSeenEpochMs = minOf(it.firstSeenEpochMs, firstSeenEpochMs))
                    } else {
                        it
                    }
                }
            }
            return updated.sortedBy { it.firstSeenEpochMs }.takeLast(MAX_ENTRIES)
        }

        /** Canonical fingerprint form: lowercase hex, no separators. */
        fun normalize(fingerprint: String): String = fingerprint.replace(":", "").trim().lowercase()

        /** Lowercase hex SHA-256 of [cert]'s DER `SubjectPublicKeyInfo`. */
        fun spkiSha256(cert: X509Certificate): String = MessageDigest.getInstance("SHA-256")
            .digest(cert.publicKey.encoded)
            .joinToString("") { "%02x".format(it) }
    }
}

/** Process-memory [CertKeyHistory] for tests and non-persistent hosts. */
class InMemoryCertKeyHistory(initial: List<CertKeyRecord> = emptyList()) : CertKeyHistory {
    private val records = AtomicReference(initial)

    override suspend fun record(spkiSha256: String, firstSeenEpochMs: Long) {
        records.updateAndGet { CertKeyHistory.merge(it, spkiSha256, firstSeenEpochMs) }
    }

    override suspend fun entries(): List<CertKeyRecord> = records.get()
}
