package com.rousecontext.app.support

import java.io.InputStream

/** The only parts of a tombstone that are ever read out of it. */
data class NativeCrash(val signal: Int, val frames: List<NativeFrame>)

/** A backtrace frame of the crashing thread, still holding device-side strings. */
data class NativeFrame(val relPc: Long, val function: String, val file: String)

object NativeTombstone {
    fun parse(input: InputStream): NativeCrash? = null
}
