package ru.boss.qgm

import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import com.google.android.material.button.MaterialButton
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var store: QuestStore
    private lateinit var engine: SoundEngine
    private lateinit var progress: ProgressStore
    private lateinit var router: AudioRouter
    private lateinit var keyMap: KeyMapStore

    /** Корневая папка (содержит подпапки-квесты). */
    private var rootDoc: DocumentFile? = null

    /** Действие, для которого сейчас ждём нажатие клавиши пульта. */
    private var captureAction: String? = null

    private var quest: Quest? = null
    private var done: MutableSet<String> = HashSet()
    private var currentTaskId: String? = null

    /** Uri активной папки квеста (ключ прогресса). */
    private var activeQuestUri: String? = null

    /** Сессия квеста: таймер + пауза. */
    private var questStarted = false
    private var paused = false
    private var stopped = false
    private var elapsedBase = 0L
    private var startAt = 0L

    /** Подпись последнего проигранного звука для дашборда. */
    private var lastPlayed: String = "—"
    private var lastIsBg = false

    // ---------- Отложенное воспроизведение ----------
    // Режим задержки: 0 (сразу), 10, 30 сек. ■ — отменить все отсчёты и поставить квест-таймер на паузу.
    // Задержка применяется ко всему, КРОМЕ фонов и блокеров (остановок).
    private var delaySeconds = 0

    private class Pending(
        val ref: AudioRef,
        val src: View?,
        var remain: Int,
        val baseText: String?
    ) {
        var cancelled = false
    }

    private val pendings = mutableListOf<Pending>()

    private fun pendingFor(ref: AudioRef, src: View?): Pending? {
        return if (src != null) pendings.firstOrNull { it.src === src }
        else pendings.firstOrNull { it.ref.file == ref.file && it.src == null }
    }

    private fun isBlocker(ref: AudioRef): Boolean {
        val task = quest?.tasks?.firstOrNull { it.id == currentTaskId } ?: return false
        return task.audio.stop.any { it.file == ref.file }
    }

    private fun setDelayMode(sec: Int) {
        delaySeconds = sec
        renderDelaySelector()
    }

    private fun renderDelaySelector() {
        val dp = resources.displayMetrics.density
        val map = mapOf(
            R.id.btnDelay0 to 0,
            R.id.btnDelay10 to 10,
            R.id.btnDelay30 to 30,
        )
        for ((id, sec) in map) {
            val b = findViewById<Button>(id)
            val sel = delaySeconds == sec
            val bg = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = 10 * dp
                setColor(Color.parseColor(if (sel) "#3A3320" else "#1F262C"))
                setStroke((if (sel) 2 else 1) * dp.toInt(),
                    Color.parseColor(if (sel) "#EED9A8" else "#3A4550"))
            }
            b.background = bg
            b.setTextColor(Color.parseColor(if (sel) "#EED9A8" else "#6E7B88"))
        }
    }

    /** ■ — остановить все отсчёты до реплики (общий таймер не трогаем — им управляют верхние кнопки). */
    private fun delayStopAll() {
        val toCancel = pendings.toList()
        toCancel.forEach { cancelPending(it) }
        Toast.makeText(this, "Отсчёты остановлены", Toast.LENGTH_SHORT).show()
    }

    private fun schedulePending(ref: AudioRef, src: View?) {
        val p = Pending(ref, src, delaySeconds, (src as? Button)?.text?.toString())
        pendings.add(p)
        renderPendingText(p)
        val r = object : Runnable {
            override fun run() {
                if (p.cancelled || pendings.none { it === p }) return
                p.remain--
                if (p.remain <= 0) {
                    pendings.remove(p)
                    restorePendingText(p)
                    playNow(p.ref)
                } else {
                    renderPendingText(p)
                    uiHandler.postDelayed(this, 1000)
                }
            }
        }
        uiHandler.postDelayed(r, 1000)
    }

    private fun renderPendingText(p: Pending) {
        val b = p.src as? Button ?: return
        val base = p.baseText ?: return
        val nl = base.indexOf('\n')
        b.text = (if (nl > 0) base.substring(0, nl) else base) + " · ${p.remain}с"
    }

    private fun restorePendingText(p: Pending) {
        val b = p.src as? Button ?: return
        p.baseText?.let { b.text = it }
    }

    private fun cancelPending(p: Pending) {
        p.cancelled = true
        pendings.remove(p)
        restorePendingText(p)
    }

    /** Отменить все отсчёты (смена сцены/экрана — чтобы не призраки). */
    private var sceneMasterTab = false

    private fun renderSceneInfoTabs() {
        val general = findViewById<LinearLayout>(R.id.sceneGeneralBox)
        val master = findViewById<TextView>(R.id.tvSceneMaster)
        val bGen = findViewById<Button>(R.id.btnTabGeneral)
        val bMst = findViewById<Button>(R.id.btnTabMaster)
        if (sceneMasterTab) {
            general.visibility = View.GONE
            master.visibility = View.VISIBLE
            bGen.background = getDrawable(R.drawable.bg_card_dark)
            bGen.setTextColor(Color.parseColor("#6E7B88"))
            bMst.background = getDrawable(R.drawable.bg_btn_amber)
            bMst.setTextColor(Color.parseColor("#1A1408"))
        } else {
            general.visibility = View.VISIBLE
            master.visibility = View.GONE
            bGen.background = getDrawable(R.drawable.bg_btn_amber)
            bGen.setTextColor(Color.parseColor("#1A1408"))
            bMst.background = getDrawable(R.drawable.bg_card_dark)
            bMst.setTextColor(Color.parseColor("#6E7B88"))
        }
    }

    private fun cancelAllPendings() {
        pendings.toList().forEach { cancelPending(it) }
    }

    /** Декодирование обложек в фоне (openInputStream+decode на UI-потоке давали залипания экрана). */
    private val coverExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private fun loadCoverAsync(uri: Uri?, into: ImageView, fallback: TextView) {
        if (uri == null) return
        val tag = uri.toString()
        into.tag = tag
        coverExecutor.execute {
            val bmp = try {
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            } catch (e: Exception) { null }
            runOnUiThread {
                if (bmp != null && into.tag == tag) {
                    into.setImageBitmap(bmp)
                    into.visibility = View.VISIBLE
                    fallback.visibility = View.GONE
                }
            }
        }
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private var lastTickAt = 0L
    private val tickRunnable = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val gap = if (lastTickAt == 0L) 0 else now - lastTickAt
            lastTickAt = now
            if (gap > 3000) Log.w("QGM", "UI froze for ${gap}ms — touch dead until resume?")
            renderTimer()
            uiHandler.postDelayed(this, 500)
        }
    }

    private lateinit var screenPicker: View
    private lateinit var screenModal: View
    private lateinit var screenApp: View
    private lateinit var screenSettings: View

    private lateinit var tabViews: Map<String, View>
    private lateinit var navButtons: Map<String, Button>

    companion object {
        private const val REQ_FOLDER = 42
        private const val REQ_ZIP = 43
        private const val PREF_LAST_FOLDER = "last_folder"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = QuestStore(this)
        engine = SoundEngine(applicationContext)
        progress = ProgressStore(this)
        router = AudioRouter(this)
        keyMap = KeyMapStore(this)

        // применить сохранённые маршруты
        engine.bgRoute = router.resolve(router.selectedSignature(true))
        engine.fxRoute = router.resolve(router.selectedSignature(false))
        // при появлении/пропаже аудиоустройств — переадресовать играющих
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        am.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
                engine.bgRoute = router.resolve(router.selectedSignature(true))
                engine.fxRoute = router.resolve(router.selectedSignature(false))
                engine.reroute()
            }
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
                engine.bgRoute = router.resolve(router.selectedSignature(true))
                engine.fxRoute = router.resolve(router.selectedSignature(false))
                engine.reroute()
            }
        }, null)

        setContentView(R.layout.activity_main)
        screenPicker = findViewById(R.id.screenPicker)
        screenModal = findViewById(R.id.screenModal)
        screenApp = findViewById(R.id.screenApp)
        screenSettings = findViewById(R.id.screenSettings)

        tabViews = mapOf(
            "info" to findViewById(R.id.tabInfo),
            "dash" to findViewById(R.id.tabDash),
            "scenes" to findViewById(R.id.tabScenes),
            "scene" to findViewById(R.id.tabScene),
        )
        navButtons = mapOf(
            "info" to findViewById(R.id.navInfo),
            "dash" to findViewById(R.id.navDash),
            "scenes" to findViewById(R.id.navScenes),
            "scene" to findViewById(R.id.navScene),
            "home" to findViewById(R.id.navHome),
        )

        findViewById<Button>(R.id.btnPickFolder).setOnClickListener { pickFolder() }
        findViewById<Button>(R.id.btnImportZip).setOnClickListener { pickZip() }
        findViewById<Button>(R.id.btnChangeFolder).setOnClickListener { engine.stopAll(); pickFolder() }
        findViewById<Button>(R.id.btnSettings).setOnClickListener { showSettings() }
        findViewById<Button>(R.id.btnSettingsBack).setOnClickListener { showApp() }
        findViewById<Button>(R.id.btnModalBack).setOnClickListener { hideModal() }
        findViewById<Button>(R.id.btnStartQuest).setOnClickListener { startQuest() }

        findViewById<Button>(R.id.btnPause).setOnClickListener { togglePause() }
        findViewById<Button>(R.id.btnStop).setOnClickListener { stopQuest() }
        findViewById<Button>(R.id.btnRestart).setOnClickListener { restartQuest() }

        findViewById<Button>(R.id.btnSceneIntro).setOnClickListener { playIntro(findViewById(R.id.btnSceneIntro)) }
        findViewById<Button>(R.id.btnTabGeneral).setOnClickListener { sceneMasterTab = false; renderSceneInfoTabs() }
        findViewById<Button>(R.id.btnTabMaster).setOnClickListener { sceneMasterTab = true; renderSceneInfoTabs() }
        findViewById<Button>(R.id.btnDelay0).setOnClickListener { setDelayMode(0) }
        findViewById<Button>(R.id.btnDelay10).setOnClickListener { setDelayMode(10) }
        findViewById<Button>(R.id.btnDelay30).setOnClickListener { setDelayMode(30) }
        findViewById<Button>(R.id.btnDelayStop).setOnClickListener { delayStopAll() }
        findViewById<Button>(R.id.btnSceneOk).setOnClickListener { onSceneResult(success = true) }
        findViewById<Button>(R.id.btnSceneFail).setOnClickListener { onSceneResult(success = false) }
        findViewById<Button>(R.id.btnSceneBack).setOnClickListener { showTab("scenes") }
        findViewById<Button>(R.id.btnDashBack).setOnClickListener { showTab("scenes") }
        findViewById<Button>(R.id.btnDashBgStop).setOnClickListener { engine.stopBg(); renderDash() }

        navButtons.forEach { (id, btn) ->
            btn.setOnClickListener {
                if (id == "home") showScreen(screenPicker) else showTab(id)
            }
        }

        showScreen(screenPicker)
        restoreLastFolder()
        uiHandler.post(tickRunnable)
    }

    // ---------- Пульт (BT-клавиатура) ----------

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action != android.view.KeyEvent.ACTION_DOWN || event.repeatCount > 0) {
            return if (captureAction != null) true else super.dispatchKeyEvent(event)
        }
        val action = captureAction
        if (action != null) {
            keyMap.bind(action, event.keyCode)
            captureAction = null
            findViewById<TextView>(R.id.tvCaptureHint).visibility = View.GONE
            renderKeys()
            Toast.makeText(this, "Привязано: ${keyMap.keyName(event.keyCode)}", Toast.LENGTH_SHORT).show()
            return true
        }
        // вне режима захвата: привязанные клавиши управляют сценой
        val mapped = keyMap.actionFor(event.keyCode)
        if (mapped != null && screenApp.visibility == View.VISIBLE && currentTaskId != null) {
            executeKeyAction(mapped)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun keyActionLabel(action: String): String = when (action) {
        KeyMapStore.HINT1 -> "Подсказка 1"; KeyMapStore.HINT2 -> "Подсказка 2"; KeyMapStore.HINT3 -> "Подсказка 3"
        KeyMapStore.STOP1 -> "Стоп 1"; KeyMapStore.STOP2 -> "Стоп 2"; KeyMapStore.STOP3 -> "Стоп 3"
        KeyMapStore.SUCCESS -> "Позитивное завершение"
        KeyMapStore.FAIL -> "Негативное завершение"
        else -> action
    }

    private fun executeKeyAction(action: String) {
        val audio = quest?.tasks?.firstOrNull { it.id == currentTaskId }?.audio ?: return
        val ref = when (action) {
            KeyMapStore.HINT1 -> audio.hints.getOrNull(0)
            KeyMapStore.HINT2 -> audio.hints.getOrNull(1)
            KeyMapStore.HINT3 -> audio.hints.getOrNull(2)
            KeyMapStore.STOP1 -> audio.stop.getOrNull(0)
            KeyMapStore.STOP2 -> audio.stop.getOrNull(1)
            KeyMapStore.STOP3 -> audio.stop.getOrNull(2)
            KeyMapStore.SUCCESS -> audio.success
            KeyMapStore.FAIL -> audio.fail
            else -> null
        } ?: return
        playFx(ref, null)
    }

    private fun renderKeys() {
        val group = findViewById<LinearLayout>(R.id.groupKeys)
        group.removeAllViews()
        val bound = keyMap.all()
        for (action in KeyMapStore.ACTIONS) {
            val row = Button(this)
            val key = bound.entries.firstOrNull { it.value == action }?.key
            row.text = keyActionLabel(action) + if (key != null) "  ·  ${keyMap.keyName(key)}" else "  ·  —"
            styleDeviceRow(row)
            row.setOnClickListener {
                captureAction = action
                val hint = findViewById<TextView>(R.id.tvCaptureHint)
                hint.text = "Нажмите кнопку на пульте для «${keyActionLabel(action)}»…"
                hint.visibility = View.VISIBLE
            }
            row.setOnLongClickListener {
                keyMap.clearFor(action)
                renderKeys()
                Toast.makeText(this, "Привязка сброшена", Toast.LENGTH_SHORT).show()
                true
            }
            group.addView(row)
        }
    }

    private fun styleDeviceRow(row: Button) {
        row.isAllCaps = false
        row.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        row.background = this.getDrawable(R.drawable.rail_btn)
        row.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#171C21"))
        row.setTextColor(Color.parseColor("#C4CDD6"))
        val dp = resources.displayMetrics.density
        row.setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(tickRunnable)
        engine.release()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            screenSettings.visibility == View.VISIBLE -> showApp()
            screenModal.visibility == View.VISIBLE -> hideModal()
            screenApp.visibility == View.VISIBLE -> {} // в квесте назад не выходим
            else -> super.onBackPressed()
        }
    }

    // ---------- Экраны ----------

    private fun showScreen(v: View) {
        listOf(screenPicker, screenModal, screenApp, screenSettings).forEach {
            it.visibility = if (it == v) View.VISIBLE else View.GONE
        }
    }

    private fun showPicker() {
        engine.stopAll()
        quest = null
        showScreen(screenPicker)
        if (rootDoc != null) renderPicker()
    }

    private fun showApp() {
        showScreen(screenApp)
        showTab(currentTaskId?.let { "scene" } ?: "scenes")
    }

    private fun showSettings() {
        showScreen(screenSettings)
        renderSettings()
        renderKeys()
    }

    private fun showTab(id: String) {
        tabViews.forEach { (tid, v) -> v.visibility = if (tid == id) View.VISIBLE else View.GONE }
        navButtons.forEach { (nid, btn) ->
            val c = Color.parseColor(if (nid == id) "#EED9A8" else "#6E7B88")
            btn.setTextColor(c)
            btn.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(c)
        }
        if (id == "dash") renderDash()
    }

    // ---------- Таймер квеста ----------

    private fun elapsedMs(): Long =
        if (!questStarted) 0
        else elapsedBase + (if (paused) 0 else System.currentTimeMillis() - startAt)

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return "%02d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
    }

    private fun renderTimer() {
        val t = fmt(elapsedMs())
        findViewById<TextView>(R.id.tvTimer).text = t
        findViewById<TextView>(R.id.tvDashTimer).text = t
    }

    private fun renderTimerState() {
        val state = when {
            !questStarted -> "ГОТОВ"
            stopped -> "ОСТАНОВЛЕН"
            paused -> "ПАУЗА"
            else -> "ИДЁТ"
        }
        val tvState = findViewById<TextView>(R.id.tvTimerState)
        tvState.text = state
        val (txt, stroke, fill) = when {
            !questStarted -> Triple("#8D99A6", "#3A4550", "#1F262C")
            stopped -> Triple("#F2A0A0", "#B3565B", "#221717")
            paused -> Triple("#E4C98A", "#8A6F3A", "#241F12")
            else -> Triple("#EED9A8", "#8A6F3A", "#241F12")
        }
        tvState.setTextColor(Color.parseColor(txt))
        val bg = tvState.background.mutate() as android.graphics.drawable.GradientDrawable
        bg.setStroke((1 * resources.displayMetrics.density).toInt(), Color.parseColor(stroke))
        bg.setColor(Color.parseColor(fill))
        val btnPause = findViewById<Button>(R.id.btnPause)
        btnPause.text = if (paused && questStarted && !stopped) "▶  Дальше" else "⏸  Пауза"
        btnPause.isEnabled = questStarted && !stopped
        btnPause.alpha = if (questStarted && !stopped) 1f else 0.4f
    }

    private fun startQuest() {
        questStarted = true
        paused = false
        stopped = false
        elapsedBase = 0
        startAt = System.currentTimeMillis()
        currentTaskId = null
        renderTimerState()
        showTab("scenes")
        Toast.makeText(this, "Квест запущен — время пошло", Toast.LENGTH_SHORT).show()
    }

    private fun togglePause() {
        if (!questStarted || stopped) return
        if (paused) {
            paused = false
            startAt = System.currentTimeMillis()
        } else {
            paused = true
            elapsedBase += System.currentTimeMillis() - startAt
        }
        renderTimerState()
    }

    /** Стоп: полностью останавливает квест (время + звук). */
    private fun stopQuest() {
        if (!questStarted) return
        if (!paused) elapsedBase += System.currentTimeMillis() - startAt
        paused = true
        stopped = true
        engine.stopAll()
        renderTimerState()
        Toast.makeText(this, "Квест остановлен", Toast.LENGTH_SHORT).show()
    }

    /** Рестарт: время в ноль, все сцены заново. */
    private fun restartQuest() {
        if (!questStarted) return
        paused = false
        stopped = false
        elapsedBase = 0
        startAt = System.currentTimeMillis()
        currentTaskId = null
        done.clear()
        saveProgress()
        engine.stopAll()
        lastPlayed = "—"
        renderScenes()
        renderTimerState()
        showTab("scenes")
        Toast.makeText(this, "Рестарт: время пошло заново, все сцены открыты", Toast.LENGTH_SHORT).show()
    }

    // ---------- Выбор папки / пикер квестов ----------

    private fun restoreLastFolder() {
        val last = getSharedPreferences("prefs", MODE_PRIVATE).getString(PREF_LAST_FOLDER, null)
        if (last != null && openRoot(Uri.parse(last))) {
            renderPicker()
        } else {
            showScreen(screenPicker)
        }
    }

    private fun pickFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, REQ_FOLDER)
    }

    private fun pickZip() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
        }
        startActivityForResult(intent, REQ_ZIP)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_FOLDER -> {
                if (resultCode != RESULT_OK) return
                val uri = data?.data ?: return
                getSharedPreferences("prefs", MODE_PRIVATE).edit()
                    .putString(PREF_LAST_FOLDER, uri.toString()).apply()
                if (openRoot(uri)) {
                    showScreen(screenPicker)
                    renderPicker()
                } else {
                    showScreen(screenPicker)
                }
            }
            REQ_ZIP -> {
                if (resultCode != RESULT_OK) return
                val uri = data?.data ?: return
                importZip(uri)
            }
        }
    }

    private fun openRoot(uri: Uri): Boolean = try {
        store.open(uri)
        rootDoc = if (uri.scheme == "file") DocumentFile.fromFile(java.io.File(uri.path ?: "/"))
        else DocumentFile.fromTreeUri(this, uri)
        true
    } catch (e: Exception) {
        false
    }

    private fun loadQuest(dir: DocumentFile) {
        engine.stopAll()
        store.openDoc(dir)
        activeQuestUri = dir.uri.toString()
        quest = store.loadQuest()
        val q = quest
        if (q == null || q.tasks.isEmpty()) {
            showScreen(screenPicker)
            findViewById<TextView>(R.id.tvPickerEmpty).visibility = View.VISIBLE
            findViewById<TextView>(R.id.tvPickerEmpty).text =
                "quest.json не читается или не содержит заданий.\nПроверьте формат (см. README)."
            return
        }
        done = progress.loadDone(activeQuestUri ?: "")
        currentTaskId = null
        questStarted = false
        paused = false
        stopped = false
        elapsedBase = 0
        lastPlayed = "—"
        showScreen(screenApp)
        findViewById<TextView>(R.id.tvHeaderTitle).text = q.title
        findViewById<TextView>(R.id.tvHeaderSub).text = "${q.tasks.size} заданий"
        renderTimer()
        renderTimerState()
        renderInfo()
        renderScenes()
        renderScene(null)
        showTab("info")
    }

    // ---------- Пикер: плитки квестов + модалка ----------

    private fun renderPicker() {
        val root = rootDoc ?: return
        val grid = findViewById<GridLayout>(R.id.gridQuests)
        grid.removeAllViews()
        val empty = findViewById<TextView>(R.id.tvPickerEmpty)
        val quests = QuestStore.questFoldersIn(root)
        empty.visibility = if (quests.isEmpty()) View.VISIBLE else View.GONE
        val gap = (resources.displayMetrics.density * 8).toInt()

        for (qf in quests) {
            val meta = store.peekMetaFor(qf) ?: Triple((qf.name ?: "квест"), null, null)
            val tile = makeTile(meta.first, store.resolveForDoc(qf, meta.second))
            tile.setOnClickListener { showModal(qf, meta.first, meta.second, meta.third) }
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = GridLayout.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(gap / 2, gap / 2, gap / 2, gap / 2)
            }
            grid.addView(tile, lp)
        }
    }

    /** Плитка-постер: картинка-обложка илиfallback-заглушка. */
    private fun makeTile(title: String, coverUri: Uri?): View {
        val dp = resources.displayMetrics.density
        val frame = FrameLayout(this)
        frame.elevation = (4 * dp).toInt().toFloat()
        val img = ImageView(this)
        img.scaleType = ImageView.ScaleType.CENTER_CROP
        val fallback = TextView(this)
        fallback.background = this.getDrawable(R.drawable.bg_poster)
        fallback.gravity = Gravity.CENTER
        fallback.text = title.trim().take(1).uppercase().ifEmpty { "◆" }
        fallback.textSize = 72f
        fallback.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        fallback.setTextColor(Color.parseColor("#8A6F3A"))

        frame.addView(fallback)
        img.visibility = View.GONE
        frame.addView(img)
        loadCoverAsync(coverUri, img, fallback)

        val lbl = TextView(this)
        lbl.text = "  $title"
        lbl.setTextColor(Color.parseColor("#E8ECF1"))
        lbl.textSize = 13f
        lbl.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        lbl.background = this.getDrawable(R.drawable.bg_btn_dark)
        lbl.setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
        val flp = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        frame.addView(lbl, flp)
        frame.minimumHeight = (150 * dp).toInt()
        return frame
    }

    private fun showModal(dir: DocumentFile, title: String, cover: String?, desc: String?) {
        pendingModalDir = dir
        findViewById<TextView>(R.id.tvModalTitle).text = title
        findViewById<TextView>(R.id.tvModalDesc).text = desc ?: "Описание не задано."

        val img = findViewById<ImageView>(R.id.ivModalPoster)
        val fb = findViewById<TextView>(R.id.tvModalPosterFallback)
        fb.text = title.trim().take(1).uppercase().ifEmpty { "◆" }
        fb.textSize = 96f
        fb.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        fb.setTextColor(Color.parseColor("#8A6F3A"))
        img.visibility = View.GONE
        fb.visibility = View.VISIBLE
        loadCoverAsync(store.resolveForDoc(dir, cover), img, fb)

        val metaRow = findViewById<LinearLayout>(R.id.rowModalMeta)
        metaRow.removeAllViews()
        metaRow.addView(chip("квест"))
        findViewById<Button>(R.id.btnModalOpen).setOnClickListener {
            hideModal()
            loadQuest(dir)
        }
        val modal = screenModal
        modal.alpha = 0f
        modal.visibility = View.VISIBLE
        modal.animate().alpha(1f).setDuration(160).start()
    }

    private fun hideModal() {
        val modal = screenModal
        modal.animate().alpha(0f).setDuration(140).withEndAction {
            modal.visibility = View.GONE
        }.start()
    }

    private var pendingModalDir: DocumentFile? = null

    private fun chip(text: String): TextView {
        val dp = resources.displayMetrics.density
        val c = TextView(this)
        c.text = text
        c.textSize = 11f
        c.setTextColor(Color.parseColor("#8D99A6"))
        c.background = this.getDrawable(R.drawable.bg_chip)
        c.setPadding((10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.marginEnd = (6 * dp).toInt()
        c.layoutParams = lp
        return c
    }

    /** Распаковать zip в новую подпапку корня; подпапка = имя zip. Распаковка — в фоне (UI-поток не занимаем). */
    private fun importZip(zipUri: Uri) {
        val root = rootDoc
        if (root == null) {
            Toast.makeText(this, "Сначала выберите папку для квестов", Toast.LENGTH_LONG).show()
            return
        }
        coverExecutor.execute {
            try {
                val count = unzipTo(coverRoot = root, zipUri = zipUri)
                runOnUiThread {
                    Toast.makeText(this, "Импортировано файлов: $count", Toast.LENGTH_SHORT).show()
                    renderPicker()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Ошибка импорта: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun unzipTo(coverRoot: DocumentFile, zipUri: Uri): Int {
        val zipName = queryDisplayName(zipUri) ?: "quest.zip"
        val base = zipName.removeSuffix(".zip").removeSuffix(".ZIP").ifBlank { "quest" }
        var dirName = base
        var n = 2
        while (coverRoot.findDir(dirName) != null) { dirName = "$base ($n)"; n++ }
        val target = coverRoot.createDirectory(dirName)
            ?: throw IllegalStateException("Не удалось создать подпапку $dirName")
        var count = 0
        val stream: InputStream = contentResolver.openInputStream(zipUri)
            ?: throw IllegalStateException("Не удалось открыть zip")
        stream.use { input ->
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) {
                        zip.closeEntry(); continue
                    }
                    val rel = sanitizeZipPath(entry.name)
                    if (rel.isEmpty()) { zip.closeEntry(); continue }
                    var dir = target
                    val parts = rel.split("/").dropLast(1)
                    for (p in parts) {
                        dir = dir.findDir(p) ?: dir.createDirectory(p) ?: break
                    }
                    val fileName = rel.substringAfterLast("/")
                    val mime = mimeFor(fileName)
                    dir.createFile(mime, fileName)?.let {
                        contentResolver.openOutputStream(it.uri)?.use { out -> zip.copyTo(out) }
                        count++
                    }
                    zip.closeEntry()
                }
            }
        }
        if (target.findFile("quest.json") != null) {
            runOnUiThread { loadQuest(target) }
        }
        return count
    }

    /** Защита от zip-slip: убираем абсолютные пути и «..». */
    private fun sanitizeZipPath(name: String): String {
        val parts = name.replace("\\\\", "/").split("/")
        val clean = parts.filter { it.isNotBlank() && it != "." && it != ".." }
        return clean.joinToString("/")
    }

    private fun mimeFor(name: String): String = when (name.substringAfterLast(".", "").lowercase()) {
        "json" -> "application/json"
        "wav" -> "audio/x-wav"
        "mp3" -> "audio/mpeg"
        "ogg" -> "audio/ogg"
        "m4a" -> "audio/mp4"
        "txt" -> "text/plain"
        else -> "application/octet-stream"
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    } catch (e: Exception) { null }

    private fun DocumentFile.findDir(name: String): DocumentFile? {
        val needle = name.lowercase()
        return listFiles().firstOrNull { it.isDirectory && it.name?.lowercase() == needle }
    }

    // ---------- ВКЛАДКА ИНФО ----------

    private fun renderInfo() {
        val q = quest ?: return
        val img = findViewById<ImageView>(R.id.ivInfoPoster)
        val fb = findViewById<TextView>(R.id.tvInfoPosterFallback)
        fb.text = (quest?.title ?: "").trim().take(1).uppercase().ifEmpty { "◆" }
        img.visibility = View.GONE
        fb.visibility = View.VISIBLE
        loadCoverAsync(q.cover?.let { store.resolve(it) }, img, fb)

        findViewById<TextView>(R.id.tvInfoTitle).text = q.title
        findViewById<TextView>(R.id.tvInfoDesc).text = q.description ?: "Описание не задано."
        findViewById<TextView>(R.id.tvInfoDesc).visibility =
            if (q.description != null) View.VISIBLE else View.GONE

        val metaRow = findViewById<LinearLayout>(R.id.rowInfoMeta)
        metaRow.removeAllViews()
        q.durationMin?.let { metaRow.addView(chip("⏱ ${it} мин")) }
        q.players?.let { metaRow.addView(chip("👥 $it")) }
        metaRow.addView(chip("${q.tasks.size} сцен"))

        // чеклист подготовки
        val prepList = findViewById<LinearLayout>(R.id.prepList)
        prepList.removeAllViews()
        findViewById<TextView>(R.id.tvPrepHeader).visibility =
            if (q.prep.isEmpty()) View.GONE else View.VISIBLE
        val checks = ArrayList<CheckBox>()
        for (item in q.prep) {
            val dp = resources.displayMetrics.density
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.background = this.getDrawable(R.drawable.bg_card)
            row.elevation = (2 * dp).toInt().toFloat()
            row.setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = (6 * dp).toInt()
            row.layoutParams = lp

            val cb = CheckBox(this)
            cb.buttonTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#C9A96A"))
            cb.scaleX = 1.2f
            cb.scaleY = 1.2f
            val cbLp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            cbLp.marginEnd = (12 * dp).toInt()
            cb.layoutParams = cbLp
            row.addView(cb)

            val textCol = LinearLayout(this)
            textCol.orientation = LinearLayout.VERTICAL
            textCol.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            val tv = TextView(this)
            tv.text = item.text
            tv.textSize = 13.5f
            tv.setTextColor(Color.parseColor("#C4CDD6"))
            textCol.addView(tv)
            item.hint?.let { hint ->
                val tvHint = TextView(this)
                tvHint.text = hint
                tvHint.textSize = 11f
                tvHint.setTextColor(Color.parseColor("#8D99A6"))
                val hp = (tv.layoutParams as? LinearLayout.LayoutParams) ?: LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                hp.topMargin = (2 * dp).toInt()
                tvHint.layoutParams = hp
                textCol.addView(tvHint)
            }
            row.addView(textCol)

            cb.setOnCheckedChangeListener { _, _ -> updateStartEnabled(checks) }
            row.setOnClickListener { cb.toggle() }
            checks.add(cb)
            prepList.addView(row)
        }
        updateStartEnabled(checks)
    }

    /** Чеклист — только для информации, старт не блокирует. */
    private fun updateStartEnabled(@Suppress("UNUSED_PARAMETER") checks: List<CheckBox>) {
        val btn = findViewById<Button>(R.id.btnStartQuest)
        btn.isEnabled = true
        btn.alpha = 1f
    }

    // ---------- ВКЛАДКА СЦЕНЫ (список) ----------

    private fun renderScenes() {
        val q = quest ?: return
        val container = findViewById<LinearLayout>(R.id.scenesContainer)
        container.removeAllViews()
        val dp = resources.displayMetrics.density

        val ordered = q.tasks.sortedBy { it.num }
        for (task in ordered) {
            val isDone = task.id in done
            val isCur = task.id == currentTaskId

            // строка сцены
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            val rlp = linearParams(); rlp.bottomMargin = (10 * dp).toInt()
            row.layoutParams = rlp

            val main = Button(this)
            main.isAllCaps = false
            main.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            main.background = this.getDrawable(when {
                isCur -> R.drawable.bg_btn_current
                isDone -> R.drawable.bg_card_dark
                else -> R.drawable.bg_btn_dark
            })
            val numStr = (if (task.num in 1..9) "0" else "") + task.num
            val suffix = if (isDone) "   ✔" else ""
            main.text = numbered(numStr, task.name + suffix)
            main.setTextColor(Color.parseColor(if (isDone) "#5E6B78" else "#D7DEE5"))
            main.setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            main.layoutParams = LinearLayout.LayoutParams(0, (46 * dp).toInt(), 1f)
            row.addView(main)

            val info = Button(this)
            info.text = "ℹ"
            info.isAllCaps = false
            info.background = this.getDrawable(R.drawable.bg_btn_neutral)
            info.setTextColor(Color.parseColor("#8D99A6"))
            info.layoutParams = LinearLayout.LayoutParams((46 * dp).toInt(), (46 * dp).toInt()).apply {
                marginStart = (8 * dp).toInt()
            }
            row.addView(info)

            val play = Button(this)
            play.text = "▶"
            play.isAllCaps = false
            play.background = this.getDrawable(R.drawable.bg_btn_neutral)
            play.setTextColor(Color.parseColor("#C9A96A"))
            play.layoutParams = LinearLayout.LayoutParams((46 * dp).toInt(), (46 * dp).toInt()).apply {
                marginStart = (6 * dp).toInt()
            }
            row.addView(play)

            // раскрывающиеся подробности (аккордеон)
            val details = LinearLayout(this)
            details.orientation = LinearLayout.VERTICAL
            details.background = this.getDrawable(R.drawable.bg_card)
            details.elevation = (3 * dp).toInt().toFloat()
            details.setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            details.visibility = View.GONE
            details.tag = "details"
            val dlp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            dlp.bottomMargin = (8 * dp).toInt()
            details.layoutParams = dlp

            val txtTv = TextView(this)
            txtTv.text = task.text
            txtTv.textSize = 14f
            txtTv.setTextColor(Color.parseColor("#B9C3CD"))
            txtTv.setLineSpacing(4f, 1f)
            details.addView(txtTv)

            task.solution?.let { sol ->
                val solTv = TextView(this)
                solTv.text = "🔑 $sol"
                solTv.textSize = 13f
                solTv.setTextColor(Color.parseColor("#D8B781"))
                solTv.setLineSpacing(3f, 1f)
                val slp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                slp.topMargin = (8 * dp).toInt()
                solTv.layoutParams = slp
                details.addView(solTv)
            }

            // аккордеон: открытие закрывает чужие
            info.setOnClickListener {
                val opening = details.visibility != View.VISIBLE
                closeAllDetails()
                if (opening) details.visibility = View.VISIBLE
            }
            play.setOnClickListener { startScene(task) }
            // тап по строке — тоже подробности
            main.setOnClickListener {
                val opening = details.visibility != View.VISIBLE
                closeAllDetails()
                if (opening) details.visibility = View.VISIBLE
            }

            container.addView(row)
            container.addView(details)
        }
        renderQuickReplies(findViewById(R.id.scenesReplies))
    }

    private fun closeAllDetails() {
        val container = findViewById<LinearLayout>(R.id.scenesContainer)
        for (i in 0 until container.childCount) {
            val v = container.getChildAt(i)
            if (v.tag == "details") v.visibility = View.GONE
        }
    }

    private fun renderQuickReplies(container: LinearLayout) {
        container.removeAllViews()
        val q = quest ?: return
        for ((i, ref) in q.audio.misc.withIndex()) {
            val b = quickReplyButton("${i + 1}", ref.label)
            b.setOnClickListener { playFx(ref, b) }
            container.addView(b, linearParams())
        }
    }

    private fun quickReplyButton(num: String, label: String): Button {
        val b = Button(this)
        b.isAllCaps = false
        b.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        b.background = this.getDrawable(R.drawable.bg_btn_dark)
        b.text = numbered(num, label)
        val dp = resources.displayMetrics.density
        b.setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
        return b
    }

    /** «1  подпись» — номер янтарным, подпись обычным цветом. */
    private fun numbered(num: String, label: String): CharSequence {
        if (num.isEmpty()) return label
        val ss = android.text.SpannableStringBuilder("$num   $label")
        ss.setSpan(android.text.style.ForegroundColorSpan(Color.parseColor("#C9A96A")), 0, num.length, android.text.SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE)
        ss.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, num.length, android.text.SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE)
        return ss
    }

    // ---------- ВКЛАДКА СЦЕНА (управление) ----------

    private fun startScene(task: Task) {
        currentTaskId = task.id
        renderScene(task)
        renderScenes()
        showTab("scene")
        // старт сцены: только фон по умолчанию; вступление — вручную кнопкой «Вступление»
        val bgKey = task.audio.defaultBg
        if (bgKey != null) {
            val ref = when (bgKey) {
                "calm" -> task.audio.bg.calm
                "tense" -> task.audio.bg.tense
                "active" -> task.audio.bg.active
                else -> null
            }
            if (ref != null) playBg(ref)
        }
    }

    private fun renderScene(task: Task?) {
        cancelAllPendings()
        renderDelaySelector()
        val q = quest
        if (task == null || q == null) {
            findViewById<TextView>(R.id.tvSceneTitle).text = "Сцена"
            findViewById<TextView>(R.id.tvSceneText).text =
                if (q == null) "" else "Выберите сцену на вкладке «Сцены» и нажмите ▶"
            findViewById<TextView>(R.id.tvSceneSolution).visibility = View.GONE
            findViewById<Button>(R.id.btnSceneIntro).visibility = View.GONE
            findViewById<TextView>(R.id.tvFreeHeader).visibility = View.GONE
            findViewById<LinearLayout>(R.id.freeContainer).visibility = View.GONE
            findViewById<LinearLayout>(R.id.stopsCol).visibility = View.GONE
            findViewById<LinearLayout>(R.id.hintsCol).visibility = View.GONE
            findViewById<LinearLayout>(R.id.bgCol).visibility = View.GONE
            findViewById<Button>(R.id.btnSceneOk).visibility = View.GONE
            findViewById<Button>(R.id.btnSceneFail).visibility = View.GONE
            return
        }
        findViewById<Button>(R.id.btnSceneIntro).visibility = View.VISIBLE
        findViewById<TextView>(R.id.tvFreeHeader).visibility = View.VISIBLE
        findViewById<LinearLayout>(R.id.freeContainer).visibility = View.VISIBLE
        findViewById<LinearLayout>(R.id.stopsCol).visibility = View.VISIBLE
        findViewById<LinearLayout>(R.id.hintsCol).visibility = View.VISIBLE
        findViewById<LinearLayout>(R.id.bgCol).visibility = View.VISIBLE
        findViewById<Button>(R.id.btnSceneOk).visibility = View.VISIBLE
        findViewById<Button>(R.id.btnSceneFail).visibility = View.VISIBLE

        val numStr = (if (task.num in 1..9) "0" else "") + task.num
        findViewById<TextView>(R.id.tvSceneTitle).text =
            "СЦЕНА $numStr · ${task.name.uppercase()}"
        findViewById<TextView>(R.id.tvSceneText).text = task.text
        val sol = findViewById<TextView>(R.id.tvSceneSolution)
        sol.text = "🔑  ${task.solution ?: ""}"
        sol.visibility = if (task.solution != null) View.VISIBLE else View.GONE

        // вкладки Общее/Мастеру — видны только если у задания есть инструкция мастеру
        sceneMasterTab = false
        val masterTv = findViewById<TextView>(R.id.tvSceneMaster)
        masterTv.text = task.master ?: ""
        findViewById<LinearLayout>(R.id.sceneInfoTabs).visibility =
            if (task.master != null) View.VISIBLE else View.GONE
        renderSceneInfoTabs()

        val intro = task.audio.intro
        findViewById<Button>(R.id.btnSceneIntro).visibility =
            if (intro != null) View.VISIBLE else View.GONE

        // свободные реплики
        val freeContainer = findViewById<LinearLayout>(R.id.freeContainer)
        freeContainer.removeAllViews()
        for ((i, ref) in task.audio.free.withIndex()) {
            val b = quickReplyButton("${i + 1}", ref.label)
            b.setOnClickListener { playFx(ref, b) }
            freeContainer.addView(b, linearParams())
        }

        // три колонки: остановки | подсказки | фон
        val stopsCol = findViewById<LinearLayout>(R.id.stopsCol)
        val hintsCol = findViewById<LinearLayout>(R.id.hintsCol)
        val bgCol = findViewById<LinearLayout>(R.id.bgCol)
        stopsCol.removeAllViews(); hintsCol.removeAllViews(); bgCol.removeAllViews()

        stopsCol.addView(colHeader("Остановки"))
        task.audio.stop.forEachIndexed { i, ref ->
            val b = pictButton("${i + 1}", "✋")
            b.setOnClickListener { playFx(ref, b) }
            stopsCol.addView(b, pictParams())
        }

        hintsCol.addView(colHeader("Подсказки"))
        task.audio.hints.forEachIndexed { i, ref ->
            val b = Button(this)
            b.isAllCaps = false
            b.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            b.background = this.getDrawable(R.drawable.bg_btn_hint)
            b.text = numbered("${i + 1}", ref.label)
            b.setTextColor(Color.parseColor("#D7DEE5"))
            val dp = resources.displayMetrics.density
            b.setPadding((10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt())
            b.setOnClickListener { playFx(ref, b) }
            b.layoutParams = linearParams()
            hintsCol.addView(b)
        }

        bgCol.addView(colHeader("Фон"))
        val bgRefs = listOf(
            R.drawable.ic_bg_calm to task.audio.bg.calm,
            R.drawable.ic_bg_tense to task.audio.bg.tense,
            R.drawable.ic_bg_active to task.audio.bg.active,
        )
        for ((iconRes, ref) in bgRefs) {
            val b = iconButton(iconRes)
            if (ref != null) {
                b.setOnClickListener { playBg(ref) }
                if (currentBgId == ref.file) {
                    b.background = this.getDrawable(R.drawable.bg_btn_current)
                    b.setTextColor(Color.parseColor("#EED9A8"))
                }
            } else b.alpha = 0.35f
            bgCol.addView(b, pictParams())
        }
        val stopBg = iconButton(R.drawable.ic_bg_stop)
        stopBg.setTextColor(Color.parseColor("#F2A0A0"))
        stopBg.setOnClickListener { engine.stopBg(); renderDash() }
        stopBg.layoutParams = pictParams()
        bgCol.addView(stopBg)
    }

    private fun playIntro(src: View? = null) {
        val audio = quest?.tasks?.firstOrNull { it.id == currentTaskId }?.audio ?: return
        val ref = audio.intro ?: return
        playFx(ref, src)
    }

    private fun colHeader(text: String): TextView {
        val dp = resources.displayMetrics.density
        val tv = TextView(this)
        tv.text = text.uppercase()
        tv.textSize = 10.5f
        tv.setTextColor(Color.parseColor("#5E6B78"))
        tv.letterSpacing = 0.1f
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = (6 * dp).toInt()
        tv.layoutParams = lp
        return tv
    }

    private var currentBgId: String? = null

    private fun iconButton(iconRes: Int): Button {
        val b = Button(this)
        b.isAllCaps = false
        b.background = this.getDrawable(R.drawable.bg_btn_dark)
        b.setTextColor(Color.parseColor("#C9A96A"))
        val dp = resources.displayMetrics.density
        b.setCompoundDrawablesWithIntrinsicBounds(0, iconRes, 0, 0)
        b.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#C9A96A"))
        b.gravity = Gravity.CENTER
        b.height = (48 * dp).toInt()
        return b
    }

    private fun pictButton(num: String, icon: String): Button {
        val b = Button(this)
        b.isAllCaps = false
        b.text = if (num.isEmpty()) icon else "$num $icon"
        b.textSize = 15f
        b.background = this.getDrawable(R.drawable.bg_btn_dark)
        b.setTextColor(Color.parseColor("#C9A96A"))
        return b
    }

    private fun pictParams(): LinearLayout.LayoutParams {
        val dp = resources.displayMetrics.density
        return LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (44 * dp).toInt()).apply {
            bottomMargin = (6 * dp).toInt()
        }
    }

    private fun onSceneResult(success: Boolean) {
        val q = quest ?: return
        val task = q.tasks.firstOrNull { it.id == currentTaskId } ?: return
        val ref = if (success) task.audio.success else task.audio.fail
        if (ref != null) playFx(ref, null)
        if (success) {
            done.add(task.id)
            saveProgress()
        }
        currentTaskId = null
        renderScenes()
        showTab("scenes")
    }

    private fun saveProgress() {
        val folder = activeQuestUri ?: return
        progress.save(folder, done)
    }

    // ---------- Дашборд ----------

    private fun renderDash() {
        val q = quest ?: return
        findViewById<TextView>(R.id.tvDashDone).text =
            "${done.size}/${q.tasks.size} заданий"
        val bgLabel = when (engine.currentBgFile) {
            null -> "—"
            else -> bgLabelFor(engine.currentBgFile!!)
        }
        findViewById<TextView>(R.id.tvDashBg).text = bgLabel
        findViewById<TextView>(R.id.tvDashLast).text = lastPlayed
        val replies = findViewById<LinearLayout>(R.id.dashReplies)
        renderQuickReplies(replies)
        findViewById<TextView>(R.id.tvDashRepliesHeader).visibility =
            if (q.audio.misc.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun bgLabelFor(file: String): String {
        val audio = quest?.audio ?: return file
        return when (file) {
            audio.bg.calm?.file -> "🌙 ${audio.bg.calm?.label}"
            audio.bg.tense?.file -> "⚡ ${audio.bg.tense?.label}"
            audio.bg.active?.file -> "🔥 ${audio.bg.active?.label}"
            else -> file
        }
    }

    // ---------- Звук ----------

    private fun playFx(ref: AudioRef, src: View? = null): Boolean {
        if (delaySeconds > 0 && !isBlocker(ref)) {
            // повторный тап по той же кнопке (или повтор той же реплики с пульта) = играть сразу
            pendingFor(ref, src)?.let { cancelPending(it); return playNow(ref) }
            schedulePending(ref, src)
            return true
        }
        return playNow(ref)
    }

    private fun playNow(ref: AudioRef): Boolean {
        val uri = store.resolve(ref.file) ?: return false
        lastPlayed = ref.label
        lastIsBg = false
        renderDash()
        return engine.playFx(uri)
    }

    private fun playBg(ref: AudioRef) {
        currentBgId = ref?.file
        renderScene(quest?.tasks?.firstOrNull { it.id == currentTaskId })
        val uri = store.resolve(ref.file) ?: return
        lastPlayed = ref.label
        lastIsBg = true
        engine.playBg(ref.file, uri)
        renderDash()
    }

    // ---------- Настройки звука ----------

    private fun renderSettings() {
        renderDeviceGroup(findViewById(R.id.groupBgDevices), isBg = true)
        renderDeviceGroup(findViewById(R.id.groupVoiceDevices), isBg = false)
    }

    private fun renderDeviceGroup(group: LinearLayout, isBg: Boolean) {
        group.removeAllViews()
        val selected = router.selectedSignature(isBg)
        for (opt in router.listOutputs()) {
            val row = Button(this)
            row.text = if (opt.signature == selected) "◉  ${opt.name}" else "○  ${opt.name}"
            val sub = opt.subtitle
            if (opt.signature == selected) row.text = "◉  ${opt.name}" + (sub?.let { "   ·   $it" } ?: "")
            row.isAllCaps = false
            row.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            row.background = this.getDrawable(R.drawable.bg_card_dark)
            row.setTextColor(Color.parseColor(if (opt.signature == selected) "#EED9A8" else "#C4CDD6"))
            val dp = resources.displayMetrics.density
            row.setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            row.setOnClickListener {
                router.select(isBg, opt.signature)
                if (isBg) engine.bgRoute = router.resolve(opt.signature) else engine.fxRoute = router.resolve(opt.signature)
                engine.reroute()
                renderSettings()
            }
            group.addView(row)
        }
    }

    private fun linearParams(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = (8 * resources.displayMetrics.density).toInt() }
}
