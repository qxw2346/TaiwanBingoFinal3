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
                val result = withContext(Dispatchers.Default) {
                    val history = BingoDatabase.getInstance(applicationContext).bingoDao().getRecentDraws(1200)
                    WeightLabEngine.run(
                        historyNewestFirst = history,
                        requestedPeriods = periods,
                        alpha = alpha,
                        ridgeLambda = ridge,
                        base = WeightManager(applicationContext).getSavedWeights()
                    )
                }
                latestReport = result
                status.text = "資料讀取成功｜資料庫 ${result.historyCount} 期｜測試 ${result.evaluatedPeriods} 期"
                output.text = formatReport(result)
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

    private fun fmt(values: List<Int>): String =
        values.joinToString("、") { String.format(Locale.US, "%02d", it) }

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
