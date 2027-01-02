package com.rousecontext.app.support

import org.json.JSONObject

/** App and device fields sent with a report; the same ones the relay already publishes. */
data class ReportDevice(
    val packageName: String,
    val androidVersion: String,
    val model: String,
    val brand: String
)

/** The installed app version. */
data class ReportAppVersion(val name: String, val code: Long)

/**
 * Turns a [NativeCrash] into the JSON that leaves the device (issue #516).
 *
 * The report becomes a public GitHub issue, so it is built up from an allowlist
 * instead of being cut down from the tombstone. Per frame it holds the library's
 * file name without its path, the function name, and the offset in the library.
 *
 * ## Shape
 *
 * The relay files `STACK_TRACE` and fingerprints its first line plus the first
 * eight `at ` lines, each up to the first `(`. So frames are written as
 *
 * ```
 * native.SIGSEGV
 * 	at libhwui.so!android::Foo::bar(+0x1a2b0)
 * ```
 *
 * which keeps offsets out of the fingerprint wherever the function is known. A
 * frame without a symbol is `libfoo.so+0x5f0`: the offset is all that identifies
 * it, and being relative to the library it does not vary with load address.
 *
 * The relay also redacts any run of 32 or more token characters, before it
 * fingerprints. Mangled C++ symbols are often that long, and two different ones
 * would become the same text, so long runs are broken up with `|`. Remove the
 * `|` to demangle a symbol.
 */
object NativeCrashReport {

    /**
     * The synthetic stack trace, or null if no frame is in a module we can name:
     * then only the signal is known, and that would file unrelated crashes
     * together.
     */
    fun stackTrace(crash: NativeCrash): String? {
        val frames = crash.frames.take(MAX_FRAMES).map(::describe)
        if (frames.all { it == UNKNOWN }) return null
        return frames.joinToString(
            separator = "",
            prefix = "native.${SIGNALS[crash.signal] ?: "SIGNAL_${crash.signal}"}"
        ) { "\n\tat $it" }
    }

    /** @param version the version that crashed, or null if that is not known. */
    fun payload(stackTrace: String, device: ReportDevice, version: ReportAppVersion?): String =
        JSONObject().apply {
            put("STACK_TRACE", stackTrace)
            if (version != null) {
                put("APP_VERSION_NAME", version.name)
                put("APP_VERSION_CODE", version.code)
            }
            put("ANDROID_VERSION", device.androidVersion)
            put("PHONE_MODEL", device.model)
            put("BRAND", device.brand)
            put("PACKAGE_NAME", device.packageName)
        }.toString()

    private fun describe(frame: NativeFrame): String {
        val module = moduleName(frame.file) ?: return UNKNOWN
        val offset = "+0x${frame.relPc.toULong().toString(HEX)}"
        val function = frame.function
            .take(MAX_FUNCTION_CHARS)
            .replace('(', '[')
            .replace(')', ']')
            .replace(NOT_SYMBOL_CHARS, "_")
        return if (function.isBlank()) {
            breakLongRuns(module) + offset
        } else {
            breakLongRuns("$module!$function") + "($offset)"
        }
    }

    /**
     * The file name of a library or app package, without its path. Null for
     * anything outside the places code is installed: names of anonymous memory
     * and of files in app data are chosen at runtime, so neither they nor the
     * symbols in them are sent.
     */
    private fun moduleName(file: String): String? {
        if (CODE_DIRECTORIES.none(file::startsWith)) return null
        // A library loaded straight from an APK is `/path/base.apk!libfoo.so`.
        return file.substringAfterLast('/').substringAfterLast('!')
            .replace('@', '_')
            .takeIf(MODULE_NAME::matches)
    }

    private fun breakLongRuns(text: String): String =
        text.replace(LONG_RUN) { it.value.chunked(RUN_CHUNK).joinToString("|") }

    private const val UNKNOWN = "unknown"
    private const val HEX = 16

    /** With [MAX_FUNCTION_CHARS], keeps a report under the relay's 16,000 characters. */
    private const val MAX_FRAMES = 32
    private const val MAX_FUNCTION_CHARS = 300
    private const val RUN_CHUNK = 24

    /** The relay's `long_token_re`. */
    private val LONG_RUN = Regex("[A-Za-z0-9_-]{32,}")
    private val NOT_SYMBOL_CHARS = Regex("""[^A-Za-z0-9_$.:<>~,*&\[\]+= -]""")
    private val MODULE_NAME = Regex("""[A-Za-z0-9_.+-]{1,80}""")

    /**
     * Not `/data/dalvik-cache/`: file names there are flattened paths, which can
     * hold another app's package name.
     */
    private val CODE_DIRECTORIES = listOf(
        "/system/",
        "/system_ext/",
        "/apex/",
        "/vendor/",
        "/product/",
        "/odm/",
        "/data/app/",
        "/data/misc/apexdata/"
    )

    private val SIGNALS = mapOf(
        4 to "SIGILL",
        5 to "SIGTRAP",
        6 to "SIGABRT",
        7 to "SIGBUS",
        8 to "SIGFPE",
        11 to "SIGSEGV",
        16 to "SIGSTKFLT",
        31 to "SIGSYS"
    )
}
