package com.bingoq.analyzer.model

data class MatchedControlFold(
    val foldIndex: Int,
    val sampleCount: Int,
    val modelScore: Double,
    val flatBaselineScore: Double,
    val periodBaselineScore: Double
) {
    val modelMinusPeriodDelta: Double
        get() = modelScore - periodBaselineScore
}

enum class MatchedControlStatus {
    PASS_MATCHED_CONTROL,
    KEEP_BASELINE,
    MANUAL_OVERRIDE
}

data class MatchedCalendarGateResult(
    val status: MatchedControlStatus,
    val winVsFlat: Int,
    val winVsPeriod: Int,
    val totalFolds: Int,
    val minWinsRequired: Int,
    val folds: List<MatchedControlFold>
) {
    val passed: Boolean
        get() = status == MatchedControlStatus.PASS_MATCHED_CONTROL
}

object MatchedCalendarControlGate {
    fun evaluateMatchedCalendarGate(
        folds: List<MatchedControlFold>,
        minWinsRequired: Int = 4
    ): MatchedCalendarGateResult {
        require(folds.isNotEmpty()) { "Fold 不可為空" }
        require(minWinsRequired in 1..folds.size) { "最低勝場門檻不合法" }
        require(folds.map { it.foldIndex }.distinct().size == folds.size) {
            "Fold 編號不可重複"
        }
        require(folds.all {
            it.sampleCount > 0 &&
                it.modelScore.isFinite() &&
                it.flatBaselineScore.isFinite() &&
                it.periodBaselineScore.isFinite()
        }) { "Fold 樣本數或分數不合法" }

        val winsFlat = folds.count { it.modelScore > it.flatBaselineScore }
        val winsPeriod = folds.count { it.modelScore > it.periodBaselineScore }
        val passed = winsFlat >= minWinsRequired && winsPeriod >= minWinsRequired

        return MatchedCalendarGateResult(
            status = if (passed) MatchedControlStatus.PASS_MATCHED_CONTROL
                else MatchedControlStatus.KEEP_BASELINE,
            winVsFlat = winsFlat,
            winVsPeriod = winsPeriod,
            totalFolds = folds.size,
            minWinsRequired = minWinsRequired,
            folds = folds.sortedBy { it.foldIndex }
        )
    }
}
