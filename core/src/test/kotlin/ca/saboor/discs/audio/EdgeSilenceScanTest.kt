package ca.saboor.discs.audio

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class EdgeSilenceScanTest {
    @Test fun `silent edges are removed while interior pauses remain on the timeline`() {
        val scan = EdgeSilenceScan(20000)
        for (time in 0L until 1000L step 20) scan.head(time, true)
        scan.head(1000, false)
        for (time in 5000L until 20000L step 20)
            scan.tail(time, time in 7000L..8000L || time >= 19000L)
        assertEquals(SongEdges(1000, 19000), scan.result())
    }
    @Test fun `incomplete scans never infer a silent ending`() {
        val scan = EdgeSilenceScan(20000)
        scan.head(0, false)
        for (time in 5000L until 10000L step 20) scan.tail(time, true)
        assertEquals(SongEdges(0, 20000), scan.result())
    }
    @Test fun `missing opening frames cannot be treated as silence`() {
        val late = EdgeSilenceScan(20000)
        late.head(1000, true)
        late.head(1020, false)
        assertEquals(0L, late.result().startMs)

        val gap = EdgeSilenceScan(20000)
        for (time in 0L until 200L step 20) gap.head(time, true)
        gap.head(1000, true)
        gap.head(1020, false)
        assertEquals(200L, gap.result().startMs)
    }

    @Test fun `a seek gap or out of order frame invalidates an otherwise complete tail`() {
        for (unexpected in listOf(5100L, 10000L)) {
            val scan = EdgeSilenceScan(20000)
            for (time in 5000L until 6000L step 20) scan.tail(time, true)
            for (time in unexpected until 20000L step 20) scan.tail(time, true)
            assertEquals(20000L, scan.result().endMs)
        }
    }

    @Test fun `missing final frames leave the original end even within the trim threshold`() {
        val scan = EdgeSilenceScan(20000)
        for (time in 5000L until 19940L step 20) scan.tail(time, true)
        assertEquals(20000L, scan.result().endMs)
    }

    @Test fun `seek rounding never trims before the scanned window`() {
        for (firstFrame in listOf(4980L, 5020L)) {
            val scan = EdgeSilenceScan(20003)
            for (time in firstFrame until 20003L step 20) scan.tail(time, true)
            assertEquals(maxOf(5003L, firstFrame), scan.result().endMs)
        }
    }

    @Test fun `audible edges and fully silent songs retain safe original bounds`() {
        val scan = EdgeSilenceScan(1000)
        scan.head(0, false)
        for (time in 0L until 1000L step 20) scan.tail(time, false)
        assertEquals(SongEdges(0, 1000), scan.result())
        val silent = EdgeSilenceScan(1000)
        for (time in 0L until 1000L step 20) { silent.head(time, true); silent.tail(time, true) }
        assertEquals(SongEdges(0, 1000), silent.result())
    }
}
