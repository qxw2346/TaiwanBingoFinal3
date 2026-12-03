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
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    suspend fun fetchAndVerify(
        fullBackfill: Boolean = false,
        onOfficialCandidate: (suspend (List<BingoDraw>, Long) -> Unit)? = null
    ): FetchResult =
        withContext(Dispatchers.IO) {
            coroutineScope {
                val daysToFetch = if (fullBackfill) 5 else 1

                // Query all providers concurrently. Official API remains the storage authority;
                // third-party pages are corroboration only and never replace official records.
                data class SourceResult(val name: String, val rows: List<BingoDraw>, val elapsedMs: Long)
                suspend fun timed(name: String, fetch: suspend () -> List<BingoDraw>): SourceResult {
                    val started = System.nanoTime()
                    val rows = try { fetch() } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        emptyList()
                    }
                    return SourceResult(name, rows.distinctBy { it.drawNo }
                        .sortedByDescending { it.drawNo.toLongOrNull() ?: 0L },
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                }
                val officialDeferred = async(Dispatchers.IO) {
                    timed("台彩官方 API") { fetchFromTaiwanLotteryApi(daysToFetch, fullBackfill) }
                }
                val timetableDeferred = async(Dispatchers.IO) {
                    timed("賓果歷史查詢") { fetchHtmlDraws("https://lottery.timetable.tw/draws/bin-guo-bin-guo") }
                }
                val jybDeferred = async(Dispatchers.IO) {
                    timed("台灣賓果開獎網") { fetchHtmlDraws("https://jyb.one/") }
                }
                val cpDeferred = async(Dispatchers.IO) {
                    timed("彩世界開獎網") { fetchHtmlDraws("https://cms.988cp.net/history?g=BingoBingo") }
                }

                val official = officialDeferred.await()
                val listOfficial = official.rows
                if (!fullBackfill && listOfficial.isNotEmpty() && onOfficialCandidate != null) {
                    try {
                        onOfficialCandidate.invoke(listOfficial.take(1000), official.elapsedMs)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                    }
                }

                val sources = listOf(
                    official,
                    timetableDeferred.await(),
                    jybDeferred.await(),
                    cpDeferred.await()
                )
                val primary = listOfficial.ifEmpty {
                    sources.drop(1).flatMap { it.rows }
                        .distinctBy { it.drawNo }
                        .sortedByDescending { it.drawNo.toLongOrNull() ?: 0L }
                }
                if (primary.isEmpty()) {
                    val detail = sources.joinToString("；") { it.name + "：無有效資料" }
                    return@coroutineScope FetchResult(Status.RED, emptyList(), detail)
                }

                // A period is verified only when the official API and at least one
                // third-party provider contain the same 20 unique numbers. Any observed
                // disagreement from a provider blocks that period instead of majority-voting.
                val conflictDrawNos = mutableSetOf<String>()
                val verifiedDrawNos = listOfficial.take(10).mapNotNull { officialDraw ->
                    val corroborators = sources.drop(1).mapNotNull { source ->
                        source.rows.firstOrNull { it.drawNo == officialDraw.drawNo }
                            ?.let { source.name to it }
                    }
                    val allObserved = listOf("台彩官方 API" to officialDraw) + corroborators
                    val canonical = officialDraw.numbers.toSet()
                    val hasConflict = allObserved.any { (_, draw) ->
                        draw.numbers.size != 20 || draw.numbers.toSet() != canonical
                    }
                    if (hasConflict) {
                        conflictDrawNos.add(officialDraw.drawNo)
                        val detail = allObserved.joinToString("；") { (name, draw) ->
                            name + "=" + draw.numbers.sorted().joinToString(",")
                        }
                        android.util.Log.e("BingoSource", "期號 ${officialDraw.drawNo} 來源衝突：${detail}")
                        null
                    } else {
                        officialDraw.drawNo.takeIf { corroborators.isNotEmpty() }
                    }
                }.toSet()

                val newest = primary.first()
                val latestVerified = newest.drawNo in verifiedDrawNos
                val sourceSummary = sources.joinToString("\n") { source ->
                    val row = source.rows.firstOrNull { it.drawNo == newest.drawNo }
                    val mark = when {
                        row == null -> "未取得該期"
                        row.numbers.size != 20 -> "號碼格式錯誤"
                        row.numbers.toSet() == newest.numbers.toSet() -> "一致"
                        else -> "不一致"
                    }
                    source.name + "：" + mark + "（" + source.rows.size +
                        " 期；最新 " + (source.rows.firstOrNull()?.drawNo ?: "--") +
                        "；耗時 " + source.elapsedMs + "ms）"
                } + if (listOfficial.isEmpty()) "\n官方來源未取得：第三方資料僅供暫時參考，不可正式核實" else ""

                // Keep official records authoritative. If official is unavailable, return
                // third-party rows for provisional analysis only; verifiedDrawNos stays empty.
                val storageRows = if (listOfficial.isNotEmpty()) listOfficial else primary
                FetchResult(
                    when {
                        newest.drawNo in conflictDrawNos -> Status.RED
                        latestVerified -> Status.GREEN
                        else -> Status.YELLOW
                    },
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

    /**
     * Resilient HTML reader used for independent public result pages.
     * It retries transient failures, strips dates/times/UI counters, and accepts
     * a period only when exactly 20 distinct values in 1..80 can be extracted.
     */
    private fun fetchHtmlDraws(url: String): List<BingoDraw> {
        repeat(2) { attempt ->
            try {
                val doc = Jsoup.connect(url)
                    .userAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
                    .header("Accept", "text/html,application/xhtml+xml")
                    .header("Cache-Control", "no-cache")
                    .timeout(8000)
                    .maxBodySize(2 * 1024 * 1024)
                    .get()
                val parsed = parseThirdPartyHtml(doc)
                if (parsed.isNotEmpty()) return parsed
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                android.util.Log.w("BingoSource", "HTML source failed (attempt ${attempt + 1}): ${url}", e)
            }
            if (attempt == 0) {
                try { Thread.sleep(300) } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return emptyList()
                }
            }
        }
        return emptyList()
    }

    private fun parseThirdPartyHtml(doc: Document): List<BingoDraw> {
        val results = mutableListOf<BingoDraw>()
        val marker = Regex("(?:No\\.?\\s*|第\\s*|期別\\s*[:：]?\\s*|期號\\s*[:：]?\\s*)(1\\d{8})")
        val text = doc.body()?.text().orEmpty()
        val matches = marker.findAll(text).toList()
        for (i in matches.indices) {
            val match = matches[i]
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else text.length
            var block = text.substring(match.range.last + 1, end)
            block = block
                .replace(Regex("20\\d{2}[-/]\\d{1,2}[-/]\\d{1,2}(?:\\s+\\d{1,2}:\\d{2}(?::\\d{2})?)?"), " ")
                .replace(Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b"), " ")
                .replace(Regex("\\b(?:20球顯示方式|80選20|每5分鐘一期|每五分鐘一期)\\b"), " ")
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
        // Some providers render the current draw without a textual prefix inside a table row.
        if (results.isEmpty()) {
            for (row in doc.select("tr, li, article")) {
                val rowText = row.text()
                val period = Regex("(1\\d{8})").find(rowText)?.groupValues?.get(1) ?: continue
                val after = rowText.substringAfter(period)
                    .replace(Regex("20\\d{2}[-/]\\d{1,2}[-/]\\d{1,2}"), " ")
                    .replace(Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b"), " ")
                val nums = Regex("\\b\\d{1,2}\\b").findAll(after)
                    .mapNotNull { it.value.toIntOrNull() }
                    .filter { it in 1..80 }.distinct().take(20).toList()
                if (nums.size == 20) results.add(BingoDraw(period, "", nums))
            }
        }
        return results.distinctBy { it.drawNo }
            .sortedByDescending { it.drawNo.toLongOrNull() ?: 0L }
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
