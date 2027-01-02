package com.rousecontext.app.support

import java.io.ByteArrayOutputStream

/** Minimal protobuf writer, enough to build synthetic tombstones. */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun varint(field: Int, value: Long) = apply {
        raw(field.toLong() shl 3)
        raw(value)
    }

    fun bytes(field: Int, value: ByteArray) = apply {
        raw((field.toLong() shl 3) or 2)
        raw(value.size.toLong())
        out.write(value)
    }

    fun string(field: Int, value: String) = bytes(field, value.toByteArray())

    fun message(field: Int, build: ProtoWriter.() -> Unit) =
        bytes(field, ProtoWriter().apply(build).toByteArray())

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun raw(value: Long) {
        var v = value
        while (v and 0x7fL.inv() != 0L) {
            out.write(((v and 0x7f) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }
}

data class FakeFrame(val relPc: Long, val function: String, val file: String)

/**
 * Secrets planted in every free-form field of [syntheticTombstone] that real
 * tombstones fill with device or memory content. Entirely made up.
 */
object PlantedSecrets {
    const val HOSTNAME = "brave-falcon.rousecontext.com"
    const val INTEGRATION = "health-k7q2"
    const val EMAIL = "someone@example.com"
    const val TOKEN = "hunter2tok"
    const val FINGERPRINT = "acme/widget/widget:14/UP1A.1/99:user/release-keys"
    const val FILE_NAME = "secretfile"
    const val INSTALL_DIR = "k3yR4nd0m"

    val all = listOf(HOSTNAME, INTEGRATION, EMAIL, TOKEN, FINGERPRINT, FILE_NAME, INSTALL_DIR)
}

/**
 * A synthetic tombstone following AOSP `debuggerd/proto/tombstone.proto`, with
 * [PlantedSecrets] in the thread names, registers, memory dumps, abort message,
 * command line, mappings, open files and logs.
 */
fun syntheticTombstone(
    frames: List<FakeFrame>,
    signal: Int = 11,
    pid: Long = 4242,
    loadBias: Long = 0x7000_0000
): ByteArray = ProtoWriter().apply {
    val secrets = with(PlantedSecrets) { "https://$INTEGRATION.$HOSTNAME/?u=$EMAIL&t=$TOKEN" }
    varint(1, 1)
    string(2, PlantedSecrets.FINGERPRINT)
    string(4, "2027-01-01 00:00:00")
    varint(5, pid)
    varint(6, pid + 1)
    varint(7, 10123)
    string(8, "u:r:untrusted_app:s0:$secrets")
    string(9, "com.rousecontext")
    string(9, secrets)
    message(10) {
        varint(1, signal.toLong())
        string(2, secrets)
        string(4, secrets)
        varint(8, 1)
        varint(9, loadBias + 0x10)
        message(10) { bytes(4, secrets.toByteArray()) }
    }
    string(14, "abort: $secrets")
    message(15) { string(1, secrets) }
    message(16) {
        varint(1, pid)
        message(2) { thread(pid, "main $secrets", listOf(OTHER_THREAD_FRAME), loadBias, secrets) }
    }
    message(16) {
        varint(1, pid + 1)
        message(2) { thread(pid + 1, secrets, frames, loadBias, secrets) }
    }
    message(17) {
        varint(1, loadBias)
        string(7, "/data/user/0/com.rousecontext/files/${PlantedSecrets.FILE_NAME}")
    }
    message(18) { message(2) { string(6, secrets) } }
    message(19) { string(2, "socket:$secrets") }
    message(21) { bytes(2, secrets.toByteArray()) }
}.toByteArray()

private val OTHER_THREAD_FRAME = FakeFrame(0x99, "other_thread_function", "/system/lib64/libc.so")

private fun ProtoWriter.thread(
    tid: Long,
    name: String,
    frames: List<FakeFrame>,
    loadBias: Long,
    secrets: String
) {
    varint(1, tid)
    string(2, name)
    message(3) {
        string(1, secrets)
        varint(2, loadBias)
    }
    frames.forEach { frame ->
        message(4) {
            varint(1, frame.relPc)
            varint(2, loadBias + frame.relPc)
            varint(3, loadBias + 0x1000)
            string(4, frame.function)
            varint(5, 12)
            string(6, frame.file)
            string(8, "0123456789abcdef0123456789abcdef")
        }
    }
    message(5) {
        string(2, secrets)
        bytes(4, secrets.toByteArray())
    }
    string(7, secrets)
    string(9, secrets)
}
