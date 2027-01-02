package com.rousecontext.app.support

import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlin.random.Random
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * What a native crash turns into before it leaves the device (issue #516).
 *
 * The expected payloads are files in `src/test/resources/native-crash`, and the
 * relay's `tests/native_crash_test.rs` feeds the same files through its real
 * sanitizer and fingerprint. Change one and both suites have to agree.
 */
@RunWith(RobolectricTestRunner::class)
class NativeCrashReportTest {

    @Test
    fun `payload is exactly the allowlisted extract`() {
        assertEquals(golden("crash_a.json"), payload(syntheticTombstone(CRASH_A)))
    }

    @Test
    fun `a crash differing only inside a long mangled symbol has its own payload`() {
        assertEquals(golden("crash_b.json"), payload(syntheticTombstone(CRASH_B)))
    }

    /** Same crash, next release: the code moved, the functions did not. */
    @Test
    fun `payload for the same crash in another build`() {
        val moved = CRASH_A.map {
            if (it.function.isEmpty()) it else it.copy(relPc = it.relPc + 64)
        }
        assertEquals(
            golden("crash_a_other_build.json"),
            payload(syntheticTombstone(moved), ReportAppVersion("1.2.0", 20))
        )
    }

    @Test
    fun `pid and load address do not affect the payload`() {
        assertEquals(
            golden("crash_a.json"),
            payload(syntheticTombstone(CRASH_A, pid = 31337, loadBias = 0x7abc_d000))
        )
    }

    @Test
    fun `planted secrets never reach the payload`() {
        val tombstone = syntheticTombstone(CRASH_A + UNTRUSTED_FRAMES)
        val raw = String(tombstone, Charsets.ISO_8859_1)
        val sent = payload(tombstone)

        assertTrue("control: nothing was sent", sent.contains("libhwui.so"))
        PlantedSecrets.all.forEach { secret ->
            assertTrue("control: $secret is not in the tombstone", raw.contains(secret))
            assertFalse("$secret leaked: $sent", sent.contains(secret))
        }
        assertFalse("another thread's stack leaked", sent.contains("other_thread_function"))
    }

    @Test
    fun `payload has no fields beyond the agreed ones`() {
        assertEquals(
            setOf(
                "STACK_TRACE",
                "APP_VERSION_NAME",
                "APP_VERSION_CODE",
                "ANDROID_VERSION",
                "PHONE_MODEL",
                "BRAND",
                "PACKAGE_NAME"
            ),
            JSONObject(payload(syntheticTombstone(CRASH_A))).keys().asSequence().toSet()
        )
    }

    @Test
    fun `unknown app version is left out`() {
        val keys = JSONObject(payload(syntheticTombstone(CRASH_A), version = null))
            .keys().asSequence().toSet()

        assertFalse("APP_VERSION_NAME" in keys)
        assertFalse("APP_VERSION_CODE" in keys)
    }

    /** File names in this directory are flattened paths, old app directories included. */
    @Test
    fun `dalvik-cache names do not expose other apps`() {
        val frame = FakeFrame(
            1,
            "com.other.legacyapp.Foo.bar",
            "/data/dalvik-cache/arm64/data@app@com.other.legacyapp-1@base.apk@classes.dex"
        )

        val stack = stackTrace(syntheticTombstone(CRASH_A + frame))!!

        assertFalse(stack, stack.contains("legacyapp"))
        assertTrue(stack, stack.endsWith("\n\tat unknown"))
    }

    /** With no known module every such crash would look the same, so it is not reported. */
    @Test
    fun `no stack trace without a frame from a known module`() {
        assertNotNull("control", stackTrace(syntheticTombstone(CRASH_A)))
        assertNull(stackTrace(syntheticTombstone(UNTRUSTED_FRAMES)))
        assertNull(stackTrace(syntheticTombstone(emptyList())))
    }

    @Test
    fun `very deep stack stays under the relay's truncation limit`() {
        val deep = List(500) { FakeFrame(it.toLong(), "f$it" + "x".repeat(2_000), LIBC) }

        val stack = stackTrace(syntheticTombstone(deep))!!

        assertTrue("was ${stack.length}", stack.length < 16_000)
    }

    @Test
    fun `symbol text cannot add lines or break out of the code block`() {
        val hostile = FakeFrame(1, "a\n```\n@someone #1 <!-- x -->(b)", LIBC)

        val stack = stackTrace(syntheticTombstone(listOf(hostile)))!!

        assertEquals(2, stack.lines().size)
        assertFalse(stack.contains(Regex("[`@#!]{1}someone|```|<!--")))
    }

    @Test
    fun `truncated tombstone never throws`() {
        val whole = syntheticTombstone(CRASH_A)
        assertNotNull("control", NativeTombstone.parse(ByteArrayInputStream(whole)))

        for (length in whole.indices) {
            NativeTombstone.parse(ByteArrayInputStream(whole, 0, length))
        }
    }

    @Test
    fun `corrupted tombstone never throws`() {
        val whole = syntheticTombstone(CRASH_A)
        val random = Random(SEED)
        repeat(5_000) {
            val bytes = whole.copyOf()
            repeat(4) { bytes[random.nextInt(bytes.size)] = random.nextInt().toByte() }
            NativeTombstone.parse(ByteArrayInputStream(bytes))?.let(NativeCrashReport::stackTrace)
        }
        repeat(5_000) {
            val bytes = random.nextBytes(random.nextInt(200))
            NativeTombstone.parse(ByteArrayInputStream(bytes))?.let(NativeCrashReport::stackTrace)
        }
    }

    @Test
    fun `length prefix beyond the input is rejected`() {
        // Field 16, length-delimited, claiming 2^63 - 1 bytes.
        val bytes = byteArrayOf(0x82.toByte(), 0x01) +
            ByteArray(8) { 0xff.toByte() } + byteArrayOf(0x7f)

        assertNull(NativeTombstone.parse(ByteArrayInputStream(bytes)))
    }

    @Test
    fun `endless trace is abandoned`() {
        var read = 0L
        val endless = object : InputStream() {
            override fun read(): Int = 0.also { read++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int = len.also { read += len }
        }

        assertNull(NativeTombstone.parse(endless))
        assertTrue("read $read bytes", read in 1..(16L * 1024 * 1024))
    }

    private fun stackTrace(tombstone: ByteArray): String? =
        NativeTombstone.parse(ByteArrayInputStream(tombstone))?.let(NativeCrashReport::stackTrace)

    private fun payload(
        tombstone: ByteArray,
        version: ReportAppVersion? = ReportAppVersion("1.1.9", 19)
    ): String = NativeCrashReport.payload(stackTrace(tombstone).orEmpty(), DEVICE, version)

    private fun golden(name: String): String =
        javaClass.getResource("/native-crash/$name")!!.readText().trim()

    companion object {
        const val LIBC = "/apex/com.android.runtime/lib64/bionic/libc.so"
        private const val APK =
            "/data/app/~~${PlantedSecrets.INSTALL_DIR}==/com.rousecontext-x==/base.apk"
        private const val SEED = 516

        val DEVICE = ReportDevice("com.rousecontext", "16", "Pixel 6 Pro", "google")

        private fun crash(innermost: String) = listOf(
            FakeFrame(0x1a2b0, innermost, "/system/lib64/libhwui.so"),
            FakeFrame(0x5f0, "", "$APK!libdatastore_shared_counter.so"),
            FakeFrame(
                0x77c,
                "(anonymous namespace)::Looper::pollInner(int, std::string const&)",
                "/system/lib64/libutils.so"
            ),
            FakeFrame(
                0x3c4,
                "art_quick_generic_jni_trampoline",
                "/apex/com.android.art/lib64/libart.so"
            ),
            FakeFrame(0x9c0, "__pthread_start", LIBC)
        )

        val CRASH_A = crash("_ZN7android10uirenderer12renderthread12RenderThread10threadLoopEv")
        val CRASH_B = crash("_ZN7android10uirenderer12renderthread12RenderThread10requireGlEv")

        /** File and symbol names here come from app data or anonymous memory. */
        val UNTRUSTED_FRAMES = listOf(
            FakeFrame(
                0x10,
                PlantedSecrets.TOKEN,
                "/data/user/0/com.rousecontext/files/${PlantedSecrets.FILE_NAME}.so"
            ),
            FakeFrame(0x20, PlantedSecrets.TOKEN, "<anonymous:7000beef>"),
            FakeFrame(0x30, PlantedSecrets.TOKEN, "[anon:${PlantedSecrets.FILE_NAME}]")
        )
    }
}
