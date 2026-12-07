package com.bingoq.analyzer
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.GridLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.bingoq.analyzer.audit.PredictionAuditStore
import com.bingoq.analyzer.algorithm.BingoAnalyzerEngine
import com.bingoq.analyzer.algorithm.RecommendationEngine
import com.bingoq.analyzer.algorithm.WeightComparisonEngine
import com.bingoq.analyzer.data.BingoDatabase
import com.bingoq.analyzer.data.BootstrapDrawSeeder
import com.bingoq.analyzer.data.WeightManager
import com.bingoq.analyzer.databinding.ActivityMainBinding
import com.bingoq.analyzer.model.HitRateRecommendation
import com.bingoq.analyzer.model.OptimizationResult
import com.bingoq.analyzer.model.WeightConfig
import com.bingoq.analyzer.network.BingoDataFetcher
import com.bingoq.analyzer.util.BingoCountdownManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
class MainActivity : AppCompatActivity() {
    companion object {
        private const val ANALYSIS_WINDOW_LIMIT = 1000
        private const val DB_RETENTION_CAP = 1200
        private const val RECOMMENDED_MIN_SAMPLES = 200
        private const val BACKFILL_THRESHOLD = 1000
    }
    private lateinit var binding: ActivityMainBinding
    private lateinit var countdownManager: BingoCountdownManager
    private lateinit var weightManager: WeightManager
    private var startupFailed: Boolean = false
    private var currentWeights = WeightConfig.default()
    private var currentRecommendation: HitRateRecommendation? = null
    private var lastNetworkStatus: BingoDataFetcher.Status = BingoDataFetcher.Status.RED
    private var lastSourceSummary: String = "資料來源：尚未取得"
    private var isUiEditingUnlocked: Boolean = false
    private var analysisJob: Job? = null
    private var optimizationJob: Job? = null
    private var backfillJob: Job? = null
    private var liveDrawPollingJob: Job? = null
    private var activeTasksCount: Int = 0
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            binding = ActivityMainBinding.inflate(layoutInflater)
            setContentView(binding.root)
            // Initialize lifecycle-dependent components before any other setup can fail.
            initCountdown()
            weightManager = WeightManager(this)
            currentWeights = weightManager.getSavedWeights()
            populateWeightsToUI(currentWeights)
            setUiEditingUnlocked(false)
            initListeners()
            loadDataAndAnalyze()
        } catch (error: Throwable) {
            startupFailed = true
            android.util.Log.e("BingoStartup", "MainActivity startup failed", error)
            showStartupDiagnostic(error)
        }
    }

    private fun showStartupDiagnostic(error: Throwable) {
        val details = android.util.Log.getStackTraceString(error)
        val scroll = android.widget.ScrollView(this)
        val panel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
            setBackgroundColor(Color.rgb(18, 18, 18))
        }
        panel.addView(TextView(this).apply {
            text = "APP 啟動診斷"
            textSize = 22f
            setTextColor(Color.WHITE)
        })
        panel.addView(TextView(this).apply {
            text = "啟動時發生錯誤。請按「複製錯誤內容」，將文字貼回對話。"
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(0, 20, 0, 20)
        })
        panel.addView(android.widget.Button(this).apply {
            text = "複製錯誤內容"
            setOnClickListener {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Bingo startup error", details))
                Toast.makeText(this@MainActivity, "錯誤內容已複製，請貼回對話", Toast.LENGTH_LONG).show()
            }
        })
        panel.addView(TextView(this).apply {
            text = details
            textSize = 11f
            setTextColor(Color.LTGRAY)
            setPadding(0, 20, 0, 0)
        })
        scroll.addView(panel)
        setContentView(scroll)
    }
    @Synchronized
    private fun incrementTask() {
        activeTasksCount++
        binding.progressBar.visibility = View.VISIBLE
    }
    @Synchronized
    private fun decrementTask() {
        activeTasksCount = maxOf(0, activeTasksCount - 1)
        if (activeTasksCount == 0) {
            binding.progressBar.visibility = View.GONE
        }
    }
    private fun populateWeightsToUI(w: WeightConfig) {
        binding.etWeightA.setText(w.wA.toString())
        binding.etWeightB.setText(w.wB.toString())
        binding.etWeightC.setText(w.wC.toString())
        binding.etWeightD.setText(w.wD.toString())
        binding.etWeightE.setText(w.wE.toString())
        binding.etWeightF.setText(w.wF.toString())
        binding.etWeightG.setText(w.wG.toString())
        binding.etWeightH.setText(w.wH.toString())
        binding.etWeightI.setText(w.wI.toString())
        val dateStr = SimpleDateFormat("MM/dd HH:mm", Locale.TAIWAN).format(Date(w.updatedAt))
        binding.tvWeightMeta.text = "版本: v" + w.version + " | 模式: " + w.mode + " | 總權重: " + w.totalWeight() + " | 存檔: " + dateStr
    }
    private fun setUiEditingUnlocked(unlocked: Boolean) {
        isUiEditingUnlocked = unlocked
        val inputs = listOf(
            binding.etWeightA, binding.etWeightB, binding.etWeightC,
            binding.etWeightD, binding.etWeightE, binding.etWeightF,
            binding.etWeightG, binding.etWeightH, binding.etWeightI
        )
        for (et in inputs) {
            et.isEnabled = unlocked
            et.alpha = if (unlocked) 1.0f else 0.6f
        }
        binding.btnSaveWeights.isEnabled = unlocked
        binding.btnToggleLock.text = if (unlocked) "🔓 鎖定編輯" else "🔒 點擊解鎖"
    }
    private fun readWeightsFromUI(): WeightConfig? {
        val inputs = listOf(
            binding.etWeightA, binding.etWeightB, binding.etWeightC,
            binding.etWeightD, binding.etWeightE, binding.etWeightF,
            binding.etWeightG, binding.etWeightH, binding.etWeightI
        )
        for (input in inputs) {
            val txt = input.text.toString().trim()
            if (txt.isEmpty()) {
                input.error = "不得為空"
                return null
            }
            val v = txt.toIntOrNull()
            if (v == null || v !in 0..1000) {
                input.error = "範圍限 0~1000"
                return null
            }
        }
        val config = WeightConfig(
            wA = binding.etWeightA.text.toString().trim().toInt(),
            wB = binding.etWeightB.text.toString().trim().toInt(),
            wC = binding.etWeightC.text.toString().trim().toInt(),
            wD = binding.etWeightD.text.toString().trim().toInt(),
            wE = binding.etWeightE.text.toString().trim().toInt(),
            wF = binding.etWeightF.text.toString().trim().toInt(),
            wG = binding.etWeightG.text.toString().trim().toInt(),
            wH = binding.etWeightH.text.toString().trim().toInt(),
            wI = binding.etWeightI.text.toString().trim().toInt(),
            mode = "CUSTOM"
        )
        if (config.totalWeight() <= 0) {
            Toast.makeText(this, "權重總和必須大於 0", Toast.LENGTH_SHORT).show()
            return null
        }
        return config
    }
    private fun applyAndSaveWeights(newConfig: WeightConfig, reason: String): Boolean {
        if (!newConfig.isValid()) {
            Toast.makeText(this, "權重驗證失敗：各因子需介於 0~1000 且總和大於 0", Toast.LENGTH_SHORT).show()
            return false
        }
        val configToSave = newConfig.copy(
            version = currentWeights.version + 1,
            updatedAt = System.currentTimeMillis()
        )
        val isSaved = weightManager.saveWeights(configToSave)
        if (isSaved) {
            currentWeights = configToSave
            populateWeightsToUI(configToSave)
            setUiEditingUnlocked(false)
            Toast.makeText(this, reason + " 套用並儲存成功！", Toast.LENGTH_SHORT).show()
            recomputeFromLocalCache()
            return true
        } else {
            Toast.makeText(this, reason + " 儲存失敗，請檢查儲存空間", Toast.LENGTH_SHORT).show()
            return false
        }
    }
    private fun initCountdown() {
        countdownManager = BingoCountdownManager(
            onTick = { remMin, remSec, drawLabel ->
                binding.tvCountdown.text = "距下期開獎 (" + drawLabel + ") : " + String.format(Locale.TAIWAN, "%02d 分 %02d 秒", remMin, remSec)
            },
            onDrawTimeReached = {
                Toast.makeText(this, "開獎時刻已到，自動同步最新開獎號碼...", Toast.LENGTH_SHORT).show()
                startLiveDrawRefreshPolling()
            }
        )
    }
    override fun onResume() {
        super.onResume()
        if (!startupFailed && ::countdownManager.isInitialized) {
            countdownManager.start(lifecycleScope)
        }
    }
    override fun onPause() {
        if (::countdownManager.isInitialized) {
            countdownManager.stop()
        }
        super.onPause()
    }
    override fun onDestroy() {
        super.onDestroy()
        analysisJob?.cancel()
        optimizationJob?.cancel()
        backfillJob?.cancel()
        liveDrawPollingJob?.cancel()
    }
    private fun initListeners() {
        binding.btnToggleLock.setOnClickListener {
            val nextState = !isUiEditingUnlocked
            setUiEditingUnlocked(nextState)
            val msg = if (nextState) "已解鎖，現在可修改九因子數字" else "已鎖定，防止滑動螢幕誤觸"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        binding.btnSaveWeights.setOnClickListener {
            val uiConfig = readWeightsFromUI()
            if (uiConfig != null) {
                applyAndSaveWeights(uiConfig, "手動自訂權重")
            }
        }
        binding.btnResetWeights.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("恢復預設權重")
                .setMessage("確定要還原九因子為系統預設值 (總計 100) 嗎？")
                .setPositiveButton("還原") { _, _ ->
                    applyAndSaveWeights(WeightConfig.default(), "恢復預設權重")
                }
                .setNegativeButton("取消", null)
                .show()
        }
        binding.btnExportWeights.setOnClickListener {
            val code = weightManager.exportWeights()
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("BingoWeights", code))
            Toast.makeText(this, "權重代碼已複製到剪貼簿！", Toast.LENGTH_SHORT).show()
        }
        binding.btnImportWeights.setOnClickListener {
            val et = EditText(this).apply { hint = "在此貼上 Base64 權重代碼" }
            AlertDialog.Builder(this)
                .setTitle("匯入權重代碼")
                .setView(et)
                .setPositiveButton("匯入") { _, _ ->
                    val text = et.text.toString().trim()
                    val res = weightManager.importWeights(text)
                    if (res.isSuccess) {
                        applyAndSaveWeights(res.getOrThrow(), "匯入權重")
                    } else {
                        Toast.makeText(this, "匯入失敗: " + (res.exceptionOrNull()?.message ?: "未知錯誤"), Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
        binding.btnCompareWeights.setOnClickListener {
            val enteredWeights = readWeightsFromUI()
            if (enteredWeights == null) {
                Toast.makeText(this, "請先確認九因子權重皆為有效數字", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (optimizationJob?.isActive == true) {
                Toast.makeText(this, "目前已有測算工作進行中，請稍候", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val currentCandidate = enteredWeights.copy(mode = "COMPARE_ONLY")
            val candidates = listOf(
                WeightComparisonEngine.Candidate("系統預設", WeightConfig.default()),
                WeightComparisonEngine.Candidate("目前輸入權重", currentCandidate),
                WeightComparisonEngine.Candidate("九因子等權重", WeightConfig(1,1,1,1,1,1,1,1,1,mode = "EQUAL_COMPARE"))
            )
            incrementTask()
            optimizationJob = lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val dao = BingoDatabase.getInstance(applicationContext).bingoDao()
                    val history = dao.getRecentDraws(ANALYSIS_WINDOW_LIMIT)
                    val report = WeightComparisonEngine.compare(history, candidates, 50)
                    withContext(Dispatchers.Main) {
                        decrementTask()
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("📊 權重命中率比較")
                            .setMessage(report.toDisplayText())
                            .setPositiveButton("了解", null)
                            .show()
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    withContext(Dispatchers.Main) {
                        decrementTask()
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("權重比較未完成")
                            .setMessage(e.message ?: "資料不足或回測資料格式錯誤")
                            .setPositiveButton("了解", null)
                            .show()
                    }
                }
            }
        }
        binding.btnOptimizeWeights.setOnClickListener {
            if (optimizationJob?.isActive == true) {
                Toast.makeText(this, "最佳化測算已在背景進行中，請稍候...", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val baseConfigSnapshot = currentWeights.copy()
            incrementTask()
            Toast.makeText(this, "啟動歷史前向尋優測算...", Toast.LENGTH_SHORT).show()
            optimizationJob = lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val dao = BingoDatabase.getInstance(applicationContext).bingoDao()
                    val history = dao.getRecentDraws(ANALYSIS_WINDOW_LIMIT)
                    val optResult = weightManager.optimizeFromHistory(history, baseConfigSnapshot)
                    withContext(Dispatchers.Main) {
                        decrementTask()
                        if (optResult.totalTestPeriods <= 0) {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("樣本數不足")
                                .setMessage("目前僅有 " + history.size + " 期真實開獎資料，至少需要 " + WeightManager.MIN_DRAWS_FOR_OPTIMIZATION + " 期才能執行嚴謹的前向尋優，請先連線同步最新資料。")
                                .setPositiveButton("了解", null)
                                .show()
                        } else {
                            showOptimizationDialog(optResult)
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    withContext(Dispatchers.Main) {
                        decrementTask()
                        Toast.makeText(this@MainActivity, "最佳化測算失敗: " + (e.message ?: "未知錯誤"), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        binding.btnRefreshAll.setOnClickListener {
            loadDataAndAnalyze()
        }
        binding.btnExportAudit.setOnClickListener {
            val store = PredictionAuditStore(applicationContext)
            val journal = store.exportJsonLines()
            if (journal.isBlank()) {
                Toast.makeText(this, "目前尚無預測紀錄可匯出", Toast.LENGTH_SHORT).show()
            } else {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("BingoPredictionAudit", journal))
                Toast.makeText(this, "已複製完整稽核紀錄；請貼到文字檔另存備份", Toast.LENGTH_LONG).show()
            }
        }
        binding.btnCopyTop.setOnClickListener {
            currentRecommendation?.let { rec ->
                val text = buildString {
                    appendLine("【台彩賓果 9 因子命中推薦 (v3.3.7)】")
                    val cutoff = rec.lastDrawNo
                    val target = cutoff.toLongOrNull()?.plus(1L)?.toString() ?: "未知"
                    appendLine("預測目標期：" + target + " 期")
                    appendLine("參考截止期：" + cutoff + " 期")
                    appendLine("🔥 Top 3 核心: " + rec.top3.joinToString(", ") { String.format(Locale.TAIWAN, "%02d", it) })
                    appendLine("⚡ Top 10 黃金: " + rec.top10.joinToString(", ") { String.format(Locale.TAIWAN, "%02d", it) })
                    appendLine("📋 Top 20 對標: " + rec.top20.joinToString(", ") { String.format(Locale.TAIWAN, "%02d", it) })
                    appendLine("近30期歷史回溯平均（非未來保證）: Top3[" + String.format(Locale.TAIWAN, "%.2f", rec.avgHitRate30.top3Avg) + "/0.75] Top10[" + String.format(Locale.TAIWAN, "%.2f", rec.avgHitRate30.top10Avg) + "/2.50] Top20[" + String.format(Locale.TAIWAN, "%.2f", rec.avgHitRate30.top20Avg) + "/5.00]")
                    appendLine("近" + rec.avgHitRate200.periods + "期歷史回溯平均: Top3[" + String.format(Locale.TAIWAN, "%.2f", rec.avgHitRate200.top3Avg) + "/0.75] Top10[" + String.format(Locale.TAIWAN, "%.2f", rec.avgHitRate200.top10Avg) + "/2.50] Top20[" + String.format(Locale.TAIWAN, "%.2f", rec.avgHitRate200.top20Avg) + "/5.00]；尚未證實預測優勢")
                    rec.auditTop20?.let { audit ->
                        append("Top20 區塊 Bootstrap 95% CI: [" + String.format(Locale.TAIWAN, "%.3f", audit.meanCiLow) +
                            ", " + String.format(Locale.TAIWAN, "%.3f", audit.meanCiHigh) + "]")
                    }
                }
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("BingoTopNumbers", text))
                Toast.makeText(this, "已複製號碼到剪貼簿！", Toast.LENGTH_SHORT).show()
            } ?: Toast.makeText(this, "運算中，請稍候...", Toast.LENGTH_SHORT).show()
        }
    }
    private fun showOptimizationDialog(res: OptimizationResult) {
        val msg = buildString {
            appendLine("【Nested Walk-forward 外層盲測】")
            appendLine("外層區段：${res.nestedFolds} 段 × 40 期｜總計 ${res.totalTestPeriods} 期")
            appendLine("內層驗證：每段 3 × 20 期；每個驗證區段至少保留 100 期更舊訓練資料")
            appendLine("Top3 勝出區段：${res.winningFolds}/${res.nestedFolds}")
            appendLine("Top3 配對平均增益：${String.format(Locale.TAIWAN, "%.3f", res.pairedTop3Gain)} 顆/期")
            appendLine("Top3 配對區塊 Bootstrap 95% CI：[${String.format(Locale.TAIWAN, "%.3f", res.pairedTop3CiLow)}, ${String.format(Locale.TAIWAN, "%.3f", res.pairedTop3CiHigh)}]")
            appendLine("各外層區段 Top3 增益：${res.outerFoldTop3Gains.joinToString(", ") { String.format(Locale.TAIWAN, "%+.3f", it) }}")
            appendLine()
            appendLine("【基準權重外層平均】Top3/5/10/20：${String.format(Locale.TAIWAN, "%.2f / %.2f / %.2f / %.2f", res.originalTop3Hit, res.originalTop5Hit, res.originalTop10Hit, res.originalTop20Hit)}")
            appendLine("【候選流程外層平均】Top3/5/10/20：${String.format(Locale.TAIWAN, "%.2f / %.2f / %.2f / %.2f", res.bestTop3Hit, res.bestTop5Hit, res.bestTop10Hit, res.bestTop20Hit)}")
            appendLine("隨機基準：Top3 0.75｜Top5 1.25｜Top10 2.50｜Top20 5.00")
            appendLine()
            appendLine("【升級審核】")
            appendLine(res.promotionReason)
            if (res.promotionApproved) {
                appendLine()
                append("建議權重：A:${res.bestWeights.wA} B:${res.bestWeights.wB} C:${res.bestWeights.wC} D:${res.bestWeights.wD} E:${res.bestWeights.wE} F:${res.bestWeights.wF} G:${res.bestWeights.wG} H:${res.bestWeights.wH} I:${res.bestWeights.wI}")
            } else {
                appendLine()
                append("目前維持基準權重，不會套用未通過的候選權重。")
            }
        }
        AlertDialog.Builder(this)
            .setTitle(if (res.promotionApproved) "🤖 Nested Walk-forward 通過" else "🔒 Nested Walk-forward 未通過")
            .setMessage(msg)
            .setPositiveButton(if (res.promotionApproved) "套用通過審核的權重" else "維持目前權重") { _, _ ->
                if (!res.promotionApproved) return@setPositiveButton
                if (currentWeights.version != res.baseConfigVersion || currentWeights.updatedAt != res.baseConfigUpdatedAt) {
                    AlertDialog.Builder(this)
                        .setTitle("權重版本衝突警告")
                        .setMessage("測算期間權重已變更（目前 v${currentWeights.version}），為避免覆蓋新設定，請重新執行測算。")
                        .setPositiveButton("了解", null)
                        .show()
                } else {
                    applyAndSaveWeights(res.bestWeights, "Nested Walk-forward 通過審核的權重")
                }
            }
            .setNegativeButton("關閉", null)
            .show()
    }
    private fun recomputeFromLocalCache(
        freshStatus: BingoDataFetcher.Status? = null,
        freshSummary: String? = null
    ) {
        analysisJob?.cancel()
        val weightSnapshot = currentWeights.copy()
        incrementTask()
        analysisJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val dao = BingoDatabase.getInstance(applicationContext).bingoDao()
                val analysisDraws = dao.getRecentDraws(ANALYSIS_WINDOW_LIMIT)
                val totalStoredCount = dao.getDrawCount()
                // Cached history is not fresh cross-source evidence; settlement is allowed
                // only in the successful network-sync path below.
                if (analysisDraws.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        decrementTask()
                        loadDataAndAnalyze()
                    }
                    return@launch
                }
                val scores = BingoAnalyzerEngine.computeScores(analysisDraws, weightSnapshot)
                val recommendation = RecommendationEngine.generate(scores, analysisDraws, weightSnapshot)
                withContext(Dispatchers.Main) {
                    decrementTask()
                    val displayStatus = freshStatus ?: BingoDataFetcher.Status.RED
                    val displaySummary = freshSummary
                        ?: "本機快取：本次未重新核實；上次來源狀態如下：\n" + lastSourceSummary
                    updateAnalysisUI(scores, recommendation, analysisDraws.size, totalStoredCount, displayStatus, null, displaySummary)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                withContext(Dispatchers.Main) {
                    decrementTask()
                    Toast.makeText(this@MainActivity, "計算錯誤: " + (e.message ?: "未知錯誤"), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    /**
     * Historical catch-up runs only after the latest-draw result is already visible.
     * This keeps first paint/live refresh independent from multi-day history requests.
     */
    private fun startBackgroundBackfillIfNeeded() {
        if (backfillJob?.isActive == true) return
        backfillJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val dao = BingoDatabase.getInstance(applicationContext).bingoDao()
                if (dao.getDrawCount() >= BACKFILL_THRESHOLD) return@launch
                val result = BingoDataFetcher().fetchAndVerify(fullBackfill = true)
                if (result.status == BingoDataFetcher.Status.GREEN && result.draws.isNotEmpty()) {
                    dao.insertDraws(result.draws)
                    dao.pruneOldDraws(DB_RETENTION_CAP)
                    val verifiedForSettlement = result.draws.filter { it.drawNo in result.verifiedDrawNos }
                    val settledCount = PredictionAuditStore(applicationContext).settleAvailable(verifiedForSettlement)
                    if (settledCount > 0) android.util.Log.i("BingoAudit", "Backfill settled $settledCount verified prediction(s)")
                    withContext(Dispatchers.Main) {
                        lastNetworkStatus = result.status
                        lastSourceSummary = result.sourceSummary
                        recomputeFromLocalCache(result.status, result.sourceSummary)
                    }
                } else if (result.status == BingoDataFetcher.Status.YELLOW) {
                    android.util.Log.w("BingoBackfill", "Skipped unverified history write; waiting for both trusted sources")
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                android.util.Log.w("BingoBackfill", "Background history catch-up failed", e)
            }
        }
    }

    /**
     * A draw may be published shortly after its scheduled five-minute boundary.
     * Retry verified foreground sync for a bounded period; only GREEN results
     * from both trusted sources can advance the displayed latest period.
     */
    private fun startLiveDrawRefreshPolling() {
        liveDrawPollingJob?.cancel()
        val baselinePeriod = currentRecommendation?.lastDrawNo?.toLongOrNull()
        liveDrawPollingJob = lifecycleScope.launch {
            // Check more frequently after each 5-minute draw boundary.
            // Each request is independently bounded by the fetcher's short timeouts.
            repeat(12) { attempt ->
                if (attempt > 0) delay(5_000L)
                if (isFinishing || isDestroyed) return@launch

                loadDataAndAnalyze()
                analysisJob?.join()

                val latestPeriod = currentRecommendation?.lastDrawNo?.toLongOrNull()
                val advancedAndVerified = lastNetworkStatus == BingoDataFetcher.Status.GREEN &&
                    latestPeriod != null &&
                    (baselinePeriod == null || latestPeriod > baselinePeriod)
                if (advancedAndVerified) {
                    android.util.Log.i(
                        "BingoLiveSync",
                        "New draw " + latestPeriod + " verified after " + (attempt + 1) + " refresh attempt(s)"
                    )
                    return@launch
                }
            }
            android.util.Log.w(
                "BingoLiveSync",
                "Draw not yet advanced to a verified period after 12 bounded refresh attempts"
            )
        }
    }

    private fun loadDataAndAnalyze() {
        analysisJob?.cancel()
        val weightSnapshot = currentWeights.copy()
        incrementTask()
        binding.tvDrawStatus.text = "正在同步真實開獎資料..."
        analysisJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val dao = BingoDatabase.getInstance(applicationContext).bingoDao()
                // Populate a validated 30-draw local starter cache before the network call.
                // This enables immediate offline analysis without marking the cache as verified.
                val seededCount = BootstrapDrawSeeder.seedIfNeeded(applicationContext, dao)
                if (seededCount > 0) dao.pruneOldDraws(DB_RETENTION_CAP)
                val fetcher = BingoDataFetcher()
                // Keep the foreground refresh focused on the newest draw.
                // Historical backfill must not delay the live-result path.
                var networkStatus = BingoDataFetcher.Status.RED
                var syncErrorMsg: String? = null
                var sourceSummary = "資料來源：尚未取得"
                var provisionalOfficialDraws = emptyList<com.bingoq.analyzer.model.BingoDraw>()
                try {
                    val result = fetcher.fetchAndVerify(fullBackfill = false) { officialRows, officialMs ->
                        // Render the official API candidate as soon as it arrives.
                        // This is deliberately a provisional preview: no Room write,
                        // prediction settlement, or audit record occurs in this callback.
                        val cachedForPreview = dao.getRecentDraws(ANALYSIS_WINDOW_LIMIT)
                        val previewDraws = (officialRows + cachedForPreview)
                            .distinctBy { it.drawNo }
                            .sortedByDescending { it.drawNo.toLongOrNull() ?: 0L }
                            .take(ANALYSIS_WINDOW_LIMIT)
                        if (previewDraws.isNotEmpty()) {
                            val previewScores = BingoAnalyzerEngine.computeScores(previewDraws, weightSnapshot)
                            val previewRecommendation = RecommendationEngine.generate(previewScores, previewDraws, weightSnapshot)
                            val previewSummary = "台彩官方 API：官方速報（未經第二來源核對；耗時 " + officialMs + "ms）" +
                                "\n賓果歷史查詢：核對中；速報僅供暫估，不寫入正式歷史、不結算"
                            val storedCount = dao.getDrawCount()
                            withContext(Dispatchers.Main) {
                                lastNetworkStatus = BingoDataFetcher.Status.YELLOW
                                lastSourceSummary = previewSummary
                                updateAnalysisUI(
                                    previewScores,
                                    previewRecommendation,
                                    previewDraws.size,
                                    storedCount,
                                    BingoDataFetcher.Status.YELLOW,
                                    "官方速報已先行顯示；第二來源核對中，尚未正式入庫或結算",
                                    previewSummary,
                                    allowAuditRecord = false
                                )
                            }
                        }
                    }
                    networkStatus = result.status
                    sourceSummary = result.sourceSummary
                    if (result.status == BingoDataFetcher.Status.GREEN && result.draws.isNotEmpty()) {
                        dao.insertDraws(result.draws)
                        dao.pruneOldDraws(DB_RETENTION_CAP)
                        val verifiedForSettlement = result.draws.filter { it.drawNo in result.verifiedDrawNos }
                        val settledCount = PredictionAuditStore(applicationContext).settleAvailable(verifiedForSettlement)
                        if (settledCount > 0) android.util.Log.i("BingoAudit", "Sync settled $settledCount verified prediction(s)")
                    } else if (result.status == BingoDataFetcher.Status.YELLOW) {
                        // A well-formed newest result from the official API may be shown
                        // provisionally while the secondary history site is behind.
                        // It is never persisted, settled, or entered into the audit ledger
                        // until independent-source verification returns GREEN.
                        val officialLine = result.sourceSummary.lineSequence().firstOrNull().orEmpty()
                        if (officialLine.startsWith("台彩官方 API：") && officialLine.contains("：一致（")) {
                            provisionalOfficialDraws = result.draws
                            sourceSummary += "\n速報暫用：台彩官方 API 有新期資料，但尚未取得雙源核對；不寫入正式歷史、不結算、不建立預測稽核紀錄"
                        }
                        syncErrorMsg = if (provisionalOfficialDraws.isNotEmpty()) {
                            "已顯示官方單源速報；待第二來源核對後才正式入庫及結算"
                        } else {
                            "資料尚未通過雙來源核實；本次不寫入正式歷史或預測稽核，暫時沿用本機資料"
                        }
                    } else {
                        syncErrorMsg = "無法連線或資料來源衝突 (RED 燈號，已拒絕寫入)"
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    networkStatus = BingoDataFetcher.Status.RED
                    syncErrorMsg = "網路同步異常，改用本機真實快取資料"
                    sourceSummary = "資料來源：連線失敗；目前僅使用本機快取，不代表最新資料已核實"
                }
                lastNetworkStatus = networkStatus
                lastSourceSummary = sourceSummary
                val cachedDraws = dao.getRecentDraws(ANALYSIS_WINDOW_LIMIT)
                val analysisDraws = if (provisionalOfficialDraws.isNotEmpty()) {
                    // Prefer the official candidate for a duplicate period, but keep
                    // the provisional merge in memory only; Room remains unchanged.
                    (provisionalOfficialDraws + cachedDraws)
                        .distinctBy { it.drawNo }
                        .sortedByDescending { it.drawNo.toLongOrNull() ?: 0L }
                        .take(ANALYSIS_WINDOW_LIMIT)
                } else {
                    cachedDraws
                }
                val totalStoredCount = dao.getDrawCount()
                if (analysisDraws.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        decrementTask()
                        binding.tvDrawStatus.text = "無真實開獎資料，請保持網路連線後點擊刷新"
                        binding.tvSourceSummary.text = sourceSummary
                        binding.tvPredictionPeriod.text = "預測目標期：尚無可核實資料"
                        binding.tvSecurityBadge.text = "✕ 無資料"
                        binding.tvSecurityBadge.setTextColor(Color.parseColor("#FF4D4F"))
                        binding.tvTop3.text = "🔥 Top 3 核心: 等待同步真實開獎..."
                        binding.tvTop10.text = "⚡ Top 10 黃金: 等待同步真實開獎..."
                        binding.tvTop20.text = "📋 Top 20 對標: 等待同步真實開獎..."
                        // If the fast latest endpoint is unavailable on first launch,
                        // still attempt historical recovery without blocking the UI.
                        startBackgroundBackfillIfNeeded()
                        Toast.makeText(this@MainActivity, syncErrorMsg ?: "請確認手機網路已開啟", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }
                val scores = BingoAnalyzerEngine.computeScores(analysisDraws, weightSnapshot)
                val recommendation = RecommendationEngine.generate(scores, analysisDraws, weightSnapshot)
                withContext(Dispatchers.Main) {
                    decrementTask()
                    updateAnalysisUI(scores, recommendation, analysisDraws.size, totalStoredCount, networkStatus, syncErrorMsg, sourceSummary, allowAuditRecord = networkStatus == BingoDataFetcher.Status.GREEN)
                    if (totalStoredCount < BACKFILL_THRESHOLD) {
                        startBackgroundBackfillIfNeeded()
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                withContext(Dispatchers.Main) {
                    decrementTask()
                    Toast.makeText(this@MainActivity, "分析失敗: " + (e.message ?: "未知錯誤"), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    private fun updateAnalysisUI(
        scores: Map<Int, Double>,
        recommendation: HitRateRecommendation,
        windowSize: Int,
        totalStoredCount: Int,
        networkStatus: BingoDataFetcher.Status,
        syncErrorMsg: String?,
        sourceSummary: String,
        allowAuditRecord: Boolean = false
    ) {
        currentRecommendation = recommendation
        // Lock exactly one immutable prediction for the next sequential period.
        // Refreshes or later weight edits cannot overwrite an existing target period.
        val cutoff = recommendation.lastDrawNo
        val target = cutoff.toLongOrNull()?.plus(1L)?.toString()
        binding.tvPredictionPeriod.text = if (target != null) {
            val prefix = if (networkStatus == BingoDataFetcher.Status.GREEN) "預測目標期：" else "暫估目標期："
            prefix + target + " 期｜參考截止：" + cutoff + " 期" +
                if (networkStatus == BingoDataFetcher.Status.GREEN) "" else "（資料未雙源核實，不列入正式稽核）"
        } else {
            "預測目標期：無法由最新期號推算"
        }
        binding.tvSourceSummary.text = sourceSummary
        if (allowAuditRecord && networkStatus == BingoDataFetcher.Status.GREEN) {
            if (target != null) {
                PredictionAuditStore(applicationContext).recordPrediction(
                    targetPeriod = target,
                    cutoffPeriod = cutoff,
                    scores = scores,
                    top3 = recommendation.top3,
                    top10 = recommendation.top10,
                    top20 = recommendation.top20,
                    weights = currentWeights.copy(),
                    historyCount = windowSize,
                    sourceStatus = networkStatus.name + " | " + sourceSummary
                )
            }
        }
        updateAuditStatus()
        binding.tvSecurityBadge.text = when (networkStatus) {
            BingoDataFetcher.Status.GREEN -> "● " + sourceSummary.lineSequence().count { it.contains("：一致") } + " 源一致"
            BingoDataFetcher.Status.YELLOW -> "▲ 尚未達雙源核實"
            BingoDataFetcher.Status.RED -> "✕ 離線/快取"
        }
        binding.tvSecurityBadge.setTextColor(
            when (networkStatus) {
                BingoDataFetcher.Status.GREEN -> Color.parseColor("#52C41A")
                BingoDataFetcher.Status.YELLOW -> Color.parseColor("#FFA940")
                BingoDataFetcher.Status.RED -> Color.parseColor("#FF4D4F")
            }
        )
        val sampleNotice = if (windowSize < RECOMMENDED_MIN_SAMPLES) " [樣本偏少]" else ""
        binding.tvDrawStatus.text = "台彩賓果分析 (窗口: " + windowSize + "/1000期" + sampleNotice + " | 循環保留: " + totalStoredCount + "/1200期)"
        if (syncErrorMsg != null) {
            Toast.makeText(this, syncErrorMsg, Toast.LENGTH_SHORT).show()
        }
        val m30 = recommendation.avgHitRate30
        val m200 = recommendation.avgHitRate200
        val audit20 = recommendation.auditTop20
        val verdict = when {
            audit20 == null || audit20.periods < 100 -> "樣本不足（至少100期才作初步判讀）"
            audit20.meanCiLow > audit20.randomExpected -> "Bootstrap 95% 區間高於隨機基準；仍需獨立資料重複驗證"
            audit20.meanCiHigh < audit20.randomExpected -> "Bootstrap 95% 區間低於隨機基準"
            else -> "Bootstrap 95% 區間包含隨機基準；目前無足夠證據證明優勢"
        }
        val auditLine = if (audit20 != null) {
            "\nTop20 移動區塊 Bootstrap 95% CI: [" +
                String.format(Locale.TAIWAN, "%.3f", audit20.meanCiLow) + ", " +
                String.format(Locale.TAIWAN, "%.3f", audit20.meanCiHigh) + "]｜隨機基準 5.00"
        } else "\nTop20 統計區間：樣本不足"
        binding.tvHitRateStats.text =
            "近30期歷史回溯平均: Top3[" + String.format(Locale.TAIWAN, "%.2f", m30.top3Avg) + "/0.75] Top10[" + String.format(Locale.TAIWAN, "%.2f", m30.top10Avg) + "/2.50] Top20[" + String.format(Locale.TAIWAN, "%.2f", m30.top20Avg) + "/5.00]" +
            "\n近" + m200.periods + "期歷史回溯平均: Top3[" + String.format(Locale.TAIWAN, "%.2f", m200.top3Avg) + "/0.75] Top10[" + String.format(Locale.TAIWAN, "%.2f", m200.top10Avg) + "/2.50] Top20[" + String.format(Locale.TAIWAN, "%.2f", m200.top20Avg) + "/5.00]" +
            auditLine + "｜" + verdict +
            "\n※歷史回溯不代表未來命中；Bootstrap 區間仍受資料品質、時間相依及樣本數限制。"
        val hitDesc = if (recommendation.lastDrawHitsTop20.isNotEmpty()) {
            recommendation.lastDrawHitsTop20.joinToString(", ") { String.format(Locale.TAIWAN, "%02d", it) }
        } else "無"
        binding.tvLastHitDetail.text = "上一期歷史前向回測（非本期預測）｜第 " + recommendation.lastDrawNo + " 期 Top20: " + recommendation.lastDrawHitsTop20.size + " 顆 [" + hitDesc + "]"
        binding.tvTop3.text = "🔥 Top 3 核心: " + recommendation.top3.joinToString(" , ") { String.format(Locale.TAIWAN, "%02d", it) }
        binding.tvTop10.text = "⚡ Top 10 黃金: " + recommendation.top10.joinToString(" , ") { String.format(Locale.TAIWAN, "%02d", it) }
        binding.tvTop20.text = "📋 Top 20 對標: " + recommendation.top20.joinToString(" , ") { String.format(Locale.TAIWAN, "%02d", it) }
        renderHeatmap(scores)
    }
    private fun updateAuditStatus() {
        val result = PredictionAuditStore(applicationContext).verify()
        binding.tvAuditStatus.text = if (result.valid) {
            "驗證：通過｜" + result.message + "\n預測紀錄：" + result.predictionCount +
                " 期｜開獎結算：" + result.settlementCount +
                " 期\n原始預測一經建立即鎖定；匯出 JSONL 可留存外部證據。"
        } else {
            "⚠️ 驗證失敗：" + result.message +
                "\n已停止新增紀錄，請勿採信目前命中統計。"
        }
        binding.tvAuditStatus.setTextColor(
            if (result.valid) Color.parseColor("#52C41A") else Color.parseColor("#FF4D4F")
        )
    }

    private fun renderHeatmap(scores: Map<Int, Double>) {
        binding.gridHeatmap.removeAllViews()
        val maxScore = scores.values.maxOrNull() ?: 1.0
        val minScore = scores.values.minOrNull() ?: 0.0
        for (ballNum in 1..80) {
            val score = scores[ballNum] ?: 0.0
            val norm = if (maxScore > minScore) ((score - minScore) / (maxScore - minScore)) * 100 else 50.0
            val tv = TextView(this).apply {
                text = String.format(Locale.TAIWAN, "%02d", ballNum)
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                val params = GridLayout.LayoutParams().apply {
                    width = 0
                    height = 80
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(3, 3, 3, 3)
                }
                layoutParams = params
                setBackgroundResource(
                    when {
                        norm >= 75 -> R.drawable.bg_ball_red
                        norm >= 50 -> R.drawable.bg_ball_orange
                        norm >= 30 -> R.drawable.bg_ball_green
                        else -> R.drawable.bg_ball_blue
                    }
                )
                setOnClickListener {
                    Toast.makeText(
                        this@MainActivity,
                        "號碼: " + String.format(Locale.TAIWAN, "%02d", ballNum) + " | 得分: " + String.format(Locale.TAIWAN, "%.3f", score) + " | 歸一熱度: " + norm.toInt() + "%",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            binding.gridHeatmap.addView(tv)
        }
    }
}