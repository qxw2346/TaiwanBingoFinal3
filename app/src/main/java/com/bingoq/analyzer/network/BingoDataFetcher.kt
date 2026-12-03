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
        val sourceSummary: String = "",
        val verifiedDrawNos: Set<String> = emptySet()
    )

    // Bounded network waits prevent one slow provider from holding the live refresh indefinitely.
    private val client = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(3, TimeUnit.SECONDS)
        .build()

    suspend fun fetchAndVerify(
        fullBackfill: Boolean = false,
        onOfficialCandidate: (suspend (List<BingoDraw>, Long) -> Unit)? = null
    ): FetchResult =
        withContext(Dispatchers.IO) {
            coroutineScope {
                val daysToFetch = if (fullBackfill) 5 else 1

                // Only the two validated sources are active; fetch concurrently.
                // Both providers start together. Short HTTP timeouts keep a slow
                // secondary page from delaying the foreground latest-draw refresh.
                val officialDeferred = async(Dispatchers.IO) {
                    val startedAt = System.nanoTime()
                    val rows = fetchFromTaiwanLotteryApi(daysToFetch, fullBackfill)
                    rows to TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
                }
                val historyDeferred = async(Dispatchers.IO) {
                    val startedAt = System.nanoTime()
                    val rows = fetchFromTimetable()
                    rows to TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
                }

                val (officialRows, officialMs) = officialDeferred.await()
                val listOfficial = officialRows.sortedByDescending { it.drawNo.toLongOrNull() ?: 0L }

                // Publish a provisional official candidate immediately, before awaiting
                // the slower secondary HTML source. The caller must keep it in memory
                // only; this callback is not a verification or persistence boundary.
                if (!fullBackfill && listOfficial.isNotEmpty() && onOfficialCandidate != null) {
                    try {
                        onOfficialCandidate.invoke(listOfficial.take(1000), officialMs)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                    }
                }

                val (historyRows, historyMs) = historyDeferred.await()
                val listHistory = historyRows.sortedByDescending { it.drawNo.toLongOrNull() ?: 0L }

                val sources = listOf(
                    "台彩官方 API" to listOfficial,
                    "賓果歷史查詢" to listHistory
                )
                val primary = listOfficial.ifEmpty { listHistory }
                if (primary.isEmpty()) {
                    return@coroutineScope FetchResult(
                        Status.RED, emptyList(),
                        "台彩官方 API 與賓果歷史查詢均未取得有效資料"
                    )
                }

                // Verify overlapping recent periods. Any same-period number conflict
                // blocks writes; only matching periods are eligible for audit settlement.
                val verifiedDrawNos = primary.take(10).mapNotNull { target ->
                    val samePeriod = sources.mapNotNull { (name, rows) ->
                        rows.firstOrNull { it.drawNo == target.drawNo }?.let { name to it }
                    }
                    val distinctResults = samePeriod.map { it.second.numbers.toSet() }.distinct()
                    if (samePeriod.size >= 2 && distinctResults.size > 1) {
                        val conflict = samePeriod.joinToString("；") { pair ->
                            pair.first + "=" + pair.second.numbers.sorted().joinToString(",")
                        }
                        return@coroutineScope FetchResult(
                            Status.RED, emptyList(),
                            "期號 " + target.drawNo + " 來源衝突：" + conflict
                        )
                    }
                    target.drawNo.takeIf { samePeriod.size == 2 && distinctResults.size == 1 }
                }.toSet()

                val newest = primary.first()
                val latestVerified = newest.drawNo in verifiedDrawNos
                // Official history is authoritative for storage. The history-query
                // source is used for cross-checking, never to fill missing official rows.
                val storageRows = if (listOfficial.isNotEmpty()) listOfficial else listHistory
                val sourceSummary = sources.joinToString("\n") { pair ->
                    val rows = pair.second
                    val row = rows.firstOrNull { it.drawNo == newest.drawNo }
                    val mark = if (row == null) "未取得"
                    else if (row.numbers.toSet() == newest.numbers.toSet()) "一致"
                    else "不一致"
                    val latency = if (pair.first == "台彩官方 API") officialMs else historyMs
                    pair.first + "：" + mark + "（" + rows.size +
                        " 期；最新 " + (rows.firstOrNull()?.drawNo ?: "--") +
                        "；耗時 " + latency + "ms）"
                }

                FetchResult(
                    if (latestVerified) Status.GREEN else Status.YELLOW,
                    storageRows.take(1000),
                    sourceSummary,
                    verifiedDrawNos
                )
            }
        }

    private fun fetchFromTaiwanLotteryApi(days: Int, fullBackfill: Boolean): List<BingoDraw> {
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
                if (!fullBackfill && latestSuccess) {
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
                .header("Cache-Control", "no-cache, no-store, max-age=0")
                .header("Pragma", "no-cache")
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

    private fun fetchHtmlDraws(url: String): List<BingoDraw> {
        return try {
            val doc = Jsoup.connect(url)
                .userAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                .timeout(2500)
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
