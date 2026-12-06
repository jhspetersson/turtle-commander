package io.github.jhspetersson.turtlecommander.operation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ExecuteBitsTest {

    private val path = Path.of("some", "tool")

    @Test
    fun `a quick probe is answered at once and asked only once while it is fresh`() {
        val probes = AtomicInteger()
        val bits = ExecuteBits(probe = { probes.incrementAndGet(); true }, waitMillis = 10_000)

        assertTrue(bits.isExecutable(path))
        assertTrue(bits.isExecutable(path))

        assertEquals(1, probes.get())
    }

    @Test
    fun `a slow probe does not hold the caller and is used once it has answered`() {
        val release = CountDownLatch(1)
        val probes = AtomicInteger()
        val bits = ExecuteBits(probe = { probes.incrementAndGet(); release.await(30, TimeUnit.SECONDS); true }, waitMillis = 50)

        val started = System.nanoTime()
        assertFalse(bits.isExecutable(path))
        assertFalse(bits.isExecutable(path))
        val waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertTrue("waited $waited ms", waited < 2_000)
        release.countDown()
        val deadline = System.currentTimeMillis() + 10_000
        while (!bits.isExecutable(path) && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue(bits.isExecutable(path))
        assertEquals(1, probes.get())
    }

    @Test
    fun `an answer is asked again after it has aged`() {
        var now = 0L
        val probes = AtomicInteger()
        val bits = ExecuteBits(probe = { probes.incrementAndGet() == 1 }, waitMillis = 10_000, keepMillis = 1_000, clock = { now })

        assertTrue(bits.isExecutable(path))
        now = 5_000
        assertFalse(bits.isExecutable(path))

        assertEquals(2, probes.get())
    }

    @Test
    fun `a failing probe counts as not executable`() {
        val bits = ExecuteBits(probe = { throw java.io.IOException("gone") }, waitMillis = 10_000)

        assertFalse(bits.isExecutable(path))
    }
}
