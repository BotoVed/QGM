package ru.boss.qgm

import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.method.ScrollingMovementMethod
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var store: QuestStore
    private lateinit var engine: SoundEngine
    private lateinit var progress: ProgressStore
    private lateinit var router: AudioRouter
    // ---------- Пульт JX-11 ----------

    /** Счётчик мультиклика: копит нажатия, через 400 мс тишины отдаёт количество. */
    private class ClickCounter(private val timeoutMs: Long = 400L) {
        var count = 0
        private var pending: Runnable? = null
        fun press(handler: android.os.Handler, onFire: (Int) -> Unit) {
            pending?.let { handler.removeCallbacks(it) }
            count++
            pending = Runnable {
                val n = count; count = 0; pending = null
                onFire(n)
            }.also { handler.postDelayed(it, timeoutMs) }
        }
    }

    private val btnLong = ClickCounter(650)   // вытянутая: 1 = вступление, 2 = «Дальше», 3 = не-успех
    private val btnRound = ClickCounter()  // круглая: 1 = «Дальше», 2 = не-успех
    private val btnLeft = ClickCounter()   // влево: 1 = подсказки по кругу, 2 = предыдущий фон
    private val btnRight = ClickCounter()  // вправо: 1 = свободные по кругу, 2 = следующий фон
    private var hintIdx = 0
    private var freeIdx = 0
    private var longHeld = false   // длинная кнопка пульта удерживается (после первого автоповтора)
    private var mediaSession: android.support.v4.media.session.MediaSessionCompat? = null

    /** Корневая папка (содержит подпапки-квесты). */
    private var rootDoc: DocumentFile? = null

    private var quest: Quest? = null
    private var done: MutableSet<String> = HashSet()
    private var currentTaskId: String? = null

    /** Время по сценам (мс, накопленно по всем заходам). Текущая сцена — копится в sceneStartWall. */
    private var sceneTimes: MutableMap<String, Long> = HashMap()

    /** wall-clock старта текущей сцены; 0 — вне сцены. */
    private var sceneStartWall = 0L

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

    // ---------- Цикл фонов ----------
    // Фоны текущей сцены [calm, tense, active] (без null); дорожка не зациклена —
    // фон: нецикличный, зациклен до ручной смены/стопа (автосмены нет)

    // ---------- Отложенное воспроизведение ----------
    // Режим задержки: 0 (сразу), 10, 30 сек. ■ — отменить все отсчёты и поставить квест-таймер на паузу.
    // Задержка применяется ко всему, КРОМЕ фонов и блокеров (остановок).
    private var delaySeconds = 0

    private class Pending(
        val ref: AudioRef,
        var src: View?,
        var remain: Int,
        val taskId: String?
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
            b.background = roundBg(if (sel) GOLD_SOFT else TILE, if (sel) GOLD_LINE else LINE, if (sel) 1.5f else 1f, 10f)
            b.setTextColor(Color.parseColor(if (sel) GOLD else DIM))
        }
        val stop = findViewById<Button>(R.id.btnDelayStop)
        val armed = pendings.isNotEmpty()
        stop.background = roundBg(if (armed) RED_SOFT else TILE, if (armed) RED_LINE else LINE, if (armed) 1.5f else 1f, 10f)
        stop.setTextColor(Color.parseColor(if (armed) RED else DIM))
        // бейдж в шапке
        val badge = findViewById<TextView>(R.id.tvDelayBadge)
        badge.text = "⏱ $delaySeconds"
        badge.visibility = if (delaySeconds > 0) View.VISIBLE else View.GONE
    }

    /** ■ — остановить все отсчёты до реплики (общий таймер не трогаем — им управляют верхние кнопки). */
    private fun delayStopAll() {
        val toCancel = pendings.toList()
        toCancel.forEach { cancelPending(it) }
        Toast.makeText(this, "Отсчёты остановлены", Toast.LENGTH_SHORT).show()
    }

    private fun schedulePending(ref: AudioRef, src: View?) {
        val p = Pending(ref, src, delaySeconds, currentTaskId)
        pendings.add(p)
        renderPendingText(p)
        renderDelaySelector()
        val r = object : Runnable {
            override fun run() {
                if (p.cancelled || pendings.none { it === p }) return
                p.remain--
                if (p.remain <= 0) {
                    pendings.remove(p)
                    restorePendingText(p)
                    renderDelaySelector()
                    // сцена уже сменилась — реплика чужой сцены не нужна (гонка с переключением)
                    if (p.taskId != null && p.taskId != currentTaskId) return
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
        val row = p.src as? ReplyRow ?: return
        row.labelView.text = "${row.baseLabel} · ${p.remain}с"
    }

    private fun restorePendingText(p: Pending) {
        val row = p.src as? ReplyRow ?: return
        row.labelView.text = row.baseLabel
    }

    private fun cancelPending(p: Pending) {
        p.cancelled = true
        pendings.remove(p)
        restorePendingText(p)
        renderDelaySelector()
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

    // ---------- Оверлей загрузки («часики») ----------

    private var progressOverlay: View? = null

    /** Полноэкранный оверлей «Импорт пакета…» с вращающимися часиками. */
    private fun showProgressOverlay(text: String) {
        if (progressOverlay != null) return
        val dp = resources.displayMetrics.density
        val frame = android.widget.FrameLayout(this)
        frame.setBackgroundColor(0xCC101314.toInt())
        frame.isClickable = true
        frame.isFocusable = true
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.gravity = Gravity.CENTER
        col.minimumWidth = (220 * dp).toInt()
        col.layoutParams = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER)
        val bar = ProgressBar(this).apply {
            isIndeterminate = true
            val sz = (44 * dp).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            indeterminateDrawable?.setTint(Color.parseColor("#E8A84C"))
        }
        col.addView(bar)
        val tv = TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(Color.parseColor("#E8E8E0"))
            gravity = Gravity.CENTER
            setSingleLine(false)
            val pad = (12 * dp).toInt()
            setPadding(pad, 12 * dp.toInt(), pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        col.addView(tv)
        frame.addView(col)   // layoutParams уже заданы (Gravity.CENTER)
        frame.alpha = 0f
        val decor = window.decorView as android.view.ViewGroup
        decor.addView(frame, android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        frame.animate().alpha(1f).setDuration(140).start()
        progressOverlay = frame
    }

    private fun hideProgressOverlay() {
        val frame = progressOverlay ?: return
        progressOverlay = null
        frame.animate().alpha(0f).setDuration(140).withEndAction {
            (frame.parent as? android.view.ViewGroup)?.removeView(frame)
        }.start()
    }

    /** Шрифт Material Symbols Rounded (иконки-лигатуры в кодовых вью). */
    private val msrFont: android.graphics.Typeface? by lazy {
        try { androidx.core.content.res.ResourcesCompat.getFont(this, R.font.msr) } catch (e: Exception) { null }
    }

    private var lastTickAt = 0L
    private var lastSessionSaveAt = 0L
    private val tickRunnable = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val gap = if (lastTickAt == 0L) 0 else now - lastTickAt
            lastTickAt = now
            if (gap > 3000) Log.w("QGM", "UI froze for ${gap}ms — touch dead until resume?")
            renderTimer()
            if (tabViews["info"]?.visibility == View.VISIBLE) updateStatsLive()
            // снапшот сессии для переживания убитого процесса — раз в 10 секунд, пока квест идёт
            if (questStarted && now - lastSessionSaveAt > 10_000) {
                lastSessionSaveAt = now
                activeQuestUri?.let { progress.saveSession(it, started = true, running = !paused && !stopped, stopped = stopped, elapsed = elapsedMs(), taskId = currentTaskId) }
            }
            uiHandler.postDelayed(this, 500)
        }
    }

    private lateinit var screenPicker: View
    private lateinit var screenModal: View
    private lateinit var screenApp: View
    private lateinit var screenSettings: View

    private lateinit var tabViews: Map<String, View>
    private lateinit var navContainers: Map<String, View>

    companion object {
        private const val REQ_FOLDER = 42
        private const val REQ_ZIP = 43
        private const val PREF_LAST_FOLDER = "last_folder"

        // палитра v3
        private const val BG0 = "#101418"
        private const val BG1 = "#191F24"
                private const val BG2 = "#232B32"
        private const val TILE = "#26303A"
        private const val LINE = "#12FFFFFF"
        private const val TX = "#E9EDF2"
        private const val TX2 = "#9FABB8"
        private const val DIM = "#8D99A6"
        private const val DIM3 = "#5E6B78"
        private const val GOLD = "#E2B763"
        private const val GOLD_SOFT = "#21E2B763"
        private const val GOLD_LINE = "#61E2B763"
        private const val RED = "#E0605C"
        private const val RED_SOFT = "#1FE0605C"
        private const val RED_LINE = "#66E0605C"
        private const val GREEN = "#7DC98A"
        private const val ON_GOLD = "#241D0C"

        /** Хук колеса пульта: WheelScrollView зовёт его ДО штатной прокрутки списка. */
        @JvmStatic var remoteWheelHook: ((android.view.MotionEvent) -> Boolean)? = null
    }

    // ---------- Touch-события JX-11 (на Huawei tool=FINGER, не STYLUS) ----------
    // Кнопки/колесо кольца — синтетические touch-свайпы по digitizer-поверхности
    // (реверс: reddit r/androiddev "TikTok Controllers", github RiusGrimm/bandkey).
    // Классификация по направлению: |dy| доминирует → колесо (громкость фона),
    // |dx| доминирует → влево/вправо, движения нет → тап (круглая).
    private var stylusX = 0f
    private var stylusY = 0f
    private var gestureDeviceId: Int? = null

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        traceMotion("touch", event)
        val remote = event.pointerCount > 0 &&
            isExternalDevice(android.view.InputDevice.getDevice(event.deviceId))
        if (remote) {
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    gestureDeviceId = event.deviceId
                    stylusX = event.x; stylusY = event.y
                }
                android.view.MotionEvent.ACTION_CANCEL -> gestureDeviceId = null
                android.view.MotionEvent.ACTION_UP -> {
                    if (gestureDeviceId != event.deviceId) return true
                    gestureDeviceId = null
                    if (!inQuest()) return true
                    val dx = event.x - stylusX
                    val dy = event.y - stylusY
                    val adx = kotlin.math.abs(dx)
                    val ady = kotlin.math.abs(dy)
                    when {
                        ady > adx && ady > 40 -> {   // колесо: вертикальное движение
                            keyDiag("JX-11 wheel ${if (dy < 0) "+" else "−"}1")
                            if (inQuest()) bgVolBy(if (dy < 0) +0.1f else -0.1f)
                        }
                        adx > ady && adx > 40 -> {   // кнопки влево/вправо
                            keyDiag("JX-11 ${if (dx < 0) "L" else "R"}")
                            if (dx < 0) btnLeft.press(uiHandler) { n ->
                                if (n == 1) cycleFree(hints = true) else if (n == 2) cycleBg(-1)
                            } else btnRight.press(uiHandler) { n ->
                                if (n == 1) cycleFree(hints = false) else if (n == 2) cycleBg(+1)
                            }
                        }
                        else -> {                     // тап без движения: круглая кнопка
                            keyDiag("JX-11 tap")
                            btnRound.press(uiHandler) { n ->
                                if (n == 1) onSceneNext()
                                else if (n == 2) remotePlay(fail = true)
                            }
                        }
                    }
                }
            }
            return true   // события пульта целиком наши: не давать системе трактовать их как тачи
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = QuestStore(this)
        engine = SoundEngine(applicationContext)
        progress = ProgressStore(this)
        router = AudioRouter(this)

        // конец реплики → сброс «ИГРАЕТ» и подсветки строки
        engine.onFxEnded = {
            runOnUiThread {
                playingFile = null
                renderReplyArea()
                findViewById<TextView>(R.id.tvReplyCaption).text = "ТЕКСТ РЕПЛИКИ"
                findViewById<View>(R.id.replyCard).background = getDrawable(R.drawable.bg_card)
            }
        }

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
        remoteWheelHook = { e ->
            val ext = isExternalDevice(android.view.InputDevice.getDevice(e.deviceId))
            if (e.action == android.view.MotionEvent.ACTION_SCROLL && inQuest() && ext) {
                val v = e.getAxisValue(android.view.MotionEvent.AXIS_VSCROLL) +
                    e.getAxisValue(android.view.MotionEvent.AXIS_SCROLL)
                if (v != 0f) {
                    keyDiag("wheel ${if (v > 0) "+" else "−"}1")
                    bgVolBy(if (v > 0) +0.1f else -0.1f)
                }
                true
            } else false
        }
        screenPicker = findViewById(R.id.screenPicker)
        screenModal = findViewById(R.id.screenModal)
        screenApp = findViewById(R.id.screenApp)
        screenSettings = findViewById(R.id.screenSettings)

        tabViews = mapOf(
            "console" to findViewById(R.id.tabConsole),
            "dash" to findViewById(R.id.tabDash),
            "info" to findViewById(R.id.tabInfo),
        )
        navContainers = mapOf(
            "console" to findViewById(R.id.navConsole),
            "dash" to findViewById(R.id.navDash),
            "info" to findViewById(R.id.navInfo),
        )

        findViewById<View>(R.id.btnHeaderBack).setOnClickListener { showPicker() }
        findViewById<Button>(R.id.btnPickFolder).setOnClickListener { pickFolder() }
        findViewById<Button>(R.id.btnImportZip).setOnClickListener { pickZip() }
        findViewById<Button>(R.id.btnChangeFolder).setOnClickListener { engine.stopAll(); pickFolder() }
        findViewById<View>(R.id.btnSettings).setOnClickListener { showSettings() }
        findViewById<Button>(R.id.btnSettingsBack).setOnClickListener { showApp() }
        findViewById<Button>(R.id.btnModalBack).setOnClickListener { hideModal() }
        findViewById<Button>(R.id.btnModalDelete).setOnClickListener {
            pendingModalDir?.let { confirmDeleteQuest(it) }
        }
        findViewById<Button>(R.id.btnStartQuest).setOnClickListener { startQuest() }
        findViewById<Button>(R.id.btnPickScene).setOnClickListener { openSheet() }

        findViewById<Button>(R.id.btnPause).setOnClickListener { togglePause() }
        findViewById<Button>(R.id.btnStop).setOnClickListener { stopQuest() }
        findViewById<Button>(R.id.btnRestart).setOnClickListener { restartQuest() }

        // пейджер сцен
        findViewById<View>(R.id.btnPagerPrev).setOnClickListener { onPagerNav(-1) }
        findViewById<View>(R.id.btnPagerNext).setOnClickListener { onPagerNav(1) }
        findViewById<View>(R.id.tvPagerTitle).setOnClickListener { openSheet() }

        // карточка задания — свёрнута/развёрнута
        findViewById<TextView>(R.id.btnTaskTabTask).setOnClickListener { taskTab = "task"; renderTaskTabs() }
        findViewById<TextView>(R.id.btnTaskTabMaster).setOnClickListener { taskTab = "master"; renderTaskTabs() }

        // задержка
        findViewById<Button>(R.id.btnDelay0).setOnClickListener { setDelayMode(0) }
        findViewById<Button>(R.id.btnDelay10).setOnClickListener { setDelayMode(10) }
        findViewById<Button>(R.id.btnDelay30).setOnClickListener { setDelayMode(30) }
        findViewById<Button>(R.id.btnDelayStop).setOnClickListener { delayStopAll() }

        // вкладки реплик
        findViewById<TextView>(R.id.btnRTabGeneral).setOnClickListener { selectReplyTab("general") }
        findViewById<TextView>(R.id.btnRTabFree).setOnClickListener { selectReplyTab("free") }
        findViewById<TextView>(R.id.btnRTabStop).setOnClickListener { selectReplyTab("stop") }
        findViewById<TextView>(R.id.btnRTabHints).setOnClickListener { selectReplyTab("hints") }
        findViewById<TextView>(R.id.btnRTabBg).setOnClickListener { selectReplyTab("bg") }
        findViewById<TextView>(R.id.btnRTabMisc).setOnClickListener { selectReplyTab("misc") }

        // sticky «Дальше»
        findViewById<Button>(R.id.btnSceneNext).setOnClickListener { onSceneNext() }

        // шторка сцен
        findViewById<View>(R.id.sheetDim).setOnClickListener { closeSheet() }
        findViewById<View>(R.id.btnSheetClose).setOnClickListener { closeSheet() }

        findViewById<TextView>(R.id.btnDashBgStop).setOnClickListener {
            engine.stopBg(); renderDash(); renderReplyArea()
        }

        // длинный текст реплики скроллится внутри поля
        findViewById<TextView>(R.id.tvReplyBody).movementMethod = ScrollingMovementMethod()

        // громкость фона в шапке
        val sbBg = findViewById<SeekBar>(R.id.sbBgVolume)
        sbBg.progress = 80
        sbBg.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                engine.setBgVolume(progress / 100f)
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        findViewById<TextView>(R.id.btnBgToggle).setOnClickListener {
            if (engine.isBgPlaying) {
                engine.bgPause()
            } else if (engine.currentBgFile != null) {
                engine.bgResume()
            }
            renderBgToggle()
        }

        navContainers.forEach { (_, cont) ->
            cont.setOnClickListener { showTab((cont.tag ?: "").toString()) }
        }
        findViewById<View>(R.id.navConsole).tag = "console"
        findViewById<View>(R.id.navDash).tag = "dash"
        findViewById<View>(R.id.navInfo).tag = "info"

        showScreen(screenPicker)
        restoreLastFolder()
        ensureMediaSession()
        uiHandler.post(tickRunnable)
    }

    private fun remoteHandle(keyCode: Int, clicks: ClickCounter, single: () -> Unit, double: () -> Unit = {}, triple: () -> Unit = {}) {
        clicks.press(uiHandler) { n ->
            when {
                n == 1 -> single()
                n == 2 -> double()
                n >= 3 -> triple()
            }
        }
    }

    /** MediaSession: с активной сессией система шлёт пультовые клавиши сюда,
    //  а не в dispatchKeyEvent и не в системную громкость. */
    private fun ensureMediaSession() {
        if (mediaSession != null) return
        val compat = android.support.v4.media.session.MediaSessionCompat(this, "QGM").apply {
            setCallback(object : android.support.v4.media.session.MediaSessionCompat.Callback() {
                override fun onMediaButtonEvent(intent: Intent): Boolean {
                    val ke = intent.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT)
                        ?: return super.onMediaButtonEvent(intent)
                    traceInput("media a=${ke.action} code=${ke.keyCode} scan=${ke.scanCode} " + inputDeviceLabel(ke.deviceId))
                    if (ke.action != android.view.KeyEvent.ACTION_DOWN) return true
                    keyDiag("session ${ke.keyCode} scan=${ke.scanCode}")
                    val inQuest = screenApp.visibility == View.VISIBLE && currentTaskId != null
                    if (!inQuest) return super.onMediaButtonEvent(intent)
                    if (handleJxMedia(ke)) return true
                    return super.onMediaButtonEvent(intent)
                }
            })
            setPlaybackState(
                android.support.v4.media.session.PlaybackStateCompat.Builder()
                    .setActions(
                        android.support.v4.media.session.PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        android.support.v4.media.session.PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        android.support.v4.media.session.PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                    )
                    .setState(android.support.v4.media.session.PlaybackStateCompat.STATE_PLAYING, 0, 1f).build()
            )
            isActive = false
        }
        mediaSession = compat
    }

    private fun inQuest(): Boolean = screenApp.visibility == View.VISIBLE && currentTaskId != null

    // Исходные события до любой фильтрации. Ограниченный журнал только в памяти;
    // Только внутри приложения. Тап по строке — поделиться.
    private val inputTrace = java.util.ArrayDeque<String>()
    private fun traceInput(line: String) {
        val entry = "${android.os.SystemClock.uptimeMillis()} $line"
        if (inputTrace.size >= 160) inputTrace.removeFirst()
        inputTrace.addLast(entry)
        keyDiag(line)
    }

    private fun inputDeviceLabel(id: Int): String {
        val d = android.view.InputDevice.getDevice(id) ?: return "id=$id unknown"
        return "id=$id name=${d.name} vid=${d.vendorId} pid=${d.productId} " +
            "virtual=${d.isVirtual} sources=0x${Integer.toHexString(d.sources)}"
    }

    private fun traceMotion(channel: String, e: android.view.MotionEvent) {
        if (e.pointerCount == 0) return
        // MOVE от JX-11 пишем кратко (импульсы колеса), другие MOVE не засоряем журнал.
        if ((e.actionMasked == android.view.MotionEvent.ACTION_MOVE ||
            e.actionMasked == android.view.MotionEvent.ACTION_HOVER_MOVE) &&
            !isExternalDevice(android.view.InputDevice.getDevice(e.deviceId))) return
        // Даже FINGER может оказаться синтетическим касанием HID-пульта.
        // Пишем DOWN/UP всех устройств, не расширяя перехват.
        traceInput("$channel a=${android.view.MotionEvent.actionToString(e.action)} " +
            "tool=${e.getToolType(0)} src=0x${Integer.toHexString(e.source)} " +
            "x=${e.x.toInt()} y=${e.y.toInt()} " +
            "vs=${e.getAxisValue(android.view.MotionEvent.AXIS_VSCROLL)} " +
            "hs=${e.getAxisValue(android.view.MotionEvent.AXIS_HSCROLL)} " +
            "scroll=${e.getAxisValue(android.view.MotionEvent.AXIS_SCROLL)} " +
            inputDeviceLabel(e.deviceId))
    }

    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean {
        traceMotion("generic", event)
        return super.dispatchGenericMotionEvent(event)
    }

    private fun shareInputTrace() {
        val devices = android.view.InputDevice.getDeviceIds().joinToString("\n") { inputDeviceLabel(it) }
        val report = "QGM ${BuildConfig.VERSION_NAME}\nAndroid ${android.os.Build.VERSION.RELEASE} " +
            "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\n" +
            "Devices:\n$devices\nEvents:\n" + inputTrace.joinToString("\n")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, report)
            putExtra(Intent.EXTRA_SUBJECT, "QGM — диагностика пульта")
        }, "Отправить журнал пульта"))
    }

    /** Диагностика пульта: последняя клавиша — мелкой строкой вверху экрана квеста. */
    private fun keyDiag(msg: String) {
        android.util.Log.i("QGM-KEY", msg)
        runOnUiThread {
            val tv = findViewById<TextView>(R.id.tvKeyDiag) ?: return@runOnUiThread
            tv.text = "⌨ $msg\nНажми здесь, чтобы отправить журнал"
            tv.bringToFront()
            tv.elevation = 100 * resources.displayMetrics.density
            tv.setBackgroundColor(Color.parseColor("#EE101418"))
            tv.setOnClickListener { shareInputTrace() }
            tv.visibility = View.VISIBLE
            tv.removeCallbacks(tvKeyDiagHide)
            tv.postDelayed(tvKeyDiagHide, 15000)
        }
    }
    private val tvKeyDiagHide = Runnable {
        findViewById<TextView>(R.id.tvKeyDiag)?.let { it.visibility = View.GONE }
    }

    /** Только подтверждённая модель JX-11; встроенные кнопки телефона сюда не попадают. */
    private fun isExternalDevice(device: android.view.InputDevice?): Boolean {
        if (device == null || device.isVirtual) return false
        // Подтверждено журналом Huawei: id меняется при переподключении.
        // VID/PID сами по себе не уникальны, проверяем также имя модели.
        return device.vendorId == 1452 && device.productId == 544 &&
            device.name.contains("JX-11", ignoreCase = true)
    }

    /** VOLUME-код от внешнего устройства — длинная кнопка пульта JX-11. */
    private fun fromRemoteVolume(event: android.view.KeyEvent): Boolean {
        if (event.keyCode != android.view.KeyEvent.KEYCODE_VOLUME_UP &&
            event.keyCode != android.view.KeyEvent.KEYCODE_VOLUME_DOWN) return false
        return isExternalDevice(android.view.InputDevice.getDevice(event.deviceId))
    }

    /** Колесо пульта (и мышь/тачпад): scroll-события ВНЕШНЕГО устройства в громкость фона. */
    override fun onGenericMotionEvent(event: android.view.MotionEvent): Boolean {
        val ext = isExternalDevice(android.view.InputDevice.getDevice(event.deviceId))
        if (event.action == android.view.MotionEvent.ACTION_SCROLL && inQuest() && ext) {
            // старые мыши: AXIS_VSCROLL; тачпады API 34+: AXIS_SCROLL
            val v = event.getAxisValue(android.view.MotionEvent.AXIS_VSCROLL) +
                event.getAxisValue(android.view.MotionEvent.AXIS_SCROLL)
            if (v != 0f) {
                keyDiag("scroll ${if (v > 0) "+" else "−"}1")
                bgVolBy(if (v > 0) +0.1f else -0.1f)
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    /** Активная сессия нужна только в квесте — вне его клавиши уходят системе. */
    private fun setSessionActive(active: Boolean) {
        mediaSession?.isActive = active
    }

    // ---------- Пульт JX-11 (BLE-кольцо): фиксированная раскладка ----------
    // Колесо вверх/вниз (VOLUME_UP/DOWN) — громкость фона.
    // Влево (MEDIA_PREVIOUS) — подсказки по кругу; двойной — предыдущий фон.
    // Вправо (MEDIA_NEXT) — свободные реплики по кругу; двойной — следующий фон.
    // Круглая (MEDIA_PLAY_PAUSE) — «Дальше»; двойной — не-успех.
    // Вытянутая (MUTE/ENTER) — вступление; двойной — резерв; тройной — не-успех.

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        traceInput("key a=${event.action} code=${event.keyCode} scan=${event.scanCode} " +
            "repeat=${event.repeatCount} " + inputDeviceLabel(event.deviceId))
        if (handleJxMedia(event)) return true
        // УДЕРЖАНИЕ длинной кнопки пульта (VOLUME-коды): первый автоповтор = «Дальше».
        // Двойная длинная недоступна — пульт шлёт её системе (домашний экран), до нас не доходит.
        if (inQuest() && fromRemoteVolume(event)) {
            when (event.action) {
                android.view.KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount > 0) {
                        if (!longHeld) {
                            longHeld = true
                            keyDiag("long hold → Далее")
                            if (inQuest()) onSceneNext()
                        }
                        return true
                    }
                    if (inQuest()) return true
                    return super.dispatchKeyEvent(event)
                }
                android.view.KeyEvent.ACTION_UP -> {
                    if (longHeld) { longHeld = false; return true }   // UP после удержания не считать кликом
                    if (inQuest()) {
                        btnLong.press(uiHandler) { n ->
                            if (n == 1) remotePlay(intro = true)
                            else if (n == 2) onSceneNext()
                            else if (n >= 3) remotePlay(fail = true)
                        }
                    }
                    return true
                }
            }
        }
        if (event.action != android.view.KeyEvent.ACTION_DOWN || event.repeatCount > 0) {
            return super.dispatchKeyEvent(event)
        }
        if (screenApp.visibility != View.VISIBLE || currentTaskId == null) {
            return super.dispatchKeyEvent(event)
        }
        val dev = android.view.InputDevice.getDevice(event.deviceId)
        val devName = if (dev != null && !dev.isVirtual) dev.name ?: "id=${event.deviceId}" else "системная"
        keyDiag("disp ${event.keyCode} scan=${event.scanCode} · $devName")
        val fromRemote = isExternalDevice(dev)
        when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_VOLUME_UP -> {
                if (fromRemote) {
                    // у JX-11 VOLUME-коды шлёт длинная кнопка (scan 114): мультиклик 1=вступление 3=не-успех
                    btnLong.press(uiHandler) { n ->
                        if (n == 1) remotePlay(intro = true)
                        else if (n == 2) onSceneNext()
                        else if (n >= 3) remotePlay(fail = true)
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)   // кнопки телефона — системная громкость
            }
            android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (fromRemote) {
                    btnLong.press(uiHandler) { n ->
                        if (n == 1) remotePlay(intro = true)
                        else if (n == 2) onSceneNext()
                        else if (n >= 3) remotePlay(fail = true)
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
            android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (!fromRemote) return super.dispatchKeyEvent(event)
                btnLeft.press(uiHandler) { n ->
                    if (n == 1) cycleFree(hints = true) else if (n == 2) cycleBg(-1)
                }
                return true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (!fromRemote) return super.dispatchKeyEvent(event)
                btnRight.press(uiHandler) { n ->
                    if (n == 1) cycleFree(hints = false) else if (n == 2) cycleBg(+1)
                }
                return true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            android.view.KeyEvent.KEYCODE_HEADSETHOOK -> {
                if (!fromRemote) return super.dispatchKeyEvent(event)
                btnRound.press(uiHandler) { n ->
                    if (n == 1) onSceneNext()
                    else if (n == 2) remotePlay(fail = true)
                }
                return true
            }
            android.view.KeyEvent.KEYCODE_MUTE,
            android.view.KeyEvent.KEYCODE_ENTER -> {
                if (!fromRemote && event.keyCode == android.view.KeyEvent.KEYCODE_MUTE) return super.dispatchKeyEvent(event)
                btnLong.press(uiHandler) { n ->
                    if (n == 1) remotePlay(intro = true)
                    else if (n == 2) onSceneNext()
                    else if (n >= 3) remotePlay(fail = true)
                }
                return true
            }
            else -> {
                Toast.makeText(this, "Клавиша ${event.keyCode}", Toast.LENGTH_SHORT).show()
                return super.dispatchKeyEvent(event)
            }
        }
    }

    /** Firmware sends a single media event for a physical double click. */
    private fun handleJxMedia(e: android.view.KeyEvent): Boolean {
        if (!inQuest() || !isExternalDevice(android.view.InputDevice.getDevice(e.deviceId))) return false
        if (e.keyCode !in listOf(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                android.view.KeyEvent.KEYCODE_MEDIA_NEXT,
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                android.view.KeyEvent.KEYCODE_HEADSETHOOK)) return false
        if (e.action == android.view.KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
            when (e.keyCode) {
                android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> cycleBg(-1)
                android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> cycleBg(+1)
                else -> remotePlay(fail = true)
            }
        }
        return true
    }

    /** Реплика с пульта: играем сразу, без двухшагового выбора и отложки. */
    private fun remotePlay(intro: Boolean = false, fail: Boolean = false) {
        val audio = quest?.tasks?.firstOrNull { it.id == currentTaskId }?.audio ?: return
        val ref = when {
            intro -> audio.intro
            fail -> audio.fail
            else -> null
        } ?: return
        playNow(ref)
    }

    /** Цикл по подсказкам (hints=true) или свободным репликам (false), по кругу. */
    private fun cycleFree(hints: Boolean) {
        val audio = quest?.tasks?.firstOrNull { it.id == currentTaskId }?.audio ?: return
        val list = if (hints) audio.hints else audio.free
        if (list.isEmpty()) return
        val i = if (hints) hintIdx else freeIdx
        playNow(list[i % list.size])
        if (hints) hintIdx = (i + 1) % list.size else freeIdx = (i + 1) % list.size
    }

    /** Предыдущий/следующий фон из набора сцены (calm/tense/active), с циклом. */
    private fun cycleBg(delta: Int) {
        val audio = quest?.tasks?.firstOrNull { it.id == currentTaskId }?.audio ?: quest?.audio ?: return
        val tracks = listOf(audio.bg.calm, audio.bg.tense, audio.bg.active).filterNotNull()
        if (tracks.isEmpty()) return
        val cur = tracks.indexOfFirst { it.file == engine.currentBgFile }
        val next = if (cur < 0) 0 else (cur + delta + tracks.size) % tracks.size
        playBg(tracks[next])
        renderReplyArea()
    }

    /** Громкость фона с шагом. */
    private fun bgVolBy(delta: Float) {
        val v = (engine.bgVolumeValue + delta).coerceIn(0f, 1f)
        engine.setBgVolume(v)
        Toast.makeText(this, "Фон ${(v * 100).toInt()}%", Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        // сессия активна, пока приложение открыто: медиа-кнопки пульта приходят к нам
        // (и диагностика видит их на любом экране), а не к чужому плееру
        mediaSession?.isActive = true
    }

    override fun onPause() {
        mediaSession?.isActive = false
        super.onPause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(tickRunnable)
        mediaSession?.release(); mediaSession = null
        engine.release()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            screenSettings.visibility == View.VISIBLE -> showApp()
            screenModal.visibility == View.VISIBLE -> hideModal()
            isSheetOpen() -> closeSheet()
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
        showTab(currentTaskId?.let { "console" } ?: "info")
    }

    private fun showSettings() {
        showScreen(screenSettings)
        renderSettings()
    }

    private fun showTab(id: String) {
        tabViews.forEach { (tid, v) ->
            if (v == null) Log.w("QGM", "tabView null: $tid")
            else v.visibility = if (tid == id) View.VISIBLE else View.GONE
        }
        val navIds = mapOf(
            "console" to (R.id.navConsole to (R.id.navIconC to R.id.navLabelC)),
            "dash" to (R.id.navDash to (R.id.navIconD to R.id.navLabelD)),
            "info" to (R.id.navInfo to (R.id.navIconI to R.id.navLabelI)),
        )
        for ((nid, pair) in navIds) {
            val (cid, icons) = pair
            val c = Color.parseColor(if (nid == id) GOLD else DIM)
            findViewById<View>(cid).findViewById<TextView>(icons.first).setTextColor(c)
            findViewById<View>(cid).findViewById<TextView>(icons.second).setTextColor(c)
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
        renderBgToggle()
    }

    /** Иконка паузы/плей фона в шапке (трогается из 500мс-тика). Без фона — серые и некликабельные. */
    private fun renderBgToggle() {
        val b = findViewById<TextView>(R.id.btnBgToggle)
        val sb = findViewById<SeekBar>(R.id.sbBgVolume)
        val hasBg = engine.currentBgFile != null
        b.text = if (engine.isBgPlaying) "pause" else "play_arrow"
        b.isEnabled = hasBg
        sb.isEnabled = hasBg
        val a = if (hasBg) 1f else 0.35f
        b.alpha = a
        sb.alpha = a
    }

    private fun renderTimerState() {
        renderStartButton()
        val state = when {
            !questStarted -> "ГОТОВ"
            stopped -> "ОСТАНОВЛЕН"
            paused -> "ПАУЗА"
            else -> "ИДЁТ"
        }
        val dot = findViewById<TextView>(R.id.tvTimerState)
        dot.contentDescription = state
        val dotColor = when {
            !questStarted -> DIM3
            stopped -> RED
            paused -> GOLD
            else -> GREEN
        }
        val gd = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(Color.parseColor(dotColor))
        }
        dot.background = gd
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
        cancelAllPendings()   // чистый старт: никаких отсчётов от прошлой сессии
        renderTimerState()
        renderDash()
        saveProgress()
        // первая сцена запускается сразу; вкладка — «Сцены»
        quest?.tasks?.minByOrNull { it.num }?.let { startScene(it) }
        showTab("dash")
        Toast.makeText(this, "Квест запущен — первая сцена готова", Toast.LENGTH_SHORT).show()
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
        saveProgress()
    }

    /** Стоп: полностью останавливает квест (время + звук + отложенные реплики). */
    private fun stopQuest() {
        if (!questStarted) return
        if (!paused) elapsedBase += System.currentTimeMillis() - startAt
        paused = true
        stopped = true
        engine.stopAll()
        cancelAllPendings()   // иначе отсчёт дотикает и реплика сыграет в новой сессии квеста
        renderTimerState()
        saveProgress()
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
        sceneTimes.clear()
        sceneStartWall = 0L
        saveProgress()
        engine.stopAll()
        lastPlayed = "—"
        renderScene(null)
        renderScenes()
        renderDash()
        renderTimerState()
        showTab("console")
        openSheet()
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
            // пакеты квестов — файлы .qgm (внутри zip); провайдеры отдают их без стандартного mime
            type = "*/*"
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
                showProgressOverlay("Открытие папки…")
                val ok = openRoot(uri)
                hideProgressOverlay()
                showScreen(screenPicker)
                if (ok) renderPicker()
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
        quest = try {
            store.loadQuest()
        } catch (e: Exception) {
            showScreen(screenPicker)
            findViewById<TextView>(R.id.tvPickerEmpty).visibility = View.VISIBLE
            findViewById<TextView>(R.id.tvPickerEmpty).text =
                "quest.json не прошёл проверку:\n${e.message}\n\nИсправьте файл или переимпортируйте пакет."
            return
        }
        val q = quest
        if (q == null || q.tasks.isEmpty()) {
            showScreen(screenPicker)
            findViewById<TextView>(R.id.tvPickerEmpty).visibility = View.VISIBLE
            findViewById<TextView>(R.id.tvPickerEmpty).text =
                "quest.json не читается или не содержит заданий.\nПроверьте формат (см. README)."
            return
        }
        done = progress.loadDone(activeQuestUri ?: "")
        sceneTimes = progress.loadSceneTimes(activeQuestUri ?: "")
        sceneStartWall = 0L
        currentTaskId = null
        questStarted = false
        paused = false
        stopped = false
        elapsedBase = 0
        lastPlayed = "—"
        // сессия переживает убитый процесс: восстанавливаем таймер и текущую сцену;
        // звуки после восстановления не звучат до действия мастера
        val sess = progress.loadSession(activeQuestUri ?: "")
        if (sess != null) {
            questStarted = true
            stopped = sess.stopped
            paused = !sess.running || sess.stopped
            elapsedBase = sess.elapsed
            startAt = System.currentTimeMillis()
            currentTaskId = sess.taskId?.let { id -> q.tasks.firstOrNull { it.id == id } }?.id
        }
        showScreen(screenApp)
        closeSheet()
        findViewById<TextView>(R.id.tvHeaderTitle).text = q.title
        findViewById<TextView>(R.id.tvHeaderSub).text = "${q.tasks.size} заданий"
        findViewById<TextView>(R.id.tvHeaderPoster).text =
            q.title.trim().take(1).uppercase().ifEmpty { "◆" }
        findViewById<TextView>(R.id.tvInfoTitle).text = q.title
        renderTimer()
        renderTimerState()
        renderInfo()
        renderScene(null)
        renderScenes()
        renderDash()
        showTab("info")
        // квест не закончен — сразу к выбору сцены
        if (done.size < q.tasks.size) {
            showTab("dash")
            openSheet()
        }
    }

    // ---------- Пикер: плитки квестов + модалка ----------

    private data class QuestPeek(
        val title: String,
        val cover: String?,
        val desc: String?,
        val tasks: Int,
        val fmt: Int,
    )

    /** Прочитать quest.json из папки (не трогая QuestStore): название, обложка, описание, число заданий. */
    private fun peekQuest(dir: DocumentFile): QuestPeek? {
        val f = dir.findFile("quest.json") ?: return null
        val text = try {
            contentResolver.openInputStream(f.uri)?.bufferedReader()?.use { it.readText() }
        } catch (e: Exception) { return null } ?: return null
        return try {
            val o = org.json.JSONObject(text)
            QuestPeek(
                title = o.optString("title", "").ifBlank { dir.name ?: "квест" },
                cover = o.optString("cover", "").takeIf { it.isNotEmpty() },
                desc = o.optString("description", "").takeIf { it.isNotEmpty() },
                tasks = o.optJSONArray("tasks")?.length() ?: 0,
                fmt = o.optInt("formatVersion", 0),
            )
        } catch (e: Exception) { null }
    }

    private fun renderPicker() {
        findViewById<TextView>(R.id.tvPickerVersion).text = "QGM v${
            ru.boss.qgm.BuildConfig.VERSION_NAME}"
        val root = rootDoc ?: return
        val grid = findViewById<GridLayout>(R.id.gridQuests)
        grid.removeAllViews()
        val empty = findViewById<TextView>(R.id.tvPickerEmpty)
        val quests = QuestStore.questFoldersIn(root)
        empty.visibility = if (quests.isEmpty()) View.VISIBLE else View.GONE
        val gap = (resources.displayMetrics.density * 12).toInt()

        for (qf in quests) {
            val peek = peekQuest(qf)
            val title = peek?.title ?: (qf.name ?: "квест")
            val cnt = peek?.tasks ?: 0
            val doneCnt = try { progress.loadDone(qf.uri.toString()).size } catch (e: Exception) { 0 }
            val tile = makeTile(title, peek?.cover?.let { store.resolveForDoc(qf, it) }, cnt, doneCnt, peek?.fmt ?: 0)
            tile.setOnClickListener { showModal(qf, title, peek?.cover, peek?.desc) }
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = GridLayout.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(gap / 2, gap / 2, gap / 2, gap / 2)
            }
            grid.addView(tile, lp)
        }
    }

    /** Плитка-карточка: обложка сверху (130dp) с бейджем и полосой прогресса, ниже — название и подпись. */
    private fun makeTile(title: String, coverUri: Uri?, tasks: Int, doneCnt: Int, fmt: Int): View {
        val dp = resources.displayMetrics.density
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.background = this.getDrawable(R.drawable.bg_card)
        card.clipToOutline = true

        // --- обложка ---
        val cover = FrameLayout(this)
        cover.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, (130 * dp).toInt())

        val fallback = TextView(this)
        fallback.background = this.getDrawable(R.drawable.bg_poster)
        fallback.gravity = Gravity.CENTER
        fallback.text = title.trim().take(1).uppercase().ifEmpty { "◆" }
        fallback.textSize = 44f
        fallback.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        fallback.setTextColor(Color.parseColor(GOLD))
        cover.addView(fallback, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val img = ImageView(this)
        img.scaleType = ImageView.ScaleType.CENTER_CROP
        img.visibility = View.GONE
        cover.addView(img, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        loadCoverAsync(coverUri, img, fallback)

        // бейдж «N заданий»
        val badge = TextView(this)
        badge.text = if (tasks > 0) "$tasks заданий" else "квест"
        badge.textSize = 10.5f
        badge.setTextColor(Color.parseColor("#C4CDD6"))
        badge.background = roundBg("#B30A0D0F", "#1FFFFFFF", 1f, 20f)
        badge.setPadding((8 * dp).toInt(), (3 * dp).toInt(), (8 * dp).toInt(), (3 * dp).toInt())
        val blp = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        blp.topMargin = (8 * dp).toInt()
        blp.leftMargin = (8 * dp).toInt()
        badge.elevation = (4 * dp).toInt().toFloat()
        cover.addView(badge, blp)

        // полоса прогресса
        if (tasks > 0) {
            val track = LinearLayout(this)
            track.orientation = LinearLayout.HORIZONTAL
            track.background = roundBg("#24FFFFFF", null, 0f, 2f)
            val tlp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, (4 * dp).toInt(), Gravity.BOTTOM)
            tlp.leftMargin = (10 * dp).toInt()
            tlp.rightMargin = (10 * dp).toInt()
            tlp.bottomMargin = (10 * dp).toInt()
            track.elevation = (4 * dp).toInt().toFloat()
            val pct = if (tasks > 0) doneCnt.coerceIn(0, tasks).toFloat() / tasks else 0f
            if (pct > 0f) {
                val fill = View(this)
                fill.background = roundBg(GOLD, null, 0f, 2f)
                val flp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, pct)
                track.addView(fill, flp)
            }
            if (pct < 1f) {
                val rest = View(this)
                val rlp = LinearLayout.LayoutParams(0, 1, 1f - pct)
                track.addView(rest, rlp)
            }
            cover.addView(track, tlp)
        }

        card.addView(cover)

        // --- подпись ---
        val info = LinearLayout(this)
        info.orientation = LinearLayout.VERTICAL
        info.setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt())
        val tv = TextView(this)
        tv.text = title
        tv.textSize = 14.5f
        tv.setTextColor(Color.parseColor(TX))
        tv.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        tv.maxLines = 2
        tv.ellipsize = android.text.TextUtils.TruncateAt.END
        info.addView(tv)
        val sub = TextView(this)
        sub.text = when {
            tasks <= 0 -> ""
            doneCnt >= tasks && tasks > 0 -> "$doneCnt/$tasks пройден"
            doneCnt <= 0 -> "не начат"
            else -> "$doneCnt/$tasks"
        }
        if (fmt > 0) sub.text = (sub.text.toString() + " · v$fmt").trimStart('·', ' ')
        sub.textSize = 11.5f
        sub.setTextColor(Color.parseColor(DIM))
        val slp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        slp.topMargin = (3 * dp).toInt()
        info.addView(sub, slp)
        card.addView(info)
        return card
    }

    private fun showModal(dir: DocumentFile, title: String, cover: String?, desc: String?) {
        val peekFmt = peekQuest(dir)?.fmt ?: 0
        pendingModalDir = dir
        findViewById<TextView>(R.id.tvModalTitle).text = title
        findViewById<TextView>(R.id.tvModalDesc).text = desc ?: "Описание не задано."

        val img = findViewById<ImageView>(R.id.ivModalPoster)
        val fb = findViewById<TextView>(R.id.tvModalPosterFallback)
        fb.text = title.trim().take(1).uppercase().ifEmpty { "◆" }
        fb.textSize = 96f
        fb.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        fb.setTextColor(Color.parseColor(GOLD))
        img.visibility = View.GONE
        fb.visibility = View.VISIBLE
        loadCoverAsync(store.resolveForDoc(dir, cover), img, fb)

        val metaRow = findViewById<LinearLayout>(R.id.rowModalMeta)
        metaRow.removeAllViews()
        metaRow.addView(chip("квест"))
        if (peekFmt > 0) metaRow.addView(chip("формат v$peekFmt"))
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

    // ---------- Удаление квеста ----------

    private fun confirmDeleteQuest(dir: DocumentFile) {
        val title = findViewById<TextView>(R.id.tvModalTitle).text.toString()
        val dlg = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Удалить квест?")
            .setMessage("Квест «$title» и все его файлы будут удалены. Отменить нельзя.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ -> deleteQuest(dir) }
            .create()
        dlg.setOnShowListener {
            dlg.window?.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(Color.parseColor("#0D1115")))
            dlg.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.let {
                it.setTextColor(Color.parseColor(TX))
            }
            dlg.findViewById<TextView>(android.R.id.message)?.let {
                it.setTextColor(Color.parseColor(TX2))
            }
            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                .setTextColor(Color.parseColor(RED))
            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
                .setTextColor(Color.parseColor(TX2))
        }
        dlg.show()
    }

    private fun deleteQuest(dir: DocumentFile) {
        val uriStr = dir.uri.toString()
        hideModal()
        engine.stopAll()
        var ok = true
        try {
            ok = deleteDocRecursive(dir)
        } catch (e: Exception) {
            ok = false
            Log.w("QGM", "delete quest failed: ${e.message}")
        }
        if (!ok) {
            Toast.makeText(this, "Не удалось удалить", Toast.LENGTH_SHORT).show()
            renderPicker()
            return
        }
        releaseUriPermissionIfPersisted(dir.uri)
        try { progress.clear(uriStr) } catch (_: Exception) {}
        // если сессия была запущена для этого квеста — сброс на пикер
        if (activeQuestUri == uriStr) {
            quest = null
            activeQuestUri = null
            currentTaskId = null
            questStarted = false
            paused = false
            stopped = false
            done.clear()
            sceneTimes = HashMap()
            sceneStartWall = 0L
            showScreen(screenPicker)
        }
        Toast.makeText(this, "Квест удалён", Toast.LENGTH_SHORT).show()
        renderPicker()
    }

    /** Рекурсивное удаление папки: SAF (dir.delete() с фолбэком на обход детей) или file://. */
    private fun deleteDocRecursive(doc: DocumentFile): Boolean {
        if (doc.uri.scheme == "file") {
            val f = java.io.File(doc.uri.path ?: return false)
            return deleteFileRecursive(f)
        }
        val deleted = try { doc.delete() } catch (e: Exception) { false }
        if (deleted) return true
        // провайдер не умеет удалять непустую папку — удаляем детей, потом папку
        var childrenOk = true
        try {
            for (child in doc.listFiles()) {
                childrenOk = if (child.isDirectory) deleteDocRecursive(child) && childrenOk
                else (try { child.delete() } catch (e: Exception) { false }) && childrenOk
            }
        } catch (e: Exception) {
            childrenOk = false
        }
        val finalOk = try { doc.delete() } catch (e: Exception) { false }
        return finalOk || (childrenOk && !doc.exists())
    }

    private fun deleteFileRecursive(f: java.io.File): Boolean {
        if (f.isDirectory) f.listFiles()?.forEach { child -> deleteFileRecursive(child) }
        return f.delete()
    }

    /** Снять persisted-разрешение именно на этот URI (если оно сохранялось — квест был сам корнем). */
    private fun releaseUriPermissionIfPersisted(uri: Uri) {
        try {
            val grant = contentResolver.persistedUriPermissions
                .firstOrNull { it.uri == uri } ?: return
            var flags = 0
            if (grant.isReadPermission) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (grant.isWritePermission) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            if (flags != 0) contentResolver.releasePersistableUriPermission(uri, flags)
        } catch (_: Exception) {}
    }

    private fun chip(text: String): TextView {
        val dp = resources.displayMetrics.density
        val c = TextView(this)
        c.text = text
        c.textSize = 11f
        c.setTextColor(Color.parseColor(DIM))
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
        showProgressOverlay("Импорт пакета…")
        coverExecutor.execute {
            try {
                val count = unzipTo(coverRoot = root, zipUri = zipUri)
                runOnUiThread {
                    hideProgressOverlay()
                    Toast.makeText(this, "Импортировано файлов: $count", Toast.LENGTH_SHORT).show()
                    renderPicker()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    hideProgressOverlay()
                    Toast.makeText(this, "Ошибка импорта: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun unzipTo(coverRoot: DocumentFile, zipUri: Uri): Int {
        val zipName = queryDisplayName(zipUri) ?: "quest.qgm"
        val base = zipName.removeSuffix(".zip").removeSuffix(".ZIP")
            .removeSuffix(".qgm").removeSuffix(".QGM").removeSuffix(".Qgm").ifBlank { "quest" }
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
                    dir.createFile(mime, fileName)?.let { created ->
                        // некоторые SAF-провайдеры добавляют к имени расширение из mime
                        // (quest.json -> quest.json.json); приводим к исходному имени до записи
                        if (created.name != null && created.name != fileName) {
                            created.renameTo(fileName)
                        }
                        contentResolver.openOutputStream(created.uri)?.use { out -> zip.copyTo(out) }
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

    // ---------- ВКЛАДКА ИНФО (+ чеклист подготовки, живёт на «Ходе») ----------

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

        // чеклист подготовки (карточки на вкладке «Ход»)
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
            row.setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = (6 * dp).toInt()
            row.layoutParams = lp

            val cb = CheckBox(this)
            cb.buttonTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(GOLD))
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
            tv.setTextColor(Color.parseColor(TX2))
            textCol.addView(tv)
            item.hint?.let { hint ->
                val tvHint = TextView(this)
                tvHint.text = hint
                tvHint.textSize = 11f
                tvHint.setTextColor(Color.parseColor(DIM))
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
        renderStatsCard()
        updateStatsLive()
    }

    /** Чеклист — только для информации, старт не блокирует. */
    private fun updateStartEnabled(@Suppress("UNUSED_PARAMETER") checks: List<CheckBox>) {
        val btn = findViewById<Button>(R.id.btnStartQuest)
        btn.isEnabled = true
        btn.alpha = 1f
        renderStartButton()
    }

    /** «Старт квеста» виден только до старта (или после ■-остановки — как «начать заново»);
     *  «Выбрать сцену» — наоборот, только пока квест идёт (иначе на вкладке не в чем продолжить). */
    private fun renderStartButton() {
        val btn = findViewById<Button>(R.id.btnStartQuest)
        btn.visibility = if (questStarted && !stopped) View.GONE else View.VISIBLE
        val pick = findViewById<Button>(R.id.btnPickScene)
        pick.visibility = if (questStarted && !stopped) View.VISIBLE else View.GONE
    }

    // ---------- СТАТИСТИКА (вкладка «Инфо») ----------

    private fun statsChart() = findViewById<StatsChartView>(R.id.statsChart)

    /** Время сцены с учётом текущей (незавершённой) — живое накопление. */
    private fun sceneTimeOf(taskId: String, isCurrent: Boolean): Long {
        val base = sceneTimes[taskId] ?: 0L
        return if (isCurrent && sceneStartWall > 0L) base + (System.currentTimeMillis() - sceneStartWall) else base
    }

    private fun statsTotalMs(): Long {
        val q = quest ?: return 0L
        val curId = currentTaskId
        return q.tasks.sortedBy { it.num }
            .sumOf { sceneTimeOf(it.id, it.id == curId) }
    }

    private fun fmtStatsTotal(ms: Long): String {
        val s = ms / 1000
        val h = s / 3600
        return if (h > 0) "%d:%02d:%02d".format(h, (s / 60) % 60, s % 60)
        else "%d:%02d".format(s / 60, s % 60)
    }

    /** Карточка «СТАТИСТИКА»: стили кнопок + обработчики (идемпотентно). */
    private fun renderStatsCard() {
        val csv = findViewById<Button>(R.id.btnStatsCsv)
        val share = findViewById<Button>(R.id.btnStatsShare)
        val restart = findViewById<Button>(R.id.btnStatsRestart)
        csv.background = roundBg(GOLD_SOFT, GOLD_LINE, 1.5f, 10f)
        share.background = roundBg(TILE, LINE, 1f, 10f)
        restart.background = roundBg(RED_SOFT, RED_LINE, 1.5f, 10f)
        csv.setOnClickListener { exportStatsCsv() }
        share.setOnClickListener { shareStats() }
        restart.setOnClickListener { confirmStatsRestart() }
    }

    /** Живое обновление графика и суммарного времени (из renderInfo и тика 500мс). */
    private fun updateStatsLive() {
        val q = quest ?: return
        val curId = currentTaskId
        val ordered = q.tasks.sortedBy { it.num }
        val labels = ordered.map { "%02d".format(it.num) }
        val times = ordered.map { sceneTimeOf(it.id, it.id == curId) }
        // статусы: 0 — пройдена, 1 — текущая, 2 — не начата
        val states = ordered.map { when {
            it.id in done -> 0
            it.id == curId -> 1
            else -> 2
        } }
        statsChart().update(labels, times, states)
        findViewById<TextView>(R.id.tvStatsTotal).text = fmtStatsTotal(statsTotalMs())
    }

    /** CSV-содержимое статистики: шапка из 3 строк + строка на сцену. */
    private fun buildStatsCsv(): String {
        val q = quest ?: return ""
        val curId = currentTaskId
        val sb = StringBuilder()
        val date = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
            .format(java.util.Date())
        val totalSec = statsTotalMs() / 1000
        sb.append("#Квест;").append(q.title).append('\r').append('\n')
        sb.append("#Дата;").append(date).append('\r').append('\n')
        sb.append("#Всего секунд;").append(totalSec).append('\r').append('\n')
        sb.append("сцена;секунды;статус").append('\r').append('\n')
        for (t in q.tasks.sortedBy { it.num }) {
            val sec = sceneTimeOf(t.id, t.id == curId) / 1000
            val status = when {
                t.id in done -> "пройдена"
                t.id == curId -> "в процессе"
                else -> "не начата"
            }
            sb.append("%02d".format(t.num)).append(';')
                .append(sec).append(';')
                .append(status).append('\r').append('\n')
        }
        return sb.toString()
    }

    /** Имя файла: буквы/цифры сохраняем, остальное — '-'. */
    private fun statsFileName(title: String): String {
        val sanitized = title.map { if (it.isLetterOrDigit()) it else '-' }
            .joinToString("").trim('-').ifEmpty { "quest" }
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
        return "${sanitized}-stats-$ts.csv"
    }

    private fun exportStatsCsv() {
        val q = quest ?: return
        val content = buildStatsCsv()
        val name = statsFileName(q.title)
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/csv")
                    put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "Download/QGM")
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri == null) {
                    Toast.makeText(this, "Не удалось сохранить", Toast.LENGTH_SHORT).show()
                    return
                }
                contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                Toast.makeText(this, "Сохранено: Download/QGM/$name", Toast.LENGTH_LONG).show()
            } else {
                val dir = getExternalFilesDir(android.os.Environment.DIRECTORY_DOCUMENTS)
                val f = java.io.File(dir, name)
                f.writeText(content, Charsets.UTF_8)
                Toast.makeText(this, "Сохранено: ${f.absolutePath}", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Log.w("QGM", "csv export failed: ${e.message}")
            Toast.makeText(this, "Не удалось сохранить", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareStats() {
        val q = quest ?: return
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Статистика прохождения — ${q.title}")
                putExtra(Intent.EXTRA_TEXT, buildStatsCsv())
            }
            startActivity(Intent.createChooser(intent, "Статистика прохождения"))
        } catch (e: Exception) {
            Toast.makeText(this, "Не удалось поделиться", Toast.LENGTH_SHORT).show()
        }
    }

    /** Рестарт с вкладки «Инфо»: таймер в «ГОТОВ», отметки и статистика сброшены. */
    private fun confirmStatsRestart() {
        if (quest == null) return
        val dlg = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Рестарт квеста?")
            .setMessage("Таймер, отметки пройденных сцен и статистика будут сброшены.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Рестарт") { _, _ -> restartQuestFromInfo() }
            .create()
        dlg.setOnShowListener {
            dlg.window?.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(Color.parseColor("#0D1115")))
            dlg.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.let {
                it.setTextColor(Color.parseColor(TX))
            }
            dlg.findViewById<TextView>(android.R.id.message)?.let {
                it.setTextColor(Color.parseColor(TX2))
            }
            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                .setTextColor(Color.parseColor(RED))
            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
                .setTextColor(Color.parseColor(TX2))
        }
        dlg.show()
    }

    private fun restartQuestFromInfo() {
        if (quest == null) return
        paused = false
        stopped = false
        questStarted = false
        elapsedBase = 0
        currentTaskId = null
        done.clear()
        sceneTimes.clear()
        sceneStartWall = 0L
        saveProgress()
        engine.stopAll()
        lastPlayed = "—"
        renderScene(null)
        renderScenes()
        renderDash()
        renderDots()
        renderTimer()
        renderTimerState()
        renderInfo()
        Toast.makeText(this, "Рестарт: таймер и статистика сброшены", Toast.LENGTH_SHORT).show()
    }

    private fun saveProgress() {
        val folder = activeQuestUri ?: return
        progress.save(folder, done, sceneTimes)
        // сессия (таймер/стадия) — на каждом изменении прогресса, плюс отдельно на старте/паузе/стопе
        progress.saveSession(
            folder,
            started = questStarted,
            running = questStarted && !paused && !stopped,
            stopped = stopped,
            elapsed = elapsedMs(),
            taskId = currentTaskId,
        )
    }

    // ---------- ШТОРКА СЦЕН ----------

    private fun isSheetOpen(): Boolean =
        findViewById<View>(R.id.scenesSheet).visibility == View.VISIBLE

    private fun openSheet() {
        renderScenes()
        findViewById<View>(R.id.scenesSheet).visibility = View.VISIBLE
    }

    private fun closeSheet() {
        findViewById<View>(R.id.scenesSheet).visibility = View.GONE
    }

    private fun renderScenes() {
        val q = quest ?: return
        findViewById<TextView>(R.id.tvSheetCount).text = "· ${done.size} из ${q.tasks.size}"
        val list = findViewById<LinearLayout>(R.id.sheetList)
        list.removeAllViews()
        val dp = resources.displayMetrics.density
        val ordered = q.tasks.sortedBy { it.num }
        for ((i, task) in ordered.withIndex()) {
            val isDone = task.id in done
            val isCur = task.id == currentTaskId

            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.minimumHeight = (48 * dp).toInt()
            row.setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
            row.background = this.getDrawable(R.drawable.rail_btn)
            val rlp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            row.layoutParams = rlp

            val n = TextView(this)
            // дубль номеров: если номер уже в названии («1. …», «2) …», «3 — …»), префикс не рисуем
            val nameHasNum = Regex("^\\s*\\d+\\s*[.):\u2014\u2013-]?\\s*").containsMatchIn(task.name)
            n.text = if (nameHasNum) "" else (if (task.num in 1..9) "0" else "") + task.num
            n.textSize = 12f
            n.typeface = android.graphics.Typeface.MONOSPACE
            n.setTextColor(Color.parseColor(DIM))
            row.addView(n, LinearLayout.LayoutParams((22 * dp).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT))

            val name = TextView(this)
            name.text = task.name
            name.textSize = 14.5f
            name.setTextColor(Color.parseColor(when {
                isCur -> GOLD
                isDone -> DIM3
                else -> TX
            }))
            if (isDone) name.paintFlags = name.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            name.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (10 * dp).toInt()
            }
            row.addView(name)

            // правый маркер
            val mark = TextView(this)
            when {
                isDone -> { mark.text = "✔"; mark.setTextColor(Color.parseColor(GREEN)); mark.textSize = 15f }
                isCur -> { mark.text = "ТЕКУЩАЯ"; mark.setTextColor(Color.parseColor(GOLD)); mark.textSize = 10f; mark.letterSpacing = 0.08f; mark.typeface = android.graphics.Typeface.DEFAULT_BOLD; mark.background = roundBg(GOLD_SOFT, GOLD_LINE, 1f, 20f); mark.setPadding((8 * dp).toInt(), (3 * dp).toInt(), (8 * dp).toInt(), (3 * dp).toInt()) }
                else -> { mark.text = "›"; mark.setTextColor(Color.parseColor(DIM)); mark.textSize = 17f }
            }
            row.addView(mark, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = (8 * dp).toInt()
            })

            row.setOnClickListener { startScene(task); closeSheet() }
            list.addView(row)

            if (i != ordered.size - 1) {
                val div = View(this)
                div.background = roundBg(LINE, null, 0f, 0f)
                list.addView(div, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1))
            }
        }
    }

    // ---------- КОНСОЛЬ: пейджер / карточка задания / задержка / реплики ----------

    private var taskTab = "task"   // «Задание» | «Мастеру»: "task" | "master"

    /** Двухшаговый запуск: первая — выбор реплики, вторая по той же — воспроизведение. */
    private var selectedFile: String? = null
    private var playingFile: String? = null
    private var replyTab = "general"

    private fun selectReplyTab(tab: String) {
        replyTab = tab
        renderReplyTabs()
        renderReplyArea()
    }

    private fun renderReplyTabs() {
        val map = mapOf(
            R.id.btnRTabGeneral to "general",
            R.id.btnRTabFree to "free",
            R.id.btnRTabStop to "stop",
            R.id.btnRTabHints to "hints",
            R.id.btnRTabBg to "bg",
            R.id.btnRTabMisc to "misc",
        )
        for ((id, tab) in map) {
            val tv = findViewById<TextView>(id)
            val on = replyTab == tab
            tv.background = roundBg(if (on) GOLD_SOFT else TILE, if (on) GOLD_LINE else LINE, if (on) 1.5f else 1f, 10f)
            tv.setTextColor(Color.parseColor(if (on) GOLD else DIM))
        }
    }

    private fun onPagerNav(delta: Int) {
        val q = quest ?: return
        val ordered = q.tasks.sortedBy { it.num }
        if (ordered.isEmpty()) return
        val idx = ordered.indexOfFirst { it.id == currentTaskId }
        val next = when {
            idx < 0 -> if (delta > 0) ordered.first() else ordered.last()
            idx + delta in ordered.indices -> ordered[idx + delta]
            else -> null
        }
        next?.let { startScene(it) }
    }

    private fun renderDots() {
        val c = findViewById<LinearLayout>(R.id.dotsContainer)
        c.removeAllViews()
        val q = quest ?: return
        val dp = resources.displayMetrics.density
        for (t in q.tasks.sortedBy { it.num }) {
            val v = View(this)
            val lp = LinearLayout.LayoutParams((5 * dp).toInt(), (5 * dp).toInt())
            when {
                t.id == currentTaskId -> {
                    lp.width = (14 * dp).toInt()
                    v.background = roundBg(GOLD, null, 0f, 3f)
                }
                t.id in done -> v.background = roundBg("#807DC98A", null, 0f, 3f)
                else -> v.background = roundBg("#24FFFFFF", null, 0f, 3f)
            }
            lp.marginStart = (2 * dp).toInt()
            lp.marginEnd = (2 * dp).toInt()
            c.addView(v, lp)
        }
    }

/** Вкладки панели «Задание | Мастеру» (фиксированная высота, скролл внутри). */
    private fun renderTaskTabs() {
        val selTask = taskTab == "task"
        val bt = findViewById<TextView>(R.id.btnTaskTabTask)
        val bm = findViewById<TextView>(R.id.btnTaskTabMaster)
        bt.setBackgroundResource(if (selTask) R.drawable.bg_btn_current else R.drawable.bg_btn_dark)
        bm.setBackgroundResource(if (selTask) R.drawable.bg_btn_dark else R.drawable.bg_btn_current)
        bt.setTextColor(Color.parseColor(if (selTask) GOLD else "#8D99A6"))
        bm.setTextColor(Color.parseColor(if (selTask) "#8D99A6" else GOLD))
        findViewById<View>(R.id.taskPage).visibility = if (selTask) View.VISIBLE else View.GONE
        findViewById<View>(R.id.tvTaskMaster).visibility = if (selTask) View.GONE else View.VISIBLE
        findViewById<ScrollView>(R.id.taskPanelScroll).scrollTo(0, 0)
    }

        private fun startScene(task: Task) {
        // перезаход: докопим время предыдущей сцены, если была начата
        val prevId = currentTaskId
        if (prevId != null && sceneStartWall > 0L) {
            val add = System.currentTimeMillis() - sceneStartWall
            if (add > 0) sceneTimes.merge(prevId, add, Long::plus)
        }
        currentTaskId = task.id
        sceneStartWall = System.currentTimeMillis()
        hintIdx = 0
        freeIdx = 0
        renderScene(task)
        renderScenes()
        renderDash()
        showTab("console")
        // старт сцены: автозапуск зацикленного фона по умолчанию (переключение только вручную)
        setupBgForScene(task.audio)
    }

    /** Автозапуск фоновой дорожки по умолчанию (или первой доступной). Фон зациклен. */
    private fun setupBgForScene(audio: AudioSet) {
        val tracks = listOf(audio.bg.calm, audio.bg.tense, audio.bg.active).filterNotNull()
        // нет дорожек (в т.ч. "bg": null) — тишина: гасим любой играющий фон
        if (tracks.isEmpty()) {
            engine.stopBg()
            return
        }
        var idx = when (audio.defaultBg) {
            "calm" -> audio.bg.calm?.let { t -> tracks.indexOfFirst { it.file == t.file } }
            "tense" -> audio.bg.tense?.let { t -> tracks.indexOfFirst { it.file == t.file } }
            "active" -> audio.bg.active?.let { t -> tracks.indexOfFirst { it.file == t.file } }
            else -> null
        } ?: -1
        if (idx < 0) idx = 0
        playBg(tracks[idx])
    }


    private fun renderScene(task: Task?) {
        cancelAllPendings()
        selectedFile = null
        playingFile = null
        taskTab = "task"
        replyTab = "general"
        renderDelaySelector()
        renderReplyTabs()
        renderDots()
        val q = quest
        val tvTitle = findViewById<TextView>(R.id.tvPagerTitle)
        val tvText = findViewById<TextView>(R.id.tvTaskText)
        val sol = findViewById<TextView>(R.id.tvTaskSolution)
        val master = findViewById<TextView>(R.id.tvTaskMaster)
        if (task == null || q == null) {
            tvTitle.text = "Выберите сцену"
            tvText.text = "Сцена не выбрана. Нажмите на название сцены сверху — откроется список сцен."
            sol.visibility = View.GONE
            master.visibility = View.GONE
            // вне сцены фон глушим (зациклен — иначе играл бы вечно)
            engine.stopBg()
            renderReplyArea()
            resetReplyText()
            return
        }
        tvTitle.text = task.name
        tvText.text = task.text
        sol.text = "🔑  ${task.solution ?: ""}"
        sol.visibility = if (task.solution != null) View.VISIBLE else View.GONE
        master.text = task.master ?: "Нет инструкции для мастера."
        renderTaskTabs()
        renderReplyArea()
        resetReplyText()
    }

    /** sticky «Дальше»: завершает текущую сцену (успех — сразу, без отложки; фон до конца реплики)
     *  и СРАЗУ запускает следующую по порядку; после последней — выход к выбору сцен. */
    private fun onSceneNext() {
        val q = quest ?: return
        val task = q.tasks.firstOrNull { it.id == currentTaskId } ?: return
        val next = q.tasks.getOrNull(q.tasks.indexOfFirst { it.id == task.id } + 1)
        val ref = task.audio.success

        fun enterNext() {
            if (next != null) {
                startScene(next)
            } else {
                currentTaskId = null
                renderScene(null)   // глушит фон и сбрасывает пенданги вне сцены
                renderScenes()
                renderDash()
                openSheet()
            }
        }

        if (ref != null) {
            done.add(task.id)
            // сцена завершена — фиксируем её время
            if (sceneStartWall > 0L) {
                val add = System.currentTimeMillis() - sceneStartWall
                if (add > 0) sceneTimes.merge(task.id, add, Long::plus)
            }
            sceneStartWall = 0L
            saveProgress()
            // старые fx глушим, чтобы их завершение не триггернуло выход раньше времени
            engine.stopFx()
            engine.onFxComplete = { runOnUiThread { enterNext() } }
            if (!playNow(ref)) {
                engine.onFxComplete = null
                enterNext()
            }
        } else {
            enterNext()
        }
    }

    // ---------- Реплики: ряды + двухшаговый запуск ----------

    private data class RowSpec(
        val num: String,
        val label: String,
        val glyph: String,
        val ref: AudioRef,
        val red: Boolean,
    )

    private class ReplyRow(context: android.content.Context) : LinearLayout(context) {
        lateinit var numView: TextView
        lateinit var labelView: TextView
        lateinit var iconView: TextView
        var baseLabel: String = ""
    }

    private fun makeReplyRow(num: String, label: String, glyph: String, red: Boolean): ReplyRow {
        val dp = resources.displayMetrics.density
        val row = ReplyRow(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.baseLabel = label
        row.background = roundBg(if (red) RED_SOFT else TILE, if (red) RED_LINE else LINE, 1f, 12f)
        row.minimumHeight = (44 * dp).toInt()
        row.setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())

        val numTv = TextView(this)
        numTv.text = num
        numTv.textSize = 11.5f
        numTv.typeface = android.graphics.Typeface.MONOSPACE
        numTv.setTextColor(Color.parseColor(if (red) "#E0A4A1" else DIM))
        row.numView = numTv
        row.addView(numTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val lbl = TextView(this)
        lbl.text = label
        lbl.textSize = 14f
        lbl.setTextColor(Color.parseColor(if (red) RED else TX))
        row.labelView = lbl
        row.addView(lbl, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = (10 * dp).toInt()
        })

        val ic = TextView(this)
        ic.text = glyph
        ic.typeface = msrFont
        ic.textSize = 17f
        ic.setTextColor(Color.parseColor(if (red) "#E0A4A1" else DIM))
        row.iconView = ic
        row.addView(ic, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = (8 * dp).toInt()
        })

        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = (8 * dp).toInt()
        row.layoutParams = lp
        return row
    }

    /** Подсветка строки: выбрана/играет — золото; блокеры — красный. */
    private fun styleRowState(row: ReplyRow, file: String, red: Boolean) {
        val active = file == selectedFile || file == playingFile
        if (active) {
            row.background = roundBg(GOLD_SOFT, GOLD_LINE, 1.5f, 12f)
            row.numView.setTextColor(Color.parseColor(GOLD))
            row.labelView.setTextColor(Color.parseColor(GOLD))
            row.iconView.setTextColor(Color.parseColor(GOLD))
        } else {
            row.background = roundBg(if (red) RED_SOFT else TILE, if (red) RED_LINE else LINE, 1f, 12f)
            row.numView.setTextColor(Color.parseColor(if (red) "#E0A4A1" else DIM))
            row.labelView.setTextColor(Color.parseColor(if (red) RED else TX))
            row.iconView.setTextColor(Color.parseColor(if (red) "#E0A4A1" else DIM))
        }
    }

    private fun onReplyTap(ref: AudioRef, row: ReplyRow, red: Boolean) {
        if (selectedFile != ref.file) {
            selectedFile = ref.file
            showReplyText(ref.blocksText ?: ref.label, playing = false)
            renderReplyArea()
        } else {
            playFx(ref, row)
        }
        styleRowState(row, ref.file, red)
    }

    private fun showReplyText(text: String, playing: Boolean) {
        val body = findViewById<TextView>(R.id.tvReplyBody)
        body.text = text
        body.scrollTo(0, 0)   // новый текст всегда сверху
        findViewById<TextView>(R.id.tvReplyCaption).text =
            if (playing) "ТЕКСТ РЕПЛИКИ · ИГРАЕТ" else "ТЕКСТ РЕПЛИКИ"
        findViewById<TextView>(R.id.tvReplyBody).text = text
        findViewById<View>(R.id.replyCard).background =
            getDrawable(if (playing) R.drawable.bg_btn_current else R.drawable.bg_card)
    }

    private fun resetReplyText() {
        findViewById<TextView>(R.id.tvReplyCaption).text = "ТЕКСТ РЕПЛИКИ"
        findViewById<TextView>(R.id.tvReplyBody).text =
            "Нажмите реплику — здесь появится её текст. Повторное нажатие — воспроизведение."
        findViewById<View>(R.id.replyCard).background = getDrawable(R.drawable.bg_card)
    }

    private fun renderReplyArea() {
        val area = findViewById<LinearLayout>(R.id.replyArea)
        area.removeAllViews()
        val rowsByFile = HashMap<String, View>()
        val task = quest?.tasks?.firstOrNull { it.id == currentTaskId }
        if (replyTab == "bg") {
            renderBgRows(area, rowsByFile)
            return
        }
        val specs = ArrayList<RowSpec>()
        when (replyTab) {
            "general" -> {
                task?.audio?.intro?.let { specs.add(RowSpec("▶", it.label, "campaign", it, false)) }
                task?.audio?.success?.let { specs.add(RowSpec("✓", "Успех — «${it.label}»", "check_circle", it, false)) }
                task?.audio?.fail?.let { specs.add(RowSpec("✕", "Не успех — «${it.label}»", "cancel", it, false)) }
            }
            "free" -> task?.audio?.free.orEmpty().take(3).forEachIndexed { i, r ->
                specs.add(RowSpec("${i + 1}", r.label, "mic", r, false))
            }
            "stop" -> task?.audio?.stop.orEmpty().take(3).forEachIndexed { i, r ->
                specs.add(RowSpec("${i + 1}", r.label, "front_hand", r, true))
            }
            "hints" -> task?.audio?.hints.orEmpty().take(3).forEachIndexed { i, r ->
                specs.add(RowSpec("${i + 1}", r.label, "lightbulb", r, false))
            }
            "misc" -> quest?.audio?.misc.orEmpty().forEachIndexed { i, r ->
                specs.add(RowSpec("${i + 1}", r.label, "volume_up", r, false))
            }
        }
        if (specs.isEmpty()) {
            val tv = TextView(this)
            tv.text = "Нет реплик в этой вкладке"
            tv.textSize = 13f
            tv.setTextColor(Color.parseColor(DIM3))
            tv.gravity = Gravity.CENTER
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (44 * resources.displayMetrics.density).toInt())
            area.addView(tv, lp)
            reattachPendings(rowsByFile)
            return
        }
        for (s in specs) {
            val row = makeReplyRow(s.num, s.label, s.glyph, s.red)
            if (store.resolve(s.ref.file) == null) {
                // файла нет в пакете — строка серая и неактивная
                row.alpha = 0.38f
                row.isEnabled = false
            } else {
                row.setOnClickListener { onReplyTap(s.ref, row, s.red) }
            }
            styleRowState(row, s.ref.file, s.red)
            area.addView(row)
            rowsByFile[s.ref.file] = row
        }
        reattachPendings(rowsByFile)
    }

    /** Фоны: играют сразу, активный подсвечен золотом; «Стоп фон» — гасит. */
    private fun renderBgRows(area: LinearLayout, rowsByFile: HashMap<String, View>) {
        val audio = quest?.tasks?.firstOrNull { it.id == currentTaskId }?.audio ?: quest?.audio
        if (audio == null) { reattachPendings(rowsByFile); return }
        val tracks = listOf(audio.bg.calm, audio.bg.tense, audio.bg.active).filterNotNull()
        if (tracks.isEmpty()) {
            val tv = TextView(this)
            tv.text = "Фоновые дорожки не заданы"
            tv.textSize = 13f
            tv.setTextColor(Color.parseColor(DIM3))
            tv.gravity = Gravity.CENTER
            area.addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (44 * resources.displayMetrics.density).toInt()))
        }
        for (ref in tracks) {
            val row = makeReplyRow("", ref.label, "music_note", false)
            val missing = store.resolve(ref.file) == null
            if (missing) {
                row.alpha = 0.38f
                row.isEnabled = false
            } else {
                row.setOnClickListener {
                    // ручной выбор фона
                    playBg(ref)
                    renderReplyArea()
                }
            }
            val active = engine.currentBgFile == ref.file
            if (active) {
                row.background = roundBg(GOLD_SOFT, GOLD_LINE, 1.5f, 12f)
                row.labelView.setTextColor(Color.parseColor(GOLD))
                row.iconView.setTextColor(Color.parseColor(GOLD))
            }
            area.addView(row)
            rowsByFile[ref.file] = row
        }
        val stopRow = makeReplyRow("", "Стоп фон", "volume_off", false)
        stopRow.setOnClickListener {
            engine.stopBg()
            renderDash()
            renderReplyArea()
        }
        area.addView(stopRow)
        reattachPendings(rowsByFile)
    }

    /** Отсчёты, чьи строки пересоздали, — перепривязать к новым вью (или отвязать). */
    private fun reattachPendings(rowsByFile: Map<String, View>) {
        for (p in pendings) {
            if (p.src == null) continue
            val newRow = rowsByFile[p.ref.file]
            p.src = newRow
            if (newRow != null) renderPendingText(p)
        }
    }

    // ---------- Быстрые реплики (Ход) ----------

    private fun renderQuickReplies(container: LinearLayout) {
        container.removeAllViews()
        val q = quest ?: return
        for ((i, ref) in q.audio.misc.withIndex()) {
            val row = makeReplyRow("${i + 1}", ref.label, "schedule", false)
            if (store.resolve(ref.file) == null) {
                row.alpha = 0.38f
                row.isEnabled = false
            } else {
                row.setOnClickListener { playFx(ref, row) }
            }
            container.addView(row)
        }
    }

    // ---------- Ход (дашборд) ----------

    private fun renderDash() {
        val q = quest ?: return
        findViewById<TextView>(R.id.tvDashDone).text =
            "Выполнено ${done.size} из ${q.tasks.size} заданий · "
        val state = when {
            !questStarted -> "готов"
            stopped -> "остановлен"
            paused -> "пауза"
            else -> "идёт"
        }
        val stateColor = when {
            !questStarted -> DIM
            stopped -> RED
            paused -> GOLD
            else -> GREEN
        }
        val st = findViewById<TextView>(R.id.tvDashState)
        st.text = state
        st.setTextColor(Color.parseColor(stateColor))
        val pb = findViewById<ProgressBar>(R.id.dashProgress)
        pb.max = q.tasks.size
        pb.progress = done.size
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
            audio.bg.calm?.file -> "${audio.bg.calm?.label} · зациклен"
            audio.bg.tense?.file -> "${audio.bg.tense?.label} · зациклен"
            audio.bg.active?.file -> "${audio.bg.active?.label} · зациклен"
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
        val uri = store.resolve(ref.file)
        if (uri == null) {
            // файла нет в пакете: для тапа по серой кнопке не бывает, но бывает с пульта —
            // объясняем вместо тихого молчания
            Toast.makeText(this, "Файл отсутствует в пакете: ${ref.file}", Toast.LENGTH_SHORT).show()
            return false
        }
        // реплика успеха/не-успеха фиксирует сцену как завершённую (отметка + время) —
        // в т.ч. с пульта; сцена при этом не покидается (мастер уходит вручную)
        quest?.tasks?.firstOrNull { t ->
            t.id == currentTaskId && (t.audio.success?.file == ref.file || t.audio.fail?.file == ref.file)
        }?.let { t ->
            if (t.id !in done) {
                done.add(t.id)
                if (sceneStartWall > 0L) {
                    val add = System.currentTimeMillis() - sceneStartWall
                    if (add > 0) sceneTimes.merge(t.id, add, Long::plus)
                }
                sceneStartWall = 0L
                saveProgress()
                renderDash()
            }
        }
        lastPlayed = ref.label
        lastIsBg = false
        playingFile = ref.file
        showReplyText(ref.blocksText ?: ref.label, playing = true)
        renderReplyArea()
        renderDash()
        return engine.playFx(uri)
    }

    private fun playBg(ref: AudioRef) {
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
            row.setTextColor(Color.parseColor(if (opt.signature == selected) GOLD else TX2))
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

    // ---------- Утилиты ----------

    private fun roundBg(fill: String?, stroke: String?, strokeWdp: Float, radiusDp: Float): android.graphics.drawable.GradientDrawable {
        val gd = android.graphics.drawable.GradientDrawable()
        gd.shape = android.graphics.drawable.GradientDrawable.RECTANGLE
        gd.cornerRadius = radiusDp * resources.displayMetrics.density
        gd.setColor(if (fill != null) Color.parseColor(fill) else Color.TRANSPARENT)
        if (stroke != null && strokeWdp > 0f) {
            val w = (strokeWdp * resources.displayMetrics.density).toInt().coerceAtLeast(1)
            gd.setStroke(w, Color.parseColor(stroke))
        }
        return gd
    }
}
