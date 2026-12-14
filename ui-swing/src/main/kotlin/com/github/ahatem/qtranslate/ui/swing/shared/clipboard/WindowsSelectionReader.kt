package com.github.ahatem.qtranslate.ui.swing.shared.clipboard

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Reads the focused selection through Windows accessibility without changing the clipboard. */
internal object WindowsSelectionReader {
    private interface ForegroundWindow : StdCallLibrary {
        fun GetForegroundWindow(): Pointer?
        fun GetWindowThreadProcessId(hwnd: Pointer, pid: com.sun.jna.ptr.IntByReference): Int
    }

    private val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    private val windows by lazy { Native.load("user32", ForegroundWindow::class.java) }
    private val executable by lazy {
        System.getProperty("jpackage.app-path")?.let { File(it).parentFile }
            ?.resolve("OfficeSelection.exe")?.takeIf(File::isFile)
    }

    fun isAppInForeground(): Boolean? {
        if (!isWindows) return null
        return runCatching {
            val window = windows.GetForegroundWindow() ?: return null
            val pid = com.sun.jna.ptr.IntByReference()
            if (windows.GetWindowThreadProcessId(window, pid) == 0) null
            else pid.value.toLong() == ProcessHandle.current().pid()
        }.getOrNull()
    }

    suspend fun read(): String? {
        if (!isWindows) return null
        val helper = executable ?: return null
        val window = runCatching { windows.GetForegroundWindow() }.getOrNull() ?: return null
        return kotlinx.coroutines.withTimeoutOrNull(900) {
            readHelper(ProcessBuilder(helper.absolutePath))?.trim()
                ?.takeIf { it.isNotEmpty() && windows.GetForegroundWindow() == window }
        }
    }

    internal suspend fun readHelper(builder: ProcessBuilder): String? =
        runInterruptible(Dispatchers.IO) {
            val process = try {
                builder.redirectError(ProcessBuilder.Redirect.DISCARD).start()
            } catch (_: IOException) {
                return@runInterruptible null
            }
            try {
                process.inputStream.use { stream ->
                    val result = java.io.ByteArrayOutputStream()
                    val bytes = ByteArray(8192)
                    // Drain large selections while the child is alive. A timed wait wakes
                    // on exit and remains interruptible if a native provider hangs.
                    while (true) {
                        val running = process.isAlive
                        val available = stream.available()
                        if (available == 0) {
                            if (!running) break
                            process.waitFor(10, TimeUnit.MILLISECONDS)
                            continue
                        }
                        val count = stream.read(bytes, 0, minOf(bytes.size, available))
                        if (count < 0) break
                        if (result.size() + count > 400000) return@runInterruptible null
                        result.write(bytes, 0, count)
                    }
                    if (!process.isAlive && process.exitValue() == 0) result.toString(Charsets.UTF_8) else null
                }
            } catch (_: IOException) {
                null
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }
}
