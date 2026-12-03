package com.rousecontext.integrations.external

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A [ProviderLink] over Rouse's end of a `ParcelFileDescriptor.createSocketPair()`.
 *
 * Each stream owns its own dup of [socket] (which is closed here), and closing
 * either one first shuts the socket down with `Os.shutdown`: closing a
 * descriptor does NOT wake a thread blocked in `read()` on it, shutting the
 * socket down does, and it also gives the provider EOF (#855).
 *
 * @param onDeathHook registers the death callback (Binder `linkToDeath` for a
 *   real provider)
 * @param onClose runs once on [close], after the streams are closed (unbind)
 */
class ParcelSocketLink(
    socket: ParcelFileDescriptor,
    private val onDeathHook: (() -> Unit) -> Unit = {},
    private val onClose: () -> Unit = {}
) : ProviderLink {
    private val readSide = socket.dup()
    private val writeSide = socket.dup()
    private val closed = AtomicBoolean(false)

    init {
        closeQuietly(socket)
    }

    override val input: InputStream =
        object : ParcelFileDescriptor.AutoCloseInputStream(readSide) {
            override fun close() {
                shutdownQuietly(readSide)
                super.close()
            }
        }

    override val output: OutputStream =
        object : ParcelFileDescriptor.AutoCloseOutputStream(writeSide) {
            override fun close() {
                shutdownQuietly(writeSide)
                super.close()
            }
        }

    override fun onDeath(block: () -> Unit) = onDeathHook(block)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        closeQuietly(input)
        closeQuietly(output)
        onClose()
    }

    private companion object {
        fun shutdownQuietly(fd: ParcelFileDescriptor) {
            try {
                Os.shutdown(fd.fileDescriptor, OsConstants.SHUT_RDWR)
            } catch (_: ErrnoException) {
                // Already shut down, or the peer is gone.
            }
        }

        fun closeQuietly(closeable: java.io.Closeable) {
            try {
                closeable.close()
            } catch (_: IOException) {
                // Already closed.
            }
        }
    }
}
