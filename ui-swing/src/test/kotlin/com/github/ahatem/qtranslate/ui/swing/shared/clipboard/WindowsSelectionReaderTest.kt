package com.github.ahatem.qtranslate.ui.swing.shared.clipboard

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WindowsSelectionReaderTest {
    private fun helper(mode: String): ProcessBuilder {
        val classpath = listOf(SelectionFixture::class.java, Unit::class.java)
            .joinToString(File.pathSeparator) { File(it.protectionDomain.codeSource.location.toURI()).path }
        return ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").absolutePath,
            "-cp", classpath, SelectionFixture::class.java.name, mode
        )
    }

    @Test
    fun `multi-buffer UTF-8 selection is complete`() = runBlocking {
        val text = withTimeout(5000) { WindowsSelectionReader.readHelper(helper("long")) }
        assertEquals("中英abc".repeat(20000), text)
    }

    @Test
    fun `reject oversized or unsuccessful output`() = runBlocking {
        withTimeout(5000) {
            assertNull(WindowsSelectionReader.readHelper(helper("oversized")))
            assertNull(WindowsSelectionReader.readHelper(helper("failure")))
        }
    }

    @Test
    fun `blocked provider can be interrupted`() = runBlocking {
        val start = System.nanoTime()
        assertNull(withTimeoutOrNull(300) { WindowsSelectionReader.readHelper(helper("blocked")) })
        kotlin.test.assertTrue(System.nanoTime() - start < 5_000_000_000L)
    }
}

private object SelectionFixture {
    @JvmStatic
    fun main(args: Array<String>) {
        when (args.single()) {
            "long" -> System.out.write("中英abc".repeat(20000).toByteArray())
            "oversized" -> System.out.write(ByteArray(400001))
            "failure" -> {
                System.out.print("partial")
                kotlin.system.exitProcess(1)
            }
            "blocked" -> Thread.sleep(10000)
        }
        System.out.flush()
    }
}
