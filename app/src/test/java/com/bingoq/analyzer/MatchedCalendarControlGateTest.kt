package com.bingoq.analyzer

import com.bingoq.analyzer.model.MatchedCalendarControlGate
import com.bingoq.analyzer.model.MatchedControlFold
import com.bingoq.analyzer.model.MatchedControlStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchedCalendarControlGateTest {
    private fun folds(model: List<Double>, flat: List<Double>, period: List<Double>) =
        model.indices.map { i ->
            MatchedControlFold(i + 1, 10, model[i], flat[i], period[i])
        }

    @Test
    fun passesOnlyWhenBothControlsAreBeatenInFourOfFiveFolds() {
        val result = MatchedCalendarControlGate.evaluateMatchedCalendarGate(
            folds(
                listOf(7.0, 7.0, 7.0, 7.0, 5.0),
                listOf(6.0, 6.0, 6.0, 6.0, 6.0),
                listOf(6.0, 6.0, 6.0, 6.0, 6.0)
            )
        )
        assertEquals(MatchedControlStatus.PASS_MATCHED_CONTROL, result.status)
        assertEquals(4, result.winVsFlat)
        assertEquals(4, result.winVsPeriod)
    }

    @Test
    fun periodFailureKeepsBaselineEvenWhenFlatPasses() {
        val result = MatchedCalendarControlGate.evaluateMatchedCalendarGate(
            folds(
                listOf(8.0, 8.0, 8.0, 8.0, 8.0),
                listOf(6.0, 6.0, 6.0, 6.0, 6.0),
                listOf(7.0, 7.0, 9.0, 9.0, 9.0)
            )
        )
        assertEquals(MatchedControlStatus.KEEP_BASELINE, result.status)
        assertEquals(5, result.winVsFlat)
        assertEquals(2, result.winVsPeriod)
    }

    @Test
    fun tiesAreNotWins() {
        val result = MatchedCalendarControlGate.evaluateMatchedCalendarGate(
            folds(
                listOf(6.0, 6.0, 6.0, 6.0, 6.0),
                listOf(6.0, 6.0, 6.0, 6.0, 6.0),
                listOf(5.0, 5.0, 5.0, 5.0, 5.0)
            )
        )
        assertFalse(result.passed)
        assertEquals(0, result.winVsFlat)
        assertEquals(5, result.winVsPeriod)
    }

    @Test
    fun configurableMinimumWinsIsHonored() {
        val result = MatchedCalendarControlGate.evaluateMatchedCalendarGate(
            folds(
                listOf(8.0, 8.0, 8.0, 5.0, 5.0),
                listOf(6.0, 6.0, 6.0, 6.0, 6.0),
                listOf(6.0, 6.0, 6.0, 6.0, 6.0)
            ),
            minWinsRequired = 3
        )
        assertTrue(result.passed)
    }
}
