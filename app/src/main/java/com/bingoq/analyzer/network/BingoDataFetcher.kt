package com.bingoq.analyzer.network
import com.bingoq.analyzer.model.BingoDraw
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class BingoDataFetcher {
    enum class Status {
        GREEN, YELLOW, RED
    }

    data class FetchResult(
        val status: Status,
        val draws: List<BingoDraw>,
        val sourceSummary: String = ""
    )

    // Bounded network waits prevent one slow provider from holding the live refresh indefinitely.
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    suspend fun fetchAndVerify(fullBackfill: Boolean = false): FetchResult =
        withContext(Dispatchers.IO) {
            coroutineScope {
                val daysToFetch = if (fullBackfill) 5 else 1

                // Start all providers together. Pilio is a fallback mirror, not an
                // independent authority and therefore cannot by itself produce GREEN.
                val officialDeferred = async(Dispatchers.IO) {
                    fetchFromTaiwanLotteryApi(daysToFetch)
                }
                val timetableDeferred = async(Dispatchers.IO) { fetchFromTimetable() }
                val pilioDeferred = async(Dispatchers.IO) { fetchFromPilio() }

                val listOfficial = officialDeferred.await()
                    .sortedByDescending { it.drawNo.toLongOrNull() ?: 0L }
                val listTimetable = timetableDeferred.await()
                    .sortedByDescending { it.drawNo.toLongOrNull() ?: 0L }
                val listPilio = pilioDeferred.await()
                    .sortedByDescending { it.drawNo.toLongOrNull() ?: 0L }

                // Keep authority/verification separate from the additional fallback.
                val trustedSources = listOf(
                    "台彩官方 API" to listOfficial,
                    "賓果歷史查詢" to listTimetable
                )
                val allSources = trustedSources + listOf("Pilio 備援鏡像" to listPilio)

                val primary = listOfficial.ifEmpty {
                    listTimetable.ifEmpty { listPilio }
                }
                if (primary.isEmpty()) {
                    return@coroutineScope FetchResult(
                        Status.RED,
                        emptyList(),
                        "台彩官方 API、賓果歷史查詢及 Pilio 備援均未取得有效資料"
                    )
                }

                val recentDraws = primary.take(5)
                var latestVerified = false
                for (target in recentDraws) {
                    // Only the two established sources can block a write on conflict.
                    // Pilio is displayed for fallback/diagnostics, not treated as an
                    // independent authority because its page references official data.
                    val verificationRows = trustedSources.mapNotNull { (name, rows) ->
                        rows.firstOrNull { it.drawNo == target.drawNo }?.let { name to it }
                    }
                    val distinctVerifiedResults =
                        verificationRows.map { it.second.numbers.toSet() }.distinct()

                    if (verificationRows.size >= 2 && distinctVerifiedResults.size > 1) {
                        val conflict = verificationRows.joinToString("；") { pair ->
                            pair.first + "=" + pair.second.numbers.sorted().joinToString(",")
                        }
                        return@coroutineScope FetchResult(
                            Status.RED,
                            emptyList(),
                            "期號 " + target.drawNo + " 正式來源衝突：" + conflict
                        )
                    }

                    if (target.drawNo == recentDraws.first().drawNo) {
                        latestVerified =
                            verificationRows.size == 2 && distinctVerifiedResults.size == 1
                    }
                }

                // Prefer official rows on duplicate periods, then the established
                // history source, then Pilio's mirror fallback.
                val merged = allSources.flatMap { it.second }
                    .distinctBy { it.drawNo }
                    .sortedByDescending { it.drawNo.toLongOrNull() ?: 0L }
                    .take(1000)

                val newest = recentDraws.first()
                val sourceSummary = allSources.joinToString("\n") { pair ->
                    val rows = pair.second
                    val row = rows.firstOrNull { it.drawNo == newest.drawNo }
                    val mark = if (row == null) "未取得"
                    else if (row.numbers.toSet() == newest.numbers.toSet()) "一致"
                    else "不一致"
                    pair.first + "：" + mark + "（" + rows.size +
                        " 期；最新 " + (rows.firstOrNull()?.drawNo ?: "--") + "）"
                }

                FetchResult(
                    if (latestVerified) Status.GREEN else Status.YELLOW,
                    merged,
                    sourceSummary
                )
            }
        }

    private fun fetchFromTaiwanLotteryApi(days: Int): List<BingoDraw> {
        val results = mutableListOf<BingoDraw>()
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Asia/Taipei")
        }
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Taipei"))
        for (dayOffset in 0 until days) {
            val dateStr = sdf.format(cal.time)
            if (dayOffset == 0) {
                // Fast path: the dedicated latest-result endpoint is sufficient for
                // foreground refresh. Full history catch-up still reads date pages.
                val latestSuccess = tryFetchOfficialUrl(
                    "https://api.taiwanlottery.com/TLCAPIWeB/Lottery/LatestBingoResult",
                    results
                )
                if (days == 1 && latestSuccess) {
                    return results.distinctBy { it.drawNo }
                }
            }

            var daySuccess = tryFetchOfficialUrl(
                "https://api.taiwanlottery.com/TLCAPIWeB/Lottery/BingoResult?openDate=" +
                    dateStr + "&pageNum=1&pageSize=210",
                results
            )
            if (!daySuccess) {
                for (page in 1..4) {
                    val pageOk = tryFetchOfficialUrl(
                        "https://api.taiwanlottery.com/TLCAPIWeB/Lottery/BingoResult?openDate=" +
                            dateStr + "&pageNum=" + page + "&pageSize=50",
                        results
                    )
                    if (!pageOk) break
                    daySuccess = true
                }
            } else if (days > 1) {
                tryFetchOfficialUrl(
                    "https://api.taiwanlottery.com/TLCAPIWeB/Lottery/BingoResult?openDate=" +
                        dateStr + "&pageNum=2&pageSize=210",
                    results
                )
            }
            cal.add(Calendar.DAY_OF_MONTH, -1)
        }
        return results.distinctBy { it.drawNo }
    }

    private fun tryFetchOfficialUrl(url: String, out: MutableList<BingoDraw>): Boolean {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: return false
                if (!resp.isSuccessful || body.isBlank()) return false
                val root = JSONObject(body)
                val beforeCount = out.size
                val contentObj = root.optJSONObject("content")
                if (contentObj != null) {
                    val keys = contentObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val arr = contentObj.optJSONArray(key)
                        if (arr != null) parseBingoJsonArray(arr, out)
                        val subObj = contentObj.optJSONObject(key)
                        if (subObj != null) parseBingoJsonObject(subObj)?.let { out.add(it) }
                    }
                } else {
                    val contentArr = root.optJSONArray("content")
                    if (contentArr != null) parseBingoJsonArray(contentArr, out)
                }
                out.size > beforeCount
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
    }

    private fun parseBingoJsonArray(arr: JSONArray, out: MutableList<BingoDraw>) {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            parseBingoJsonObject(obj)?.let { out.add(it) }
        }
    }

    private fun parseBingoJsonObject(obj: JSONObject): BingoDraw? {
        val drawNo = obj.optString("drawTerm", "").trim()
        if (drawNo.isEmpty() || drawNo == "null") return null
        val dDate = obj.optString("dDate", "").trim().let { if (it == "null") "" else it }
        val openDate = obj.optString("openDate", "").trim().let { if (it == "null") "" else it }
        val time = dDate.ifBlank { openDate }
        val nums = extractNumbers(obj, "bigShowOrder")
            .ifEmpty { extractNumbers(obj, "openShowOrder") }
        return if (nums.size == 20) BingoDraw(drawNo, time, nums) else null
    }

    private fun extractNumbers(obj: JSONObject, key: String): List<Int> {
        val arr = obj.optJSONArray(key)
        if (arr != null) {
            val list = mutableListOf<Int>()
            for (i in 0 until arr.length()) {
                val value = arr.optString(i).trim().toIntOrNull() ?: arr.optInt(i, -1)
                if (value in 1..80) list.add(value)
            }
            val unique = list.distinct()
            if (unique.size == 20) return unique
        }
        val str = obj.optString(key, "")
        if (str.isNotBlank() && str != "null") {
            val unique = str.split(Regex("[,\\s]+"))
                .mapNotNull { it.trim().toIntOrNull() }
                .filter { it in 1..80 }
                .distinct()
            if (unique.size == 20) return unique
        }
        return emptyList()
    }

    private fun fetchFromTimetable(): List<BingoDraw> =
        fetchHtmlDraws("https://lottery.timetable.tw/bin-guo-bin-guo")

    /**
     * Pilio currently publishes the latest draw and a rolling history list.
     * Its own notice says its data is automatically referenced from Taiwan Lottery,
     * so it is a fallback mirror and never upgrades a single-source result to GREEN.
     */
    private fun fetchFromPilio(): List<BingoDraw> {
        return try {
            val doc = Jsoup.connect("https://www.pilio.idv.tw/bingo/list.asp")
                .userAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                .timeout(3500)
                .get()
            parsePilioPage(doc)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            emptyList()
        }
    }

    private fun parsePilioPage(doc: Document): List<BingoDraw> {
        val pageText = doc.body().text()
        val marker = Regex("期別\\s*[:：]?\\s*(\\d{9})")
        val matches = marker.findAll(pageText).toList()
        val results = mutableListOf<BingoDraw>()
        for (i in matches.indices) {
            val match = matches[i]
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else pageText.length
            var block = pageText.substring(match.range.last + 1, end)
            block = block
                .replace(Regex("20\\d{2}[-/]\\d{1,2}[-/]\\d{1,2}"), " ")
                .replace(Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b"), " ")
            val numbers = Regex("\\b\\d{1,2}\\b").findAll(block)
                .mapNotNull { it.value.toIntOrNull() }
                .filter { it in 1..80 }
                .distinct()
                .take(20)
                .toList()
            if (numbers.size == 20) {
                results.add(BingoDraw(match.groupValues[1], "", numbers))
            }
        }
        return results.distinctBy { it.drawNo }
    }

    private fun fetchHtmlDraws(url: String): List<BingoDraw> {
        return try {
            val doc = Jsoup.connect(url)
                .userAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                .timeout(4500)
                .get()
            val pageText = doc.body().text()
            val marker = Regex("(?:期別\\s*[:：]?\\s*|No\\.\\s*)(\\d{9})")
            val matches = marker.findAll(pageText).toList()
            val results = mutableListOf<BingoDraw>()
            for (i in matches.indices) {
                val match = matches[i]
                val end = if (i + 1 < matches.size) matches[i + 1].range.first else pageText.length
                var block = pageText.substring(match.range.last + 1, end)
                block = block.replace(Regex("20\\d{2}[-/]\\d{1,2}[-/]\\d{1,2}"), " ")
                    .replace(Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b"), " ")
                val numbers = Regex("\\b\\d{1,2}\\b").findAll(block)
                    .mapNotNull { it.value.toIntOrNull() }
                    .filter { it in 1..80 }
                    .distinct()
                    .take(20)
                    .toList()
                if (numbers.size == 20) {
                    results.add(BingoDraw(match.groupValues[1], "", numbers))
                }
            }
            results.distinctBy { it.drawNo }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            emptyList()
        }
    }

    /**
     * Retained for historical recovery experiments; Auzo is not an active source
     * because its previous parsing/reliability checks were not satisfactory.
     */
    private fun fetchFromAuzo(days: Int): List<BingoDraw> {
        val results = mutableListOf<BingoDraw>()
        val tz = TimeZone.getTimeZone("Asia/Taipei")
        val calendar = Calendar.getInstance(tz)
        val dateFormat = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = tz }
        for (offset in 0 until days.coerceAtLeast(1)) {
            val datePart = dateFormat.format(calendar.time)
            val url = "https://lotto.auzonet.com/bingobingo/list_" + datePart + ".html"
            try {
                val doc = Jsoup.connect(url)
                    .userAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                    .timeout(15000)
                    .get()
                parseAuzoHistoricalDoc(doc, results)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            }
            calendar.add(Calendar.DAY_OF_MONTH, -1)
        }
        return results.distinctBy { it.drawNo }
    }

    private fun parseAuzoHistoricalDoc(doc: Document, out: MutableList<BingoDraw>) {
        val periodPattern = Regex("\\b(1[1-9]\\d{7})\\b")
        for (tr in doc.select("tr")) {
            val rowText = tr.text()
            val periodMatch = periodPattern.find(rowText) ?: continue
            val drawNo = periodMatch.groupValues[1]
            var remainder = rowText.substring(periodMatch.range.last + 1)
            remainder = remainder
                .replace(Regex("20\\d{2}[-/]\\d{1,2}[-/]\\d{1,2}"), " ")
                .replace(Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b"), " ")
            val numbers = Regex("\\b\\d{1,2}\\b").findAll(remainder)
                .mapNotNull { it.value.toIntOrNull() }
                .filter { it in 1..80 }
                .distinct()
                .take(20)
                .toList()
            if (numbers.size == 20) out.add(BingoDraw(drawNo, "", numbers))
        }
    }
}
