package com.bingoq.analyzer.algorithm

/**
 * Explicit index policy for newest-first nested walk-forward evaluation.
 * A larger index always means an older draw.
 */
object NestedWalkForwardPolicy {
    const val OUTER_FOLDS = 5
    const val OUTER_BLOCK = 40
    const val INNER_FOLDS = 3
    const val INNER_BLOCK = 20
    const val MIN_OLDER_TRAINING = 100
    const val MIN_HISTORY_DRAWS =
        OUTER_FOLDS * OUTER_BLOCK + INNER_FOLDS * INNER_BLOCK + MIN_OLDER_TRAINING

    fun outerRange(fold: Int): IntRangeBounds {
        require(fold in 0 until OUTER_FOLDS)
        val start = fold * OUTER_BLOCK
        return IntRangeBounds(start, start + OUTER_BLOCK)
    }

    fun innerValidationRange(fold: Int, inner: Int): IntRangeBounds {
        require(inner in 0 until INNER_FOLDS)
        val outerEnd = outerRange(fold).endExclusive
        val start = outerEnd + inner * INNER_BLOCK
        return IntRangeBounds(start, start + INNER_BLOCK)
    }

    fun hasMinimumOlderTraining(historySize: Int, range: IntRangeBounds): Boolean =
        historySize - range.endExclusive >= MIN_OLDER_TRAINING

    /**
     * Promotion gate: 4/5 outer blocks must win, pooled paired Top3 gain and
     * its moving-block-bootstrap lower confidence bound must be positive.
     * Top10/Top20 are guardrails against material regression.
     */
    fun promotionApproved(
        outerFoldTop3Gains: List<Double>,
        pooledTop3Gain: Double,
        pairedTop3CiLow: Double,
        pooledTop5Gain: Double,
        pooledTop10Gain: Double,
        pooledTop20Gain: Double
    ): Boolean {
        if (outerFoldTop3Gains.size != OUTER_FOLDS) return false
        if (outerFoldTop3Gains.any { !it.isFinite() }) return false
        if (!pooledTop3Gain.isFinite() || !pairedTop3CiLow.isFinite() ||
            !pooledTop5Gain.isFinite() || !pooledTop10Gain.isFinite() || !pooledTop20Gain.isFinite()) return false
        val wins = outerFoldTop3Gains.count { it > 0.0 }
        return wins >= 4 &&
            pooledTop3Gain > 0.0 &&
            pairedTop3CiLow > 0.0 &&
            pooledTop5Gain >= -0.08 &&
            pooledTop10Gain >= -0.10 &&
            pooledTop20Gain >= -0.15
    }

    data class IntRangeBounds(val start: Int, val endExclusive: Int) {
        init {
            require(start >= 0 && endExclusive > start)
        }
        val size: Int get() = endExclusive - start
    }
}
