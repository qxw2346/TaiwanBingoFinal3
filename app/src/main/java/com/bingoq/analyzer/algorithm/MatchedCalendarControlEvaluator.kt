package com.bingoq.analyzer.algorithm

import com.bingoq.analyzer.model.BingoDraw
import com.bingoq.analyzer.model.MatchedControlFold
import com.bingoq.analyzer.model.WeightConfig
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Paired time-window evaluator. Input history is newest-first.
 * Each target's model and both controls use exactly the same target draw.
 */
object MatchedCalendarControlEvaluator {
    private const val BALL_COUNT = 80
    private const val MIN_BUCKET_DRAWS = 20
    private val taipei = TimeZone.getTimeZone("Asia/Taipei")
    private val patterns = listOf(
        "yyyy-MM-dd HH:mm:ss", "yyyy/MM/dd HH:mm:ss",
        "yyyy-MM-dd HH:mm", "yyyy/MM/dd HH:mm",
        "yyyy-MM-dd'T'HH:mm:ss", "yyyyMMddHHmmss",
        "yyyy-MM-dd", "yyyy/MM/dd", "yyyyMMdd"
    )

    private fun bucket(drawTime: String): Int? {
        for (pattern in patterns) {
            try {
                val parser = SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    timeZone = taipei
                }
                val date: Date = parser.parse(drawTime.trim()) ?: continue
                val calendar = Calendar.getInstance(taipei).apply { time = date }
                val hasTime = pattern.contains("HH") || pattern.contains("mm")
                return if (hasTime) {
                    calendar.get(Calendar.HOUR_OF_DAY) * 2 +
                        calendar.get(Calendar.MINUTE) / 30
                } else {
                    // Official draw records may contain only the calendar date.
                    // In that case match on weekday rather than silently making
                    // every period-control observation fall back to Flat.
                    100 + calendar.get(Calendar.DAY_OF_WEEK)
                }
            } catch (_: Exception) {
                // Try the next known timestamp representation.
            }
        }
        return null
    }

    private fun rank(scores: Map<Int, Double>, cutoff: String): List<Int> =
        scores.entries.sortedWith(
            compareByDescending<Map.Entry<Int, Double>> { it.value }
                .thenBy { BingoAnalyzerEngine.tieBreakKey(cutoff, it.key) }
        ).map { it.key }

    private fun flatScores(): Map<Int, Double> =
        (1..BALL_COUNT).associateWith { 0.0 }

    private fun periodScores(
        pastOnly: List<BingoDraw>,
        targetBucket: Int
    ): Map<Int, Double>? {
        val matched = pastOnly.filter { bucket(it.drawTime) == targetBucket }
        if (matched.size < MIN_BUCKET_DRAWS) return null
        val counts = IntArray(BALL_COUNT + 1)
        matched.forEach { draw ->
            draw.numbers.forEach { number ->
                if (number in 1..BALL_COUNT) counts[number]++
            }
        }
        val denominator = matched.size.toDouble() + 20.0
        return (1..BALL_COUNT).associateWith { number ->
            (counts[number] + 5.0) / denominator
        }
    }

    private fun score(ranked: List<Int>, actual: Set<Int>): Double {
        val h3 = ranked.take(3).count { it in actual }
        val h10 = ranked.take(10).count { it in actual }
        val h20 = ranked.take(20).count { it in actual }
        return h20 + 0.50 * h10 + 0.25 * h3
    }

    fun evaluate(
        historyNewestFirst: List<BingoDraw>,
        factorMatrices: Array<Array<DoubleArray>>,
        candidateWeights: WeightConfig,
        startIndex: Int,
        periods: Int,
        foldCount: Int = 5
    ): List<MatchedControlFold> {
        require(foldCount > 0 && periods >= foldCount)
        require(startIndex >= 0 && startIndex + periods <= factorMatrices.size)
        require(startIndex + periods < historyNewestFirst.size)

        val result = ArrayList<MatchedControlFold>(foldCount)
        for (fold in 0 until foldCount) {
            val from = startIndex + fold * periods / foldCount
            val until = startIndex + (fold + 1) * periods / foldCount
            require(until > from) { "Fold 不可為空" }
            var modelTotal = 0.0
            var flatTotal = 0.0
            var periodTotal = 0.0

            for (index in from until until) {
                val target = historyNewestFirst[index]
                val pastOnly = historyNewestFirst.subList(index + 1, historyNewestFirst.size)
                val cutoff = pastOnly.firstOrNull()?.drawNo ?: "--"
                val actual = target.numbers.toSet()

                val modelScores = BingoAnalyzerEngine.scoreFromFactorMatrix(
                    factorMatrices[index], candidateWeights
                )
                modelTotal += score(rank(modelScores, cutoff), actual)

                val flat = flatScores()
                flatTotal += score(rank(flat, cutoff), actual)

                val timeBucket = bucket(target.drawTime)
                val matched = if (timeBucket == null) null else periodScores(pastOnly, timeBucket)
                val period = matched ?: flat
                periodTotal += score(rank(period, cutoff), actual)
            }

            val count = until - from
            result += MatchedControlFold(
                foldIndex = fold + 1,
                sampleCount = count,
                modelScore = modelTotal / count,
                flatBaselineScore = flatTotal / count,
                periodBaselineScore = periodTotal / count
            )
        }
        return result
    }
}
