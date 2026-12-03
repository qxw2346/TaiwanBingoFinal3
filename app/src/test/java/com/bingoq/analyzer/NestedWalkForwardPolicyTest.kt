package com.bingoq.analyzer

import com.bingoq.analyzer.algorithm.NestedWalkForwardPolicy
import org.junit.Assert.*
import org.junit.Test

class NestedWalkForwardPolicyTest {
    @Test
    fun requiredHistoryAndLatestInnerBlockLeaveOneHundredOlderDraws() {
        assertEquals(360, NestedWalkForwardPolicy.MIN_HISTORY_DRAWS)
        val latestOuterFold = NestedWalkForwardPolicy.innerValidationRange(
            fold = NestedWalkForwardPolicy.OUTER_FOLDS - 1,
            inner = NestedWalkForwardPolicy.INNER_FOLDS - 1
        )
        assertEquals(240, latestOuterFold.start)
        assertEquals(260, latestOuterFold.endExclusive)
        assertTrue(
            NestedWalkForwardPolicy.hasMinimumOlderTraining(
                NestedWalkForwardPolicy.MIN_HISTORY_DRAWS,
                latestOuterFold
            )
        )
        assertFalse(
            NestedWalkForwardPolicy.hasMinimumOlderTraining(
                NestedWalkForwardPolicy.MIN_HISTORY_DRAWS - 1,
                latestOuterFold
            )
        )
    }

    @Test
    fun outerTestBlocksAreDisjointAndFortyPeriodsEach() {
        val ranges = (0 until NestedWalkForwardPolicy.OUTER_FOLDS)
            .map { NestedWalkForwardPolicy.outerRange(it) }
        assertEquals(5, ranges.size)
        ranges.forEach { assertEquals(40, it.size) }
        for (i in 0 until ranges.lastIndex) {
            assertEquals(ranges[i].endExclusive, ranges[i + 1].start)
        }
    }

    @Test
    fun promotionRequiresFourOfFiveWinsAndPositivePairedConfidenceBound() {
        assertTrue(
            NestedWalkForwardPolicy.promotionApproved(
                outerFoldTop3Gains = listOf(0.02, 0.01, 0.03, -0.01, 0.02),
                pooledTop3Gain = 0.014,
                pairedTop3CiLow = 0.002,
                pooledTop5Gain = 0.0,
                pooledTop10Gain = 0.0,
                pooledTop20Gain = 0.0
            )
        )
        assertFalse(
            NestedWalkForwardPolicy.promotionApproved(
                outerFoldTop3Gains = listOf(0.02, 0.01, -0.01, -0.01, 0.02),
                pooledTop3Gain = 0.006,
                pairedTop3CiLow = 0.001,
                pooledTop5Gain = 0.0,
                pooledTop10Gain = 0.0,
                pooledTop20Gain = 0.0
            )
        )
        assertFalse(
            NestedWalkForwardPolicy.promotionApproved(
                outerFoldTop3Gains = listOf(0.02, 0.01, 0.03, -0.01, 0.02),
                pooledTop3Gain = 0.014,
                pairedTop3CiLow = 0.0,
                pooledTop5Gain = 0.0,
                pooledTop10Gain = 0.0,
                pooledTop20Gain = 0.0
            )
        )
    }

    @Test
    fun promotionRejectsMaterialTop5Regression() {
        assertFalse(
            NestedWalkForwardPolicy.promotionApproved(
                listOf(0.02, 0.01, 0.03, -0.01, 0.02),
                0.014, 0.002, -0.09, 0.0, 0.0
            )
        )
    }

    @Test
    fun promotionRejectsMaterialTop10OrTop20Regression() {
        val gains = listOf(0.02, 0.01, 0.03, -0.01, 0.02)
        assertFalse(
            NestedWalkForwardPolicy.promotionApproved(
                gains, 0.014, 0.002, 0.0, -0.11, 0.0
            )
        )
        assertFalse(
            NestedWalkForwardPolicy.promotionApproved(
                gains, 0.014, 0.002, 0.0, 0.0, -0.16
            )
        )
    }

    @Test
    fun promotionRejectsWrongFoldCountAndNonFiniteEvidence() {
        assertFalse(
            NestedWalkForwardPolicy.promotionApproved(
                listOf(0.1, 0.2, 0.3, 0.4), 0.2, 0.1, 0.0, 0.0, 0.0
            )
        )
        assertFalse(
            NestedWalkForwardPolicy.promotionApproved(
                listOf(0.1, 0.2, 0.3, 0.4, Double.NaN),
                0.2, 0.1, 0.0, 0.0, 0.0
            )
        )
    }
}
