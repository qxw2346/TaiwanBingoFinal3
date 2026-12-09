package com.bingoq.analyzer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.bingoq.analyzer.algorithm.WeightLabEngine
import com.bingoq.analyzer.data.BingoDatabase
import com.bingoq.analyzer.data.WeightManager
import com.bingoq.analyzer.model.WeightConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

class WeightLabActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var output: TextView
    private lateinit var periodsInput: EditText
    private lateinit var alphaInput: EditText
    private lateinit var ridgeInput: EditText
    private var latestReport: WeightLabEngine.Report? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
        loadAndRun()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 28, 28, 36)
            setBackgroundColor(Color.rgb(18, 18, 18))
        }
        fun text(value: String, size: Float = 14f, color: Int = Color.WHITE, bold: Boolean = false): TextView =
            TextView(this).apply {
                text = value
                textSize = size
                setTextColor(color)
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, 8, 0, 8)
            }
        root.addView(text("BINGO WEIGHT LAB", 22f, Color.rgb(255, 215, 0), true))
        root.addView(text("獨立影子研究｜不會修改正式九因子權重", 13f, Color.LTGRAY))
        status = text("正在讀取 App 真實開獎資料…", 13f, Color.CYAN)
        root.addView(status)

        root.addView(text("研究參數", 17f, Color.rgb(255, 215, 0), true))
        fun input(label: String, value: String): EditText {
            root.addView(text(label, 12f, Color.LTGRAY))
            return EditText(this).apply {
                setText(value)
                setTextColor(Color.WHITE)
                setHintTextColor(Color.GRAY)
                setSingleLine(true)
                setPadding(16, 4, 16, 4)
                backgroundTintList = android.content.res.ColorStateList.valueOf(Color.GRAY)
                root.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 52))
            }
        }
        periodsInput = input("盲測期數（主要建議 50）", "50")
        alphaInput = input("EWMA 混合係數（0.50～0.99）", "0.85")
        ridgeInput = input("Ridge 收縮參數（0～10）", "0.25")

        root.addView(Button(this).apply {
            text = "重新讀取資料並執行盲測"
            setOnClickListener { loadAndRun() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 52))
        root.addView(Button(this).apply {
            text = "複製研究報告"
            setOnClickListener { copyReport() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 48))
        root.addView(text("研究結果", 17f, Color.rgb(255, 215, 0), true))
        output = text("尚未完成測算", 13f, Color.WHITE)
        root.addView(output)

        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun loadAndRun() {
        val periods = periodsInput.text.toString().toIntOrNull()
        val alpha = alphaInput.text.toString().toDoubleOrNull()
        val ridge = ridgeInput.text.toString().toDoubleOrNull()
        if (periods == null || alpha == null || ridge == null) {
            Toast.makeText(this, "請檢查研究參數格式", Toast.LENGTH_LONG).show()
            return
        }
        status.text = "正在讀取本機資料庫並進行時間順序盲測…"
        output.text = "計算中，請稍候。"
        lifecycleScope.launch {
            try {
                val payload = withContext(Dispatchers.Default) {
                    val history = BingoDatabase.getInstance(applicationContext).bingoDao().getRecentDraws(1200)
                    val base = WeightManager(applicationContext).getSavedWeights()
                    val report = WeightLabEngine.run(
                        historyNewestFirst = history,
                        requestedPeriods = periods,
                        alpha = alpha,
                        ridgeLambda = ridge,
                        base = base
                    )
                    val ledger = settleAndSaveLedger(history, report, base)
                    report to ledger
                }
                val result = payload.first
                latestReport = result
                status.text = "資料讀取成功｜資料庫 ${result.historyCount} 期｜測試 ${result.evaluatedPeriods} 期"
                output.text = formatReport(result) + "\\n\\n" + payload.second
            } catch (e: Exception) {
                status.text = "研究未完成"
                output.text = "原因：${e.message ?: "未知錯誤"}\n\n請確認已同步足夠的真實開獎資料。"
            }
        }
    }

    private fun formatReport(r: WeightLabEngine.Report): String = buildString {
        appendLine("【資料與時間順序】")
        appendLine("歷史資料：${r.historyCount} 期")
        appendLine("測試窗口：${r.evaluatedPeriods} 期")
        appendLine("最舊測試截止期：${r.oldestCutoff}")
        appendLine("最新測試目標期：${r.newestTarget}")
        appendLine("每期只使用目標期之前的資料；目標期號碼不參與該期計分。")
        appendLine()
        appendLine("【本次權重參數（A～I，百分比）】")
        appendLine("BASE：${fmtWeights(r.baseWeightsPct)}")
        appendLine("EWMA：${fmtWeights(r.ewmaWeightsPct)}")
        appendLine("L2 收縮（Ridge-style，非回歸擬合）：${fmtWeights(r.ridgeWeightsPct)}")
        appendLine("【模型比較｜每期平均命中】")
        appendLine("隨機基準：Top3 0.75｜Top10 2.50｜Top20 5.00")
        r.results.forEach { m ->
            appendLine()
            appendLine(m.name)
            appendMetric("Top3", m.top3)
            appendMetric("Top10", m.top10)
            appendMetric("Top20", m.top20)
        }
        appendLine()
        appendLine("【下一期影子預測】")
        appendLine("資料截止期：${r.nextCutoff}")
        appendLine("目標期：${r.nextTarget}")
        appendLine("BASE Top3：${fmt(r.baseTop3)}")
        appendLine("EWMA Top3：${fmt(r.ewmaTop3)}（alpha=${r.alpha}）")
        appendLine("RIDGE Top3：${fmt(r.ridgeTop3)}（lambda=${r.ridgeLambda}）")
        appendLine()
        appendLine("【重要限制】")
        appendLine("研究模型不會自動套用正式權重。50 期結果只作初步比較，不能單憑一次回測宣稱有穩定優勢。")
        appendLine("下一期預測已在本次顯示；請在開獎前保存本報告，開獎後再核對。")
    }

    private fun StringBuilder.appendMetric(label: String, m: com.bingoq.analyzer.algorithm.StatisticalAuditEngine.Metric) {
        appendLine(
            "  $label：${String.format(Locale.US, "%.3f", m.meanHits)} 顆／期" +
                "｜基準 ${String.format(Locale.US, "%.2f", m.randomExpected)}" +
                "｜差 ${String.format(Locale.US, "%+.3f", m.lift)}" +
                "｜95% CI [${String.format(Locale.US, "%.3f", m.meanCiLow)}, ${String.format(Locale.US, "%.3f", m.meanCiHigh)}]"
        )
    }

    private fun fmtWeights(values: List<Double>): String =
        values.mapIndexed { index, value ->
            "${'A' + index}:${String.format(Locale.US, "%.1f", value)}%"
        }.joinToString("  ")

    private fun fmt(values: List<Int>): String =
        values.joinToString("、") { String.format(Locale.US, "%02d", it) }

    /**
     * Local prospective ledger. Predictions are appended before settlement;
     * a target is settled only after that exact drawNo exists in Room.
     */
    private fun settleAndSaveLedger(
        history: List<com.bingoq.analyzer.model.BingoDraw>,
        report: WeightLabEngine.Report,
        base: WeightConfig
    ): String {
        val file = File(filesDir, "weight_lab_predictions.jsonl")
        val rows = file.takeIf { it.exists() }?.readLines().orEmpty()
        val settledIds = rows.mapNotNull { line ->
            runCatching { JSONObject(line).takeIf { it.optString("type") == "settlement" }?.optString("id") }.getOrNull()
        }.toSet()
        val byPeriod = history.associateBy { it.drawNo }
        var newlySettled = 0
        rows.filter { line ->
            runCatching { JSONObject(line).optString("type") == "prediction" }.getOrDefault(false)
        }.forEach { line ->
            runCatching {
                val prediction = JSONObject(line)
                val id = prediction.getString("id")
                val target = prediction.getString("target")
                val actual = byPeriod[target]?.numbers ?: return@runCatching
                if (id in settledIds) return@runCatching
                val baseTop = jsonNumbers(prediction.getJSONArray("baseTop20"))
                val ewmaTop = jsonNumbers(prediction.getJSONArray("ewmaTop20"))
                val ridgeTop = jsonNumbers(prediction.getJSONArray("ridgeTop20"))
                val settlement = JSONObject().apply {
                    put("type", "settlement")
                    put("id", id)
                    put("target", target)
                    put("actual", JSONArray(actual))
                    put("baseTop3Hits", baseTop.take(3).count { it in actual })
                    put("baseTop10Hits", baseTop.take(10).count { it in actual })
                    put("baseTop20Hits", baseTop.count { it in actual })
                    put("ewmaTop3Hits", ewmaTop.take(3).count { it in actual })
                    put("ewmaTop10Hits", ewmaTop.take(10).count { it in actual })
                    put("ewmaTop20Hits", ewmaTop.count { it in actual })
                    put("ridgeTop3Hits", ridgeTop.take(3).count { it in actual })
                    put("ridgeTop10Hits", ridgeTop.take(10).count { it in actual })
                    put("ridgeTop20Hits", ridgeTop.count { it in actual })
                    put("settledAt", System.currentTimeMillis())
                }
                file.appendText(settlement.toString() + "\\n")
                newlySettled++
            }
        }

        val weightKey = listOf(base.wA, base.wB, base.wC, base.wD, base.wE, base.wF, base.wG, base.wH, base.wI).joinToString("-")
        val id = "${report.nextCutoff}-${report.nextTarget}-${report.alpha}-${report.ridgeLambda}-${weightKey}"
        val latestRows = file.takeIf { it.exists() }?.readLines().orEmpty()
        val alreadySaved = latestRows.any { line ->
            runCatching {
                val obj = JSONObject(line)
                obj.optString("type") == "prediction" && obj.optString("id") == id
            }.getOrDefault(false)
        }
        if (!alreadySaved) {
            val prediction = JSONObject().apply {
                put("type", "prediction")
                put("id", id)
                put("cutoff", report.nextCutoff)
                put("target", report.nextTarget)
                put("createdAt", System.currentTimeMillis())
                put("alpha", report.alpha)
                put("ridgeLambda", report.ridgeLambda)
                put("baseTop20", JSONArray(report.baseTop20))
                put("ewmaTop20", JSONArray(report.ewmaTop20))
                put("ridgeTop20", JSONArray(report.ridgeTop20))
                put("historyCount", report.historyCount)
                put("evaluationPeriods", report.evaluatedPeriods)
            }
            file.appendText(prediction.toString() + "\\n")
        }
        val finalRows = file.takeIf { it.exists() }?.readLines().orEmpty()
        val predictionCount = finalRows.count { runCatching { JSONObject(it).optString("type") == "prediction" }.getOrDefault(false) }
        val settlementRows = finalRows.mapNotNull { line ->
            runCatching { JSONObject(line).takeIf { it.optString("type") == "settlement" } }.getOrNull()
        }
        val latestSettlement = settlementRows.lastOrNull()
        return buildString {
            appendLine("【前瞻預測紀錄】")
            appendLine("已保存預測：$predictionCount 筆｜本次新增結算：$newlySettled 筆")
            if (latestSettlement != null) {
                appendLine("最近結算：第${latestSettlement.optString("target")}期")
                appendLine("BASE Top3/10/20：${latestSettlement.optInt("baseTop3Hits")}/${latestSettlement.optInt("baseTop10Hits")}/${latestSettlement.optInt("baseTop20Hits")}")
                appendLine("EWMA Top3/10/20：${latestSettlement.optInt("ewmaTop3Hits")}/${latestSettlement.optInt("ewmaTop10Hits")}/${latestSettlement.optInt("ewmaTop20Hits")}")
                appendLine("RIDGE Top3/10/20：${latestSettlement.optInt("ridgeTop3Hits")}/${latestSettlement.optInt("ridgeTop10Hits")}/${latestSettlement.optInt("ridgeTop20Hits")}")
            } else {
                appendLine("尚無目標期已開獎的前瞻紀錄。")
            }
            appendLine("紀錄檔：weight_lab_predictions.jsonl（預測先保存，期號開出後才結算）")
        }
    }

    private fun jsonNumbers(array: JSONArray): List<Int> =
        (0 until array.length()).map { array.getInt(it) }

    private fun copyReport() {
        val report = latestReport ?: run {
            Toast.makeText(this, "尚無研究結果可複製", Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Bingo Weight Lab", formatReport(report)))
        Toast.makeText(this, "研究報告已複製", Toast.LENGTH_SHORT).show()
    }
}
