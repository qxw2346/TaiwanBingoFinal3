package com.bingoq.analyzer

import com.bingoq.analyzer.algorithm.WeightComparisonEngine
import com.bingoq.analyzer.model.BingoDraw
import com.bingoq.analyzer.model.WeightConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WeightComparisonEngineTest {
    private fun sampleHistory(size: Int): List<BingoDraw> =
        (size downTo 1).map { period ->
            val numbers = (0 until 20).map { offset -> ((period * 7 + offset * 13) % 80) + 1 }.distinct().take(20)
            BingoDraw(
                drawNo = (115000000L + period).toString(),
                drawTime = "",
                numbers = numbers
            )
        }

    @Test
    fun comparesAllWeightSetsOnSameFiftySettledTargetsAndReportsPairedDifferences() {
        val history = sampleHistory(80)
        val baseline = WeightConfig.default()
        val candidates = listOf(
            WeightComparisonEngine.Candidate("預設", baseline),
            WeightComparisonEngine.Candidate("相同權重", baseline.copy(mode = "COPY")),
            WeightComparisonEngine.Candidate("等權重", WeightConfig(1,1,1,1,1,1,1,1,1))
        )

        val report = WeightComparisonEngine.compare(history, candidates, 50)

        assertEquals(50, report.periods)
        assertEquals(history.first().drawNo, report.newestTargetPeriod)
        assertEquals(history[1].drawNo, report.newestTargetReferenceCutoffPeriod)
        assertEquals(history[49].drawNo, report.oldestTargetPeriod)
        assertEquals(history[50].drawNo, report.oldestTargetReferenceCutoffPeriod)
        assertEquals(3, report.results.size)
        assertEquals(report.results[0].totalTop3, report.results[1].totalTop3)
        assertEquals(report.results[0].totalTop10, report.results[1].totalTop10)
        assertEquals(report.results[0].totalTop20, report.results[1].totalTop20)
        assertEquals(0, report.results[1].top3WinsVsDefault)
        assertEquals(50, report.results[1].top3TiesVsDefault)
        assertEquals(0, report.results[1].top3LossesVsDefault)
        assertEquals(0.0, report.results[1].pairedTop3DiffCiLow, 0.0)
        assertEquals(0.0, report.results[1].pairedTop3DiffCiHigh, 0.0)
        assertTrue(report.results.all { it.averageTop3 in 0.0..3.0 })
        assertTrue(report.results.all { it.averageTop10 in 0.0..10.0 })
        assertTrue(report.results.all { it.averageTop20 in 0.0..20.0 })
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesInsufficientHistoryInsteadOfChangingSampleWindow() {
        WeightComparisonEngine.compare(
            sampleHistory(50),
            listOf(
                WeightComparisonEngine.Candidate("A", WeightConfig.default()),
                WeightComparisonEngine.Candidate("B", WeightConfig(1,1,1,1,1,1,1,1,1))
            ),
            50
        )
    }
}
