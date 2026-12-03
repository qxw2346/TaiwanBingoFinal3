package com.bingoq.analyzer.data
import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.bingoq.analyzer.algorithm.BingoAnalyzerEngine
import com.bingoq.analyzer.algorithm.NestedWalkForwardPolicy
import com.bingoq.analyzer.model.BingoDraw
import com.bingoq.analyzer.model.OptimizationResult
import com.bingoq.analyzer.model.WeightConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
class WeightManager(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("bingo_weights_pref_v333", Context.MODE_PRIVATE)
    companion object {
        private const val MAX_HISTORY_SNAPSHOTS = 5
        const val MIN_DRAWS_FOR_OPTIMIZATION = NestedWalkForwardPolicy.MIN_HISTORY_DRAWS
    }
    fun getSavedWeights(): WeightConfig {
        val json = prefs.getString("saved_config_json", null)
        if (json != null) {
            val parsed = WeightConfig.fromJson(json)
            if (parsed != null && parsed.isValid()) return parsed
        }
        return WeightConfig.default()
    }
    fun saveWeights(config: WeightConfig): Boolean {
        if (!config.isValid()) return false
        val success = prefs.edit().apply {
            putString("saved_config_json", config.toJson())
            putLong("last_save_time", config.updatedAt)
        }.commit()
        if (success) {
            pushHistorySnapshot(config)
        }
        return success
    }
    private fun pushHistorySnapshot(config: WeightConfig) {
        try {
            val historyRaw = prefs.getString("weight_history_list", "[]") ?: "[]"
            val arr = JSONArray(historyRaw)
            arr.put(config.toJson())
            while (arr.length() > MAX_HISTORY_SNAPSHOTS) {
                arr.remove(0)
            }
            prefs.edit().putString("weight_history_list", arr.toString()).apply()
        } catch (_: Exception) {
        }
    }
    fun resetWeights(): WeightConfig {
        val def = WeightConfig.default()
        saveWeights(def)
        return def
    }
    fun exportWeights(): String {
        val json = getSavedWeights().toJson()
        return Base64.encodeToString(json.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }
    fun importWeights(encoded: String): Result<WeightConfig> {
        return try {
            val json = String(Base64.decode(encoded.trim(), Base64.NO_WRAP), Charsets.UTF_8)
            val config = WeightConfig.fromJson(json) ?: return Result.failure(IllegalArgumentException("JSON 解析失敗"))
            if (!config.isValid()) return Result.failure(IllegalArgumentException("權重數值非法"))
            Result.success(config)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    suspend fun optimizeFromHistory(
        history: List<BingoDraw>,
        baseConfig: WeightConfig
    ): OptimizationResult = withContext(Dispatchers.Default) {
        // Newest-first indexing: each target t is scored only from rows t+1..end.
        // Five disjoint 40-period outer test blocks; each outer fold selects weights
        // using three older, non-overlapping 20-period inner validation blocks.
        val outerFolds = 5
        val outerBlock = 40
        val innerFolds = 3
        val innerBlock = 20
        val minimumOlderTraining = 100
        val requiredPeriods = outerFolds * outerBlock + innerFolds * innerBlock + minimumOlderTraining
        if (history.size < requiredPeriods || !baseConfig.isValid()) {
            return@withContext OptimizationResult(
                originalWeights = baseConfig,
                bestWeights = baseConfig,
                baseConfigVersion = baseConfig.version,
                baseConfigUpdatedAt = baseConfig.updatedAt,
                totalTestPeriods = 0,
                trainPeriods = 0,
                valPeriods = 0,
                oosPeriods = 0,
                originalTop3Hit = 0.0,
                originalTop10Hit = 0.0,
                originalTop20Hit = 0.0,
                bestTop3Hit = 0.0,
                bestTop10Hit = 0.0,
                bestTop20Hit = 0.0,
                oosHitRate = 0.0,
                promotionApproved = false,
                promotionReason = "資料不足：Nested Walk-forward 至少需要 ${requiredPeriods} 期（含每個內層驗證區段至少 ${minimumOlderTraining} 期更舊訓練資料）"
            )
        }

        val evaluatedPeriods = outerFolds * outerBlock
        val lastInnerEnd = evaluatedPeriods + innerFolds * innerBlock
        // Cache every target's factor matrix once. For each t, only older draws
        // are passed to the factor engine; the target draw itself is never included.
        val periodMatrices = Array(lastInnerEnd) { t ->
            BingoAnalyzerEngine.computeNormalizedFactorMatrix(history.subList(t + 1, history.size))
        }
        val actuals = Array(lastInnerEnd) { t -> history[t].numbers.toHashSet() }
        val baseNorm = baseConfig.normalizedWeights()

        data class Perf(
            val top3: Double,
            val top5: Double,
            val top10: Double,
            val top20: Double
        )

        fun evaluateRange(weights: WeightConfig, startT: Int, endT: Int): Perf {
            var h3 = 0
            var h5 = 0
            var h10 = 0
            var h20 = 0
            val count = endT - startT
            require(count > 0)
            for (t in startT until endT) {
                val scores = BingoAnalyzerEngine.scoreFromFactorMatrix(periodMatrices[t], weights)
                val cutoff = history[t + 1].drawNo
                val ranked = scores.entries.sortedWith(
                    compareByDescending<Map.Entry<Int, Double>> { it.value }
                        .thenBy { BingoAnalyzerEngine.tieBreakKey(cutoff, it.key) }
                ).map { it.key }
                val actual = actuals[t]
                h3 += ranked.take(3).count { it in actual }
                h5 += ranked.take(5).count { it in actual }
                h10 += ranked.take(10).count { it in actual }
                h20 += ranked.take(20).count { it in actual }
            }
            return Perf(h3.toDouble() / count, h5.toDouble() / count,
                h10.toDouble() / count, h20.toDouble() / count)
        }

        fun fromRaw(values: DoubleArray): WeightConfig {
            val sum = values.sum().coerceAtLeast(1e-12)
            val exact = DoubleArray(9) { values[it] / sum * 100.0 }
            val ints = IntArray(9) { exact[it].toInt() }
            var remainder = 100 - ints.sum()
            val order = (0 until 9).sortedByDescending { exact[it] - ints[it] }
            var cursor = 0
            while (remainder > 0) {
                ints[order[cursor % 9]]++
                remainder--
                cursor++
            }
            return WeightConfig(
                wA = ints[0], wB = ints[1], wC = ints[2], wD = ints[3],
                wE = ints[4], wF = ints[5], wG = ints[6], wH = ints[7], wI = ints[8],
                mode = "NESTED_CANDIDATE"
            )
        }

        // Candidate search happens only inside inner validation. The outer test
        // blocks are not consulted until a fold's candidate has been frozen.
        val candidates = LinkedHashMap<String, WeightConfig>()
        fun addCandidate(candidate: WeightConfig) {
            if (!candidate.isValid()) return
            val key = listOf(candidate.wA, candidate.wB, candidate.wC, candidate.wD,
                candidate.wE, candidate.wF, candidate.wG, candidate.wH, candidate.wI).joinToString(":")
            candidates[key] = candidate
        }
        addCandidate(baseConfig)
        addCandidate(WeightConfig(11, 11, 11, 11, 11, 11, 11, 11, 12, mode = "NESTED_CANDIDATE"))
        addCandidate(WeightConfig(10, 22, 14, 6, 10, 8, 12, 10, 8, mode = "NESTED_CANDIDATE"))
        addCandidate(WeightConfig(18, 10, 8, 15, 8, 12, 10, 9, 10, mode = "NESTED_CANDIDATE"))
        addCandidate(WeightConfig(8, 12, 8, 6, 12, 8, 20, 18, 8, mode = "NESTED_CANDIDATE"))
        for (factor in 0 until 9) {
            val values = DoubleArray(9) { if (it == factor) 0.0 else baseNorm[it] }
            addCandidate(fromRaw(values))
        }
        val seed = history.first().drawNo.hashCode().toLong() xor 0x6A09E667F3BCC909L
        val rng = kotlin.random.Random(seed.toInt())
        repeat(512) {
            val raw = DoubleArray(9) { -kotlin.math.ln(rng.nextDouble().coerceAtLeast(1e-12)) }
            addCandidate(fromRaw(raw))
        }

        fun regularization(weights: WeightConfig): Double {
            val candidate = weights.normalizedWeights()
            var l1 = 0.0
            for (i in 0 until 9) l1 += kotlin.math.abs(candidate[i] - baseNorm[i])
            return 0.02 * l1
        }
        val outerTop3Gains = mutableListOf<Double>()
        val outerTop5Gains = mutableListOf<Double>()
        val outerTop10Gains = mutableListOf<Double>()
        val outerTop20Gains = mutableListOf<Double>()
        val pairedTop3 = mutableListOf<Double>()
        var baseline3Sum = 0.0
        var baseline5Sum = 0.0
        var baseline10Sum = 0.0
        var baseline20Sum = 0.0
        var candidate3Sum = 0.0
        var candidate5Sum = 0.0
        var candidate10Sum = 0.0
        var candidate20Sum = 0.0
        var newestFoldCandidate = baseConfig

        for (fold in 0 until outerFolds) {
            val outerStart = fold * outerBlock
            val outerEnd = outerStart + outerBlock
            var selected = baseConfig
            var selectedObjective = Double.NEGATIVE_INFINITY

            for (candidate in candidates.values) {
                var top3Total = 0.0
                for (inner in 0 until innerFolds) {
                    val validationStart = outerEnd + inner * innerBlock
                    val validationEnd = validationStart + innerBlock
                    // At least 100 rows older than this validation block are required.
                    check(history.size - validationEnd >= minimumOlderTraining)
                    top3Total += evaluateRange(candidate, validationStart, validationEnd).top3
                }
                val objective = top3Total / innerFolds - regularization(candidate)
                if (objective > selectedObjective + 1e-12) {
                    selectedObjective = objective
                    selected = candidate
                }
            }
            if (fold == 0) newestFoldCandidate = selected

            val baseline = evaluateRange(baseConfig, outerStart, outerEnd)
            val candidatePerf = evaluateRange(selected, outerStart, outerEnd)
            outerTop3Gains += candidatePerf.top3 - baseline.top3
            outerTop5Gains += candidatePerf.top5 - baseline.top5
            outerTop10Gains += candidatePerf.top10 - baseline.top10
            outerTop20Gains += candidatePerf.top20 - baseline.top20
            baseline3Sum += baseline.top3 * outerBlock
            baseline5Sum += baseline.top5 * outerBlock
            baseline10Sum += baseline.top10 * outerBlock
            baseline20Sum += baseline.top20 * outerBlock
            candidate3Sum += candidatePerf.top3 * outerBlock
            candidate5Sum += candidatePerf.top5 * outerBlock
            candidate10Sum += candidatePerf.top10 * outerBlock
            candidate20Sum += candidatePerf.top20 * outerBlock

            // Paired per-period Top3 differences preserve the same target and cutoff.
            for (t in outerStart until outerEnd) {
                val baselineRanked = BingoAnalyzerEngine.scoreFromFactorMatrix(periodMatrices[t], baseConfig)
                    .entries.sortedWith(
                        compareByDescending<Map.Entry<Int, Double>> { it.value }
                            .thenBy { BingoAnalyzerEngine.tieBreakKey(history[t + 1].drawNo, it.key) }
                    ).take(3).map { it.key }
                val candidateRanked = BingoAnalyzerEngine.scoreFromFactorMatrix(periodMatrices[t], selected)
                    .entries.sortedWith(
                        compareByDescending<Map.Entry<Int, Double>> { it.value }
                            .thenBy { BingoAnalyzerEngine.tieBreakKey(history[t + 1].drawNo, it.key) }
                    ).take(3).map { it.key }
                val actual = actuals[t]
                pairedTop3 += candidateRanked.count { it in actual } - baselineRanked.count { it in actual }
            }
        }

        val meanGain3 = outerTop3Gains.average()
        val meanGain5 = outerTop5Gains.average()
        val meanGain10 = outerTop10Gains.average()
        val meanGain20 = outerTop20Gains.average()
        val ciLow = movingBlockBootstrapLowerBound(pairedTop3, 2000)
        val winningFolds = outerTop3Gains.count { it > 0.0 }
        val approved = NestedWalkForwardPolicy.promotionApproved(
            outerFoldTop3Gains = outerTop3Gains,
            pooledTop3Gain = meanGain3,
            pairedTop3CiLow = ciLow,
            pooledTop5Gain = meanGain5,
            pooledTop10Gain = meanGain10,
            pooledTop20Gain = meanGain20
        )
        val reason = when {
            winningFolds < 4 -> "未通過：Top3 僅在 ${winningFolds}/5 個外層區段勝出（至少 4/5）"
            meanGain3 <= 0.0 -> "未通過：外層配對 Top3 平均增益未大於 0"
            ciLow <= 0.0 -> "未通過：Top3 配對區塊 Bootstrap 95% 信賴區間下界未大於 0"
            meanGain5 < -0.08 || meanGain10 < -0.10 || meanGain20 < -0.15 -> "未通過：Top10/Top20 退化超過保護門檻"
            else -> "通過 Nested Walk-forward 升級門檻；Top3 外層區段 ${winningFolds}/5 勝出，配對區塊 Bootstrap 下界大於 0"
        }
        val promotedWeights = if (approved) newestFoldCandidate.copy(mode = "NESTED_VALIDATED") else baseConfig
        OptimizationResult(
            originalWeights = baseConfig,
            bestWeights = promotedWeights,
            baseConfigVersion = baseConfig.version,
            baseConfigUpdatedAt = baseConfig.updatedAt,
            totalTestPeriods = evaluatedPeriods,
            trainPeriods = minimumOlderTraining,
            valPeriods = innerFolds * innerBlock,
            oosPeriods = evaluatedPeriods,
            originalTop3Hit = baseline3Sum / evaluatedPeriods,
            originalTop5Hit = baseline5Sum / evaluatedPeriods,
            originalTop10Hit = baseline10Sum / evaluatedPeriods,
            originalTop20Hit = baseline20Sum / evaluatedPeriods,
            bestTop3Hit = candidate3Sum / evaluatedPeriods,
            bestTop5Hit = candidate5Sum / evaluatedPeriods,
            bestTop10Hit = candidate10Sum / evaluatedPeriods,
            bestTop20Hit = candidate20Sum / evaluatedPeriods,
            oosHitRate = candidate20Sum / evaluatedPeriods,
            originalOosTop3Hit = baseline3Sum / evaluatedPeriods,
            originalOosTop5Hit = baseline5Sum / evaluatedPeriods,
            originalOosTop10Hit = baseline10Sum / evaluatedPeriods,
            originalOosTop20Hit = baseline20Sum / evaluatedPeriods,
            bestOosTop3Hit = candidate3Sum / evaluatedPeriods,
            bestOosTop5Hit = candidate5Sum / evaluatedPeriods,
            bestOosTop10Hit = candidate10Sum / evaluatedPeriods,
            bestOosTop20Hit = candidate20Sum / evaluatedPeriods,
            nestedFolds = outerFolds,
            winningFolds = winningFolds,
            pairedTop3Gain = meanGain3,
            pairedTop3CiLow = ciLow,
            pairedTop3CiHigh = movingBlockBootstrapUpperBound(pairedTop3, 2000),
            promotionApproved = approved,
            promotionReason = reason,
            outerFoldTop3Gains = outerTop3Gains
        )
    }

    private fun movingBlockBootstrapLowerBound(values: List<Int>, replicates: Int): Double {
        if (values.isEmpty()) return Double.NEGATIVE_INFINITY
        if (values.size == 1) return values.average()
        val n = values.size
        val blockLength = kotlin.math.sqrt(n.toDouble()).toInt().coerceIn(1, n)
        val rng = kotlin.random.Random(20261204L + n * 37L + values.sum())
        val means = DoubleArray(replicates)
        repeat(replicates) { r ->
            var total = 0.0
            var sampled = 0
            while (sampled < n) {
                val blockStart = rng.nextInt(0, n - blockLength + 1)
                val take = minOf(blockLength, n - sampled)
                for (j in 0 until take) total += values[blockStart + j]
                sampled += take
            }
            means[r] = total / n
        }
        means.sort()
        return means[((replicates - 1) * 0.025).toInt()]
    }

    private fun movingBlockBootstrapUpperBound(values: List<Int>, replicates: Int): Double {
        if (values.isEmpty()) return Double.POSITIVE_INFINITY
        if (values.size == 1) return values.average()
        val n = values.size
        val blockLength = kotlin.math.sqrt(n.toDouble()).toInt().coerceIn(1, n)
        val rng = kotlin.random.Random(20261205L + n * 37L + values.sum())
        val means = DoubleArray(replicates)
        repeat(replicates) { r ->
            var total = 0.0
            var sampled = 0
            while (sampled < n) {
                val blockStart = rng.nextInt(0, n - blockLength + 1)
                val take = minOf(blockLength, n - sampled)
                for (j in 0 until take) total += values[blockStart + j]
                sampled += take
            }
            means[r] = total / n
        }
        means.sort()
        return means[((replicates - 1) * 0.975).toInt()]
    }
}
