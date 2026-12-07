package com.bingoq.analyzer.algorithm

import com.bingoq.analyzer.model.BingoDraw
import com.bingoq.analyzer.model.WeightConfig
import java.util.Locale
import kotlin.math.sqrt

/**
 * Compares weight sets on the same newest-first settled draws.
 * Every target is scored from strictly older rows only.
 */
object WeightComparisonEngine {
    data class Candidate(
        val name: String,
        val weights: WeightConfig
    )

    data class Metrics(
        val name: String,
        val totalTop3: Int,
        val totalTop10: Int,
        val totalTop20: Int,
        val averageTop3: Double,
        val averageTop10: Double,
        val averageTop20: Double,
        val weights: WeightConfig,
        val top3WinsVsDefault: Int,
        val top3TiesVsDefault: Int,
        val top3LossesVsDefault: Int,
        val pairedTop3DiffCiLow: Double,
        val pairedTop3DiffCiHigh: Double
    )

    data class Report(
        val newestTargetPeriod: String,
        val newestTargetReferenceCutoffPeriod: String,
        val oldestTargetPeriod: String,
        val oldestTargetReferenceCutoffPeriod: String,
        val periods: Int,
        val results: List<Metrics>
    ) {
        fun toDisplayText(): String = buildString {
            appendLine("【權重組共同盲時序回測】")
            appendLine("測試期數：最近 ${periods} 期已結算資料")
            appendLine("測試目標範圍：最新 ${newestTargetPeriod} 期 至 最舊 ${oldestTargetPeriod} 期")
            appendLine("最新目標期 ${newestTargetPeriod} 的參考截止期：${newestTargetReferenceCutoffPeriod}")
            appendLine("最舊目標期 ${oldestTargetPeriod} 的參考截止期：${oldestTargetReferenceCutoffPeriod}")
            appendLine("每個目標期只使用該期之前已開出的資料；各權重組使用完全相同的期數。")
            appendLine()
            appendLine("組別｜Top3 總命中/平均｜Top10 總命中/平均｜Top20 總命中/平均")
            val baseline = results.firstOrNull()
            results.forEachIndexed { index, m ->
                appendLine("${m.name}｜${m.totalTop3}/${fmt(m.averageTop3)}｜${m.totalTop10}/${fmt(m.averageTop10)}｜${m.totalTop20}/${fmt(m.averageTop20)}")
                appendLine("權重 A-I：${listOf(m.weights.wA,m.weights.wB,m.weights.wC,m.weights.wD,m.weights.wE,m.weights.wF,m.weights.wG,m.weights.wH,m.weights.wI).joinToString("/")}")
                appendLine("相對隨機期望差：Top3 ${signed(m.averageTop3 - 0.75)}｜Top10 ${signed(m.averageTop10 - 2.50)}｜Top20 ${signed(m.averageTop20 - 5.00)} 顆/期")
                if (index > 0 && baseline != null) {
                    appendLine("相對第一組（${baseline.name}）差：Top3 ${signed(m.averageTop3 - baseline.averageTop3)}｜Top10 ${signed(m.averageTop10 - baseline.averageTop10)}｜Top20 ${signed(m.averageTop20 - baseline.averageTop20)} 顆/期")
                    appendLine("Top3 逐期勝/平/負：${m.top3WinsVsDefault}/${m.top3TiesVsDefault}/${m.top3LossesVsDefault}；配對移動區塊 Bootstrap 95% CI：[${fmt(m.pairedTop3DiffCiLow)}, ${fmt(m.pairedTop3DiffCiHigh)}] 顆/期")
                }
            }
            appendLine()
            appendLine("隨機期望：Top3 0.75 顆/期｜Top10 2.50 顆/期｜Top20 5.00 顆/期")
            appendLine("注意：50 期比較屬探索性結果；CI 下界大於 0 仍不等於已證實未來優勢。本比較不會自動更改正式權重。")
        }

        private fun fmt(value: Double): String = String.format(Locale.TAIWAN, "%.3f", value)
        private fun signed(value: Double): String =
            (if (value > 0.0) "+" else "") + fmt(value)
    }

    fun compare(
        historyNewestFirst: List<BingoDraw>,
        candidates: List<Candidate>,
        requestedPeriods: Int = 50
    ): Report {
        require(requestedPeriods > 0) { "測試期數必須大於 0" }
        require(candidates.size >= 2) { "至少需要兩組權重才能比較" }
        require(candidates.all { it.name.isNotBlank() && it.weights.isValid() }) { "權重組名稱或數值無效" }
        StatisticalAuditEngine.validateHistory(historyNewestFirst)
        require(historyNewestFirst.size > requestedPeriods) {
            "資料不足：需要至少 ${requestedPeriods + 1} 期已結算資料，目前只有 ${historyNewestFirst.size} 期"
        }

        val periods = requestedPeriods
        val totals = candidates.map { IntArray(3) }
        val perTargetHits = candidates.map { mutableListOf<IntArray>() }
        for (t in 0 until periods) {
            val pastOnly = historyNewestFirst.subList(t + 1, historyNewestFirst.size)
            val factorMatrix = BingoAnalyzerEngine.computeNormalizedFactorMatrix(pastOnly)
            val actual = historyNewestFirst[t].numbers.toHashSet()
            candidates.forEachIndexed { index, candidate ->
                val ranked = BingoAnalyzerEngine.scoreFromFactorMatrix(factorMatrix, candidate.weights)
                    .entries.sortedWith(
                        compareByDescending<Map.Entry<Int, Double>> { it.value }
                            .thenBy { BingoAnalyzerEngine.tieBreakKey(historyNewestFirst[t + 1].drawNo, it.key) }
                    ).map { it.key }
                val hits = intArrayOf(
                    ranked.take(3).count { it in actual },
                    ranked.take(10).count { it in actual },
                    ranked.take(20).count { it in actual }
                )
                perTargetHits[index].add(hits)
                for (k in 0..2) totals[index][k] += hits[k]
            }
        }

        val baselineHits = perTargetHits.first()
        val results = candidates.mapIndexed { index, candidate ->
            val h = totals[index]
            val wins = if (index == 0) 0 else perTargetHits[index].indices.count { perTargetHits[index][it][0] > baselineHits[it][0] }
            val ties = if (index == 0) 0 else perTargetHits[index].indices.count { perTargetHits[index][it][0] == baselineHits[it][0] }
            val losses = if (index == 0) 0 else perTargetHits[index].indices.count { perTargetHits[index][it][0] < baselineHits[it][0] }
            val pairedDifferences = if (index == 0) emptyList() else perTargetHits[index].indices.map {
                perTargetHits[index][it][0] - baselineHits[it][0]
            }
            val ci = if (index == 0) 0.0 to 0.0 else movingBlockBootstrapCi(pairedDifferences)
            Metrics(
                name = candidate.name,
                totalTop3 = h[0],
                totalTop10 = h[1],
                totalTop20 = h[2],
                averageTop3 = h[0].toDouble() / periods,
                averageTop10 = h[1].toDouble() / periods,
                averageTop20 = h[2].toDouble() / periods,
                weights = candidate.weights,
                top3WinsVsDefault = wins,
                top3TiesVsDefault = ties,
                top3LossesVsDefault = losses,
                pairedTop3DiffCiLow = ci.first,
                pairedTop3DiffCiHigh = ci.second
            )
        }
        return Report(
            newestTargetPeriod = historyNewestFirst.first().drawNo,
            newestTargetReferenceCutoffPeriod = historyNewestFirst[1].drawNo,
            oldestTargetPeriod = historyNewestFirst[periods - 1].drawNo,
            oldestTargetReferenceCutoffPeriod = historyNewestFirst[periods].drawNo,
            periods = periods,
            results = results
        )
    }

    private fun movingBlockBootstrapCi(values: List<Int>, replicates: Int = 2000): Pair<Double, Double> {
        if (values.isEmpty()) return 0.0 to 0.0
        if (values.size == 1) return values.single().toDouble() to values.single().toDouble()
        val n = values.size
        val blockLength = sqrt(n.toDouble()).toInt().coerceIn(1, n)
        val rng = kotlin.random.Random(20261207L + n * 31L + values.sum())
        val means = DoubleArray(replicates)
        repeat(replicates) { r ->
            var total = 0.0
            var sampled = 0
            while (sampled < n) {
                val start = rng.nextInt(0, n - blockLength + 1)
                val take = minOf(blockLength, n - sampled)
                for (j in 0 until take) total += values[start + j]
                sampled += take
            }
            means[r] = total / n
        }
        means.sort()
        return means[((replicates - 1) * 0.025).toInt()] to means[((replicates - 1) * 0.975).toInt()]
    }
}
