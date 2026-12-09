package com.bingoq.analyzer

import com.bingoq.analyzer.algorithm.WeightLabEngine
import com.bingoq.analyzer.model.BingoDraw
import com.bingoq.analyzer.model.WeightConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WeightLabEngineTest {
    private fun history(count: Int): List<BingoDraw> =
        (count downTo 1).map { p ->
            val numbers = (0 until 20).map { ((p * 7 + it * 13) % 80) + 1 }.distinct().take(20)
            BingoDraw(p.toString(), "test", numbers)
        }

    @Test
    fun walkForwardReportUsesRequestedPeriodCount() {
        val report = WeightLabEngine.run(history(80), 50, 0.85, 0.25, WeightConfig.default())
        assertEquals(50, report.evaluatedPeriods)
        assertEquals("31", report.oldestCutoff)
        assertEquals("80", report.newestTarget)
        assertEquals("80", report.nextCutoff)
        assertEquals("81", report.nextTarget)
        assertEquals(12, report.results.size)
    }

    @Test
    fun allModelMetricsUseSameSampleSize() {
        val report = WeightLabEngine.run(history(70), 50, 0.90, 0.5, WeightConfig.default())
        report.results.forEach {
            assertEquals(50, it.top3.periods)
            assertEquals(50, it.top10.periods)
            assertEquals(50, it.top20.periods)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInsufficientHistory() {
        WeightLabEngine.run(history(50), 50, 0.85, 0.25, WeightConfig.default())
    }
}
