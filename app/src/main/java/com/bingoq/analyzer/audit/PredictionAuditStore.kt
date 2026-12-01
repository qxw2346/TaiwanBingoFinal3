package com.bingoq.analyzer.audit

import android.content.Context
import com.bingoq.analyzer.algorithm.BingoAnalyzerEngine
import com.bingoq.analyzer.model.BingoDraw
import com.bingoq.analyzer.model.WeightConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale

/** Local append-only SHA-256 journal. Export it regularly to an external location. */
class PredictionAuditStore(context: Context) {
    data class Verification(
        val valid: Boolean,
        val eventCount: Int,
        val predictionCount: Int,
        val settlementCount: Int,
        val message: String
    )

    private val file = File(context.noBackupFilesDir, "prediction_audit.jsonl")
    private val zeroHash = "0".repeat(64)

    @Synchronized
    fun recordPrediction(
        targetPeriod: String,
        cutoffPeriod: String,
        scores: Map<Int, Double>,
        top5: List<Int>,
        top10: List<Int>,
        top20: List<Int>,
        weights: WeightConfig,
        historyCount: Int,
        sourceStatus: String
    ): Boolean {
        if (!isValidPrediction(
                targetPeriod, cutoffPeriod, scores, top5, top10, top20,
                weights, historyCount, sourceStatus
            )
        ) return false
        if (!verify().valid) return false
        if (readPayloads().any {
                it.optString("type") == "PREDICTION" &&
                    it.optString("targetPeriod") == targetPeriod
            }
        ) return false

        val scoreJson = JSONObject()
        scores.toSortedMap().forEach { (number, score) -> scoreJson.put(number.toString(), score) }
        val payload = JSONObject().apply {
            put("type", "PREDICTION")
            put("schemaVersion", 1)
            put("targetPeriod", targetPeriod)
            put("cutoffPeriod", cutoffPeriod)
            put("createdAtEpochMs", System.currentTimeMillis())
            put("timezone", "Asia/Taipei")
            put("top5", JSONArray(top5))
            put("top10", JSONArray(top10))
            put("top20", JSONArray(top20))
            put("scores", scoreJson)
            put("weights", JSONObject(weights.toJson()))
            put("historyCount", historyCount)
            put("sourceStatus", sourceStatus)
            put("algorithm", "BingoAnalyzerEngine/RecommendationEngine")
        }
        return appendPayload(payload)
    }

    /**
     * A settlement is accepted only for a structurally valid 20-of-80 draw.
     * The caller must supply draws already confirmed by the trusted-source layer.
     */
    @Synchronized
    fun settleAvailable(draws: List<BingoDraw>): Int {
        if (draws.isEmpty() || !verify().valid) return 0
        val validDraws = draws.filter { draw ->
            draw.drawNo.toLongOrNull() != null &&
                draw.numbers.size == 20 &&
                draw.numbers.all { it in 1..80 } &&
                draw.numbers.toSet().size == 20
        }
        if (validDraws.isEmpty()) return 0

        val payloads = readPayloads()
        val settled = payloads
            .filter { it.optString("type") == "SETTLEMENT" }
            .map { it.optString("targetPeriod") }
            .toMutableSet()
        val drawsByPeriod = validDraws.associateBy { it.drawNo }
        var added = 0

        for (prediction in payloads.filter { it.optString("type") == "PREDICTION" }) {
            val target = prediction.optString("targetPeriod")
            val cutoff = prediction.optString("cutoffPeriod")
            if (target.isBlank() || target in settled) continue
            if ((target.toLongOrNull() ?: 0L) <= (cutoff.toLongOrNull() ?: Long.MAX_VALUE)) continue
            val actual = drawsByPeriod[target] ?: continue
            val actualSet = actual.numbers.toSet()

            val top5 = prediction.optJSONArray("top5").toIntList()
            val top10 = prediction.optJSONArray("top10").toIntList()
            val top20 = prediction.optJSONArray("top20").toIntList()
            if (top5.size != 5 || top10.size != 10 || top20.size != 20) continue
            if (top5.toSet().size != 5 || top10.toSet().size != 10 || top20.toSet().size != 20) continue

            val event = JSONObject().apply {
                put("type", "SETTLEMENT")
                put("schemaVersion", 1)
                put("targetPeriod", target)
                put("cutoffPeriod", cutoff)
                put("settledAtEpochMs", System.currentTimeMillis())
                put("actualNumbers", JSONArray(actual.numbers.sorted()))
                // Never serialize an empty or year-one sentinel as a real draw timestamp.
                val actualTime = actual.drawTime.trim()
                put(
                    "actualDrawTime",
                    actualTime.takeUnless { it.isBlank() || it.startsWith("0001-01-01") } ?: ""
                )
                put("top5Hits", JSONArray(top5.filter { it in actualSet }))
                put("top10Hits", JSONArray(top10.filter { it in actualSet }))
                put("top20Hits", JSONArray(top20.filter { it in actualSet }))
                put("predictionCreatedAtEpochMs", prediction.optLong("createdAtEpochMs"))
            }
            if (appendPayload(event)) {
                settled.add(target)
                added++
            } else {
                break
            }
        }
        return added
    }

    @Synchronized
    fun verify(): Verification {
        if (!file.exists() || file.length() == 0L) {
            return Verification(true, 0, 0, 0, "尚無預測紀錄")
        }
        var previous = zeroHash
        var events = 0
        var predictions = 0
        var settlements = 0
        return try {
            for (line in file.readLines(Charsets.UTF_8)) {
                if (line.isBlank()) continue
                val envelope = JSONObject(line)
                val prev = envelope.getString("previousHash")
                val payloadText = envelope.getString("payload")
                val hash = envelope.getString("hash")
                if (prev != previous || sha256(previous + "\n" + payloadText) != hash) {
                    return Verification(
                        false, events, predictions, settlements,
                        "雜湊鏈驗證失敗：紀錄可能遭到修改或截斷"
                    )
                }
                when (JSONObject(payloadText).optString("type")) {
                    "PREDICTION" -> predictions++
                    "SETTLEMENT" -> settlements++
                    else -> return Verification(false, events, predictions, settlements, "發現未知紀錄類型")
                }
                previous = hash
                events++
            }
            Verification(true, events, predictions, settlements, "SHA-256 雜湊鏈完整")
        } catch (e: Exception) {
            Verification(false, events, predictions, settlements, "紀錄讀取失敗：" + (e.message ?: "格式錯誤"))
        }
    }

    @Synchronized
    fun exportJsonLines(): String =
        if (file.exists()) file.readText(Charsets.UTF_8) else ""

    private fun isValidPrediction(
        targetPeriod: String,
        cutoffPeriod: String,
        scores: Map<Int, Double>,
        top5: List<Int>,
        top10: List<Int>,
        top20: List<Int>,
        weights: WeightConfig,
        historyCount: Int,
        sourceStatus: String
    ): Boolean {
        val target = targetPeriod.toLongOrNull() ?: return false
        val cutoff = cutoffPeriod.toLongOrNull() ?: return false
        if (target <= cutoff || historyCount < 1 || !weights.isValid()) return false
        if (!sourceStatus.contains("GREEN")) return false
        if (scores.keys != (1..80).toSet() || scores.values.any { !it.isFinite() }) return false
        if (!validRankings(top5, top10, top20)) return false

        val rankedByScore = scores.entries.sortedWith(
            compareByDescending<Map.Entry<Int, Double>> { it.value }
                .thenBy { BingoAnalyzerEngine.tieBreakKey(cutoffPeriod, it.key) }
        ).map { it.key }
        // Keep the three published lists internally consistent with the score table.
        return top5 == rankedByScore.take(5) &&
            top10 == rankedByScore.take(10) &&
            top20 == rankedByScore.take(20)
    }

    private fun validRankings(top5: List<Int>, top10: List<Int>, top20: List<Int>): Boolean {
        fun valid(values: List<Int>, expected: Int): Boolean =
            values.size == expected && values.all { it in 1..80 } && values.toSet().size == expected
        return valid(top5, 5) && valid(top10, 10) && valid(top20, 20) &&
            top10.take(5) == top5 && top20.take(10) == top10
    }

    private fun readPayloads(): List<JSONObject> {
        if (!file.exists()) return emptyList()
        return file.readLines(Charsets.UTF_8)
            .filter { it.isNotBlank() }
            .map { JSONObject(JSONObject(it).getString("payload")) }
    }

    private fun appendPayload(payload: JSONObject): Boolean {
        return try {
            if (!verify().valid) {
                false
            } else {
                val previous = if (file.exists() && file.length() > 0L) {
                    JSONObject(file.readLines(Charsets.UTF_8).last { it.isNotBlank() }).getString("hash")
                } else {
                    zeroHash
                }
                val payloadText = payload.toString()
                val envelope = JSONObject().apply {
                    put("previousHash", previous)
                    put("payload", payloadText)
                    put("hash", sha256(previous + "\n" + payloadText))
                }
                file.parentFile?.mkdirs()
                FileOutputStream(file, true).use { out ->
                    out.write((envelope.toString() + "\n").toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.US, it) }

    private fun JSONArray?.toIntList(): List<Int> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { optInt(it).takeIf { number -> number in 1..80 } }
    }
}
