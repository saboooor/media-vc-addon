package ca.saboor.discs.screen

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class H264OutputMonitorTest {
    private val monitor = H264OutputMonitor(timeoutNanos = 30)

    @Test fun `the first frame after an input gap starts a new output window`() {
        assertFalse(monitor.stalledOnInput(100))
        monitor.onOutput(105)
        assertFalse(monitor.stalledOnInput(110))
        assertFalse(monitor.stalledOnInput(200))
        assertFalse(monitor.stalledOnInput(210))
        assertFalse(monitor.stalledOnInput(220))
        monitor.onOutput(228)
        assertFalse(monitor.stalledOnInput(240))
    }

    @Test fun `ongoing submissions cannot hide a stalled encoder`() {
        for (time in 0L..30L) assertFalse(monitor.stalledOnInput(time))
        assertTrue(monitor.stalledOnInput(31))
    }

    @Test fun `a resumed source still falls back if no new output arrives`() {
        assertFalse(monitor.stalledOnInput(-50))
        monitor.onOutput(-49)
        for (time in 100L..130L) assertFalse(monitor.stalledOnInput(time))
        assertTrue(monitor.stalledOnInput(131))
    }
}
