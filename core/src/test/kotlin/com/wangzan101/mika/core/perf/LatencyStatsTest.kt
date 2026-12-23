package com.wangzan101.mika.core.perf

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class LatencyStatsTest {

    @Test fun p50P95MaxCountOnHundredSamples() {
        val stats = LatencyStats()
        // Ghi ngược thứ tự để chắc chắn percentile tính trên mẫu đã sắp xếp, không theo thứ tự ghi.
        for (ms in 100 downTo 1) stats.record("tree-read", ms.toDouble())
        val s = stats.stats("tree-read")!!
        assertEquals(100, s.count)
        assertEquals(50.0, s.p50Ms, 0.0)
        assertEquals(95.0, s.p95Ms, 0.0)
        assertEquals(100.0, s.maxMs, 0.0)
        assertEquals(1.0, s.lastMs, 0.0)
    }

    @Test fun singleSampleAndEmptyStage() {
        val stats = LatencyStats()
        assertNull(stats.stats("diff"))
        assertTrue(stats.snapshot().isEmpty())
        stats.record("diff", 7.5)
        val s = stats.stats("diff")!!
        assertEquals(1, s.count)
        assertEquals(7.5, s.p50Ms, 0.0)
        assertEquals(7.5, s.p95Ms, 0.0)
        assertEquals(7.5, s.maxMs, 0.0)
    }

    @Test fun ringBufferKeepsOnlyNewestSamples() {
        val stats = LatencyStats(capacityPerStage = 5)
        for (ms in 1..10) stats.record("screenshot", ms.toDouble())
        val s = stats.stats("screenshot")!!
        // Chỉ còn 6..10: mẫu cũ bị đẩy ra, bộ nhớ bị chặn theo capacityPerStage.
        assertEquals(5, s.count)
        assertEquals(8.0, s.p50Ms, 0.0)
        assertEquals(10.0, s.p95Ms, 0.0)
        assertEquals(10.0, s.maxMs, 0.0)
        assertEquals(10.0, s.lastMs, 0.0)
    }

    @Test fun stagesAreSeparateAndCapped() {
        val stats = LatencyStats(maxStages = 2)
        stats.record("tree-read", 10.0)
        stats.record("diff", 2.0)
        stats.record("tap", 99.0) // vượt trần stage: bỏ qua, không phình bộ nhớ
        assertEquals(10.0, stats.stats("tree-read")!!.p50Ms, 0.0)
        assertEquals(2.0, stats.stats("diff")!!.p50Ms, 0.0)
        assertNull(stats.stats("tap"))
        assertEquals(listOf("tree-read", "diff"), stats.snapshot().map { it.stage })
    }

    @Test fun invalidSamplesIgnored() {
        val stats = LatencyStats()
        stats.record("settle", -1.0)
        stats.record("settle", Double.NaN)
        stats.record("settle", Double.POSITIVE_INFINITY)
        stats.record("", 5.0)
        assertNull(stats.stats("settle"))
        stats.recordNanos("settle", 2_500_000)
        assertEquals(2.5, stats.stats("settle")!!.p50Ms, 0.0)
    }

    @Test fun snapshotTextAndJsonAreCompact() {
        val stats = LatencyStats()
        stats.record("tree-read", 8.0)
        stats.record("tree-read", 12.0)
        assertEquals("tree-read count=2 p50=8.0ms p95=12.0ms max=12.0ms", stats.snapshotText())
        assertEquals(
            "[{\"stage\":\"tree-read\",\"count\":2,\"p50Ms\":8.0,\"p95Ms\":12.0,\"maxMs\":12.0,\"lastMs\":12.0}]",
            stats.snapshotJson(),
        )
        stats.clear()
        assertTrue(stats.snapshot().isEmpty())
        assertEquals("[]", stats.snapshotJson())
    }

    @Test fun concurrentRecordsAreNotLost() {
        val stats = LatencyStats(capacityPerStage = 10_000)
        val threads = (1..8).map {
            thread { repeat(1_000) { stats.record("tap", 1.0) } }
        }
        threads.forEach { it.join() }
        assertEquals(8_000, stats.stats("tap")!!.count)
    }

    @Test fun measureRecordsAndReturnsValue() = runTest {
        val stats = LatencyStats()
        val (value, ms) = stats.timed("observe") { 42 }
        assertEquals(42, value)
        assertTrue(ms >= 0)
        assertEquals(1, stats.stats("observe")!!.count)
        assertEquals("x", stats.measure("observe") { "x" })
        assertEquals(2, stats.stats("observe")!!.count)
    }
}
