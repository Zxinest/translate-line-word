package com.github.ahatem.qtranslate.app

import java.io.PrintWriter
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

object SingleInstanceGuard {
    private val desktop = InstancePort(49185)
    fun tryLock(onFocusRequested: () -> Unit): Boolean = desktop.tryLock(onFocusRequested)
    fun release() = desktop.release()
}

/** A zero port lets a readiness check exercise the same handoff without focusing a user's app. */
internal class InstancePort(private val port: Int) {
    private val focusSignal = "FOCUS"
    private var serverSocket: ServerSocket? = null


    fun tryLock(onFocusRequested: () -> Unit): Boolean {
        val targetPort = serverSocket?.localPort?.takeIf { port == 0 } ?: port
        return try {
            val listener = ServerSocket(targetPort, 1, InetAddress.getByName("localhost"))
            serverSocket = listener
            Thread {
                while (true) {
                    // Checked before each accept, not only after a failure: release() closes
                    // this socket from another thread, and accept() on a closed socket throws
                    // immediately, which would otherwise spin the loop until the JVM exits.
                    if (listener.isClosed) break
                    runCatching {
                        listener.accept().use { client ->
                            val signal = client.getInputStream().bufferedReader().readLine()
                            if (signal == focusSignal) onFocusRequested()
                        }
                    }
                }
            }.apply { isDaemon = true }.start()
            true
        } catch (_: BindException) {
            runCatching {
                Socket(InetAddress.getByName("localhost"), targetPort).use { socket ->
                    PrintWriter(socket.getOutputStream(), true).println(focusSignal)
                }
            }
            false
        }
    }

    fun release() {
        serverSocket?.close()
    }
}
