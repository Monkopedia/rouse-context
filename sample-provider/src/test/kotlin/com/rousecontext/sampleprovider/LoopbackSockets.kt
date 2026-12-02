package com.rousecontext.sampleprovider

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * A connected pair of real loopback TCP sockets: the JVM stand-in for
 * `ParcelFileDescriptor.createSocketPair()`. Real kernel sockets, so partial
 * reads, back-pressure on large writes, and EOF behave as they do on device.
 */
object LoopbackSockets {
    fun pair(): Pair<Socket, Socket> = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use {
        val client = Socket(InetAddress.getLoopbackAddress(), it.localPort)
        val server = it.accept()
        client to server
    }
}
