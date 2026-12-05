package com.rousecontext.tunnel

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone

/**
 * keytool-built certificates for the CT tests (issue #754): real keys, a chosen
 * `notBefore`, optional embedded SCTs with chosen timestamps, optional precert poison.
 */
internal object CtTestCerts {

    fun generate(
        notBeforeMs: Long? = null,
        validityDays: Int = 90,
        sctTimestampsMs: List<Long> = emptyList(),
        precert: Boolean = false
    ): X509Certificate {
        val file = File.createTempFile("ct-cert-", ".p12")
        file.delete()
        val args = mutableListOf(
            "keytool", "-genkeypair", "-alias", "k",
            // RSA, not EC: keytool's EC path is less portable across CI JDKs.
            "-keyalg", "RSA", "-keysize", "2048", "-sigalg", "SHA256withRSA",
            "-dname", "CN=*.abc123.rousecontext.com",
            "-validity", validityDays.toString(),
            "-storetype", "PKCS12", "-keystore", file.absolutePath,
            "-storepass", "test123", "-keypass", "test123"
        )
        if (notBeforeMs != null) {
            args += listOf("-startdate", keytoolDate(notBeforeMs))
        }
        if (sctTimestampsMs.isNotEmpty()) {
            args +=
                listOf(
                    "-ext",
                    "1.3.6.1.4.1.11129.2.4.2=" + hex(octetString(sctList(sctTimestampsMs)))
                )
        }
        if (precert) {
            args += listOf("-ext", "${CtCertificates.PRECERT_POISON_OID}:critical=05:00")
        }
        val process = ProcessBuilder(args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        require(process.waitFor() == 0) { "keytool failed: $output" }
        val keyStore = KeyStore.getInstance("PKCS12")
        file.inputStream().use { keyStore.load(it, "test123".toCharArray()) }
        file.delete()
        return keyStore.getCertificate("k") as X509Certificate
    }

    fun spki(cert: X509Certificate): String = CertKeyHistory.spkiSha256(cert)

    fun serial(cert: X509Certificate): String = CtCertificates.serialOf(cert)

    fun derToPem(der: ByteArray): String = "-----BEGIN CERTIFICATE-----\n" +
        java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) +
        "\n-----END CERTIFICATE-----\n"

    /** keytool interprets -startdate in the JVM's default zone. */
    private fun keytoolDate(epochMs: Long): String = SimpleDateFormat("yyyy/MM/dd HH:mm:ss").apply {
        timeZone = TimeZone.getDefault()
    }.format(Date(epochMs))

    fun sctList(timestamps: List<Long>): ByteArray {
        val scts = ByteArrayOutputStream()
        for (ts in timestamps) {
            val sct = ByteArrayOutputStream()
            sct.write(0) // v1
            sct.write(ByteArray(32) { 7 }) // log id
            for (shift in 56 downTo 0 step 8) sct.write(((ts shr shift) and 0xFF).toInt())
            sct.write(byteArrayOf(0, 0)) // extensions
            sct.write(byteArrayOf(4, 3)) // sha256 / ecdsa
            sct.write(byteArrayOf(0, 0)) // empty signature
            val bytes = sct.toByteArray()
            scts.write(bytes.size shr 8)
            scts.write(bytes.size and 0xFF)
            scts.write(bytes)
        }
        val body = scts.toByteArray()
        return byteArrayOf((body.size shr 8).toByte(), (body.size and 0xFF).toByte()) + body
    }

    private fun octetString(content: ByteArray): ByteArray {
        val length = content.size
        val header = if (length < 0x80) {
            byteArrayOf(0x04, length.toByte())
        } else {
            byteArrayOf(0x04, 0x81.toByte(), length.toByte())
        }
        return header + content
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString(":") { "%02x".format(it) }
}
