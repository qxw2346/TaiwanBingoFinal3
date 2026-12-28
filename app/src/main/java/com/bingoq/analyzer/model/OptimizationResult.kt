package com.bingoq.analyzer.model

import org.json.JSONArray
import org.json.JSONObject

data class OptimizationResult(
    val originalWeights: WeightConfig,
    val bestWeights: WeightConfig,
    val baseConfigVersion: Int,
    val baseConfigUpdatedAt: Long,
    val totalTestPeriods: Int,
    val trainPeriods: Int,
    val valPeriods: Int,
    val oosPeriods: Int,
    val originalTop3Hit: Double,
    val originalTop10Hit: Double,
    val originalTop20Hit: Double,
    val bestTop3Hit: Double,
    val bestTop10Hit: Double,
    val bestTop20Hit: Double,
    val oosHitRate: Double,
    val originalOosTop3Hit: Double = 0.0,
    val originalOosTop10Hit: Double = 0.0,
    val originalOosTop20Hit: Double = 0.0,
    val bestOosTop3Hit: Double = 0.0,
    val bestOosTop10Hit: Double = 0.0,
    val bestOosTop20Hit: Double = 0.0,
    val randomBaselineTop3: Double = 0.75,
    val randomBaselineTop10: Double = 2.50,
    val randomBaselineTop20: Double = 5.00,
    val candidateWeights: WeightConfig = bestWeights,
    val matchedControlStatus: String = "KEEP_BASELINE",
    val winVsFlat: Int = 0,
    val winVsPeriod: Int = 0,
    val matchedControlFoldCount: Int = 0,
    val matchedControlFolds: List<MatchedControlFold> = emptyList(),
    val modelScore: Double = 0.0,
    val flatBaselineScore: Double = 0.0,
    val periodBaselineScore: Double = 0.0,
    val modelMinusPeriodDelta: Double = 0.0
) {
    fun toMatchedControlJson(): String {
        val folds = JSONArray()
        matchedControlFolds.forEach { fold ->
            folds.put(JSONObject().apply {
                put("foldIndex", fold.foldIndex)
                put("sampleCount", fold.sampleCount)
                put("modelScore", fold.modelScore)
                put("flatBaselineScore", fold.flatBaselineScore)
                put("periodBaselineScore", fold.periodBaselineScore)
                put("modelMinusPeriodDelta", fold.modelMinusPeriodDelta)
            })
        }
        return JSONObject().apply {
            put("schemaVersion", 1)
            put("matchedControlStatus", matchedControlStatus)
            put("winVsFlat", winVsFlat)
            put("winVsPeriod", winVsPeriod)
            put("matchedControlFoldCount", matchedControlFoldCount)
            put("modelScore", modelScore)
            put("flatBaselineScore", flatBaselineScore)
            put("periodBaselineScore", periodBaselineScore)
            put("modelMinusPeriodDelta", modelMinusPeriodDelta)
            put("candidateWeights", JSONObject(candidateWeights.toJson()))
            put("effectiveWeights", JSONObject(bestWeights.toJson()))
            put("folds", folds)
        }.toString(2)
    }
}
