package io.github.jhspetersson.turtlecommander.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePropertiesCommandResultTest {

    private val windows = System.getProperty("os.name").startsWith("Windows")

    private fun shell(script: String): List<String> =
        if (windows) listOf("cmd", "/c", script) else listOf("sh", "-c", script)

    @Test
    fun `a command that exits with an error is a failure`() {
        assertFalse(NativeProperties.startedWithoutFailing(shell("exit 3"), budgetMillis = 20_000))
    }

    @Test
    fun `a command that exits cleanly is a success`() {
        assertTrue(NativeProperties.startedWithoutFailing(shell("exit 0"), budgetMillis = 20_000))
    }

    @Test
    fun `a command that is not installed is a failure`() {
        assertFalse(NativeProperties.startedWithoutFailing(listOf("turtle-commander-no-such-command")))
    }

    @Test
    fun `a command still running after the wait is taken as showing its window`() {
        val waiting = if (windows) shell("ping -n 4 127.0.0.1") else shell("sleep 3")

        assertTrue(NativeProperties.startedWithoutFailing(waiting, budgetMillis = 200))
    }
}
