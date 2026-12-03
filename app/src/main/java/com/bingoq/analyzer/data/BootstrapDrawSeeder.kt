package com.bingoq.analyzer.data

import android.content.Context
import android.util.Log
import com.bingoq.analyzer.model.BingoDraw
import org.json.JSONArray

/**
 * Bundled, read-only bootstrap history used only when the local database has fewer
 * than 30 draws. Existing user rows are never deleted or overwritten.
 * Online dual-source verification remains the only path that marks data GREEN.
 */
object BootstrapDrawSeeder {
    suspend fun seedIfNeeded(context: Context, dao: BingoDao): Int {
        if (dao.getDrawCount() >= 30) return 0

        return try {
            val raw = context.assets.open("bootstrap_draws.json")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            val array = JSONArray(raw)
            val existingPeriods = dao.getAllDraws().map { it.drawNo }.toHashSet()
            val missing = mutableListOf<BingoDraw>()

            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val drawNo = item.getString("drawNo")
                val date = item.optString("drawTime", "2026-12-02")
                val numbersJson = item.getJSONArray("numbers")
                val numbers = (0 until numbersJson.length()).map { numbersJson.getInt(it) }
                require(drawNo.matches(Regex("\\d{9}"))) { "Invalid draw period: $drawNo" }
                require(numbers.size == 20 && numbers.distinct().size == 20 && numbers.all { it in 1..80 }) {
                    "Invalid numbers for period $drawNo"
                }
                if (drawNo !in existingPeriods) missing.add(BingoDraw(drawNo, date, numbers))
            }

            if (missing.isNotEmpty()) dao.insertDraws(missing)
            Log.i("BingoBootstrap", "Seeded ${missing.size} missing bundled draws; existing rows preserved")
            missing.size
        } catch (error: Exception) {
            Log.e("BingoBootstrap", "Bundled bootstrap history could not be loaded", error)
            0
        }
    }
}
