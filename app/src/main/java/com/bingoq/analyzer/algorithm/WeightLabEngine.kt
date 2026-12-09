package com.bingoq.analyzer.algorithm

import com.bingoq.analyzer.model.BingoDraw
import com.bingoq.analyzer.model.WeightConfig

/**
 * Shadow-mode weight research. Every historical target is scored only with
 * draws older than that target. This engine never writes to WeightManager.
 */
object WeightLabEngine {
    data class ModelResult(
        val name: String,
        val top3: StatisticalAuditEngine.Metric,
        val top10: StatisticalAuditEngine.Metric,
        val top20: StatisticalAuditEngine.Metric
    )

    data class Report(
        val historyCount: Int,
        val evaluatedPeriods: Int,
        val oldestCutoff: String,
        val newestTarget: String,
        val alpha: Double,
        val ridgeLambda: Double,
        val baseWeightsPct: List<Double>,
        val ewmaWeightsPct: List<Double>,
        val ridgeWeightsPct: List<Double>,
        val results: List<ModelResult>,
        val baseTop3: List<Int>,
        val baseTop10: List<Int>,
        val baseTop20: List<Int>,
        val ewmaTop3: List<Int>,
        val ewmaTop10: List<Int>,
        val ewmaTop20: List<Int>,
        val ridgeTop3: List<Int>,
        val ridgeTop10: List<Int>,
        val ridgeTop20: List<Int>,
        val nextCutoff: String,
        val nextTarget: String
    )

    private data class HitRow(val h3: Int, val h10: Int, val h20: Int)

    fun run(
        historyNewestFirst: List<BingoDraw>,
        requestedPeriods: Int,
        alpha: Double,
        ridgeLambda: Double,
        base: WeightConfig
    ): Report {
        StatisticalAuditEngine.validateHistory(historyNewestFirst)
        require(requestedPeriods in 1..500) { "回測窗口必須介於 1～500 期" }
        require(historyNewestFirst.size > requestedPeriods) {
            "至少需要回測期數 + 1 期資料，才能確保每期都有開獎前歷史資料"
        }
        require(alpha in 0.50..0.99) { "EWMA 混合係數必須介於 0.50～0.99" }
        require(ridgeLambda in 0.0..10.0) { "Ridge 收縮參數必須介於 0～10" }
        require(base.isValid()) { "基準權重無效" }

        val periods = requestedPeriods
        val matrices = Array(periods) { t ->
            // historyNewestFirst[t] is the target; it is deliberately excluded.
            BingoAnalyzerEngine.computeNormalizedFactorMatrix(
                historyNewestFirst.subList(t + 1, historyNewestFirst.size)
            )
        }
        val actuals = Array(periods) { t -> historyNewestFirst[t].numbers.toHashSet() }

        val baseW = base.normalizedWeights()
        val ewmaW = baseW.copyOf().also {
            // Factor B is multi-window frequency; factor C is the engine's
            // existing exponential-decay feature. Alpha controls their mix.
            val combined = it[1] + it[2]
            it[1] = combined * alpha
            it[2] = combined * (1.0 - alpha)
        }
        val ridgeW = DoubleArray(9) { i ->
            (baseW[i] + ridgeLambda / 9.0) / (1.0 + ridgeLambda)
        }
        val modelWeights = LinkedHashMap<String, DoubleArray>()
        modelWeights["BASE 原始權重"] = baseW
        modelWeights["EWMA 近期混合"] = ewmaW
        modelWeights["RIDGE 均勻收縮"] = ridgeW
        for (i in 0 until 9) {
            val ablated = baseW.copyOf()
            ablated[i] = 0.0
            val sum = ablated.sum()
            if (sum > 0.0) for (j in ablated.indices) ablated[j] /= sum
            modelWeights["消融因子 ${'A' + i}"] = ablated
        }

        val hitRows = modelWeights.mapValues { (_, weights) ->
            (0 until periods).map { t ->
                val scores = score(matrices[t], weights)
                val cutoff = historyNewestFirst[t + 1].drawNo
                val ranked = rank(scores, cutoff)
                val actual = actuals[t]
                HitRow(
                    ranked.take(3).count { it in actual },
                    ranked.take(10).count { it in actual },
                    ranked.take(20).count { it in actual }
                )
            }
        }

        val results = hitRows.map { (name, rows) ->
            ModelResult(
                name = name,
                top3 = StatisticalAuditEngine.summarize(3, rows.map { it.h3 }),
                top10 = StatisticalAuditEngine.summarize(10, rows.map { it.h10 }),
                top20 = StatisticalAuditEngine.summarize(20, rows.map { it.h20 })
            )
        }

        val latest = historyNewestFirst
        val liveMatrix = BingoAnalyzerEngine.computeNormalizedFactorMatrix(latest)
        val baseLive = rank(score(liveMatrix, baseW), latest.first().drawNo)
        val ewmaLive = rank(score(liveMatrix, ewmaW), latest.first().drawNo)
        val ridgeLive = rank(score(liveMatrix, ridgeW), latest.first().drawNo)
        val cutoff = latest.first().drawNo
        val target = cutoff.toLongOrNull()?.plus(1L)?.toString() ?: "未知"

        return Report(
            historyCount = historyNewestFirst.size,
            evaluatedPeriods = periods,
            oldestCutoff = historyNewestFirst[periods].drawNo,
            newestTarget = historyNewestFirst.first().drawNo,
            alpha = alpha,
            ridgeLambda = ridgeLambda,
            baseWeightsPct = baseW.map { it * 100.0 },
            ewmaWeightsPct = ewmaW.map { it * 100.0 },
            ridgeWeightsPct = ridgeW.map { it * 100.0 },
            results = results,
            baseTop3 = baseLive.take(3),
            baseTop10 = baseLive.take(10),
            baseTop20 = baseLive.take(20),
            ewmaTop3 = ewmaLive.take(3),
            ewmaTop10 = ewmaLive.take(10),
            ewmaTop20 = ewmaLive.take(20),
            ridgeTop3 = ridgeLive.take(3),
            ridgeTop10 = ridgeLive.take(10),
            ridgeTop20 = ridgeLive.take(20),
            nextCutoff = cutoff,
            nextTarget = target
        )
    }

    private fun score(matrix: Array<DoubleArray>, weights: DoubleArray): Map<Int, Double> =
        (1..80).associateWith { n ->
            (0 until 9).sumOf { f -> matrix[n][f] * weights[f] }
        }

    private fun rank(scores: Map<Int, Double>, cutoff: String): List<Int> =
        scores.entries.sortedWith(
            compareByDescending<Map.Entry<Int, Double>> { it.value }
                .thenBy { BingoAnalyzerEngine.tieBreakKey(cutoff, it.key) }
        ).map { it.key }
}
