package ru.boss.qgm

import android.content.Intent
import android.graphics.Color
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.SeekBar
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

    private lateinit var screenPicker: View
    private lateinit var screenMatrix: View
    private lateinit var screenTask: View
    private lateinit var screenSettings: View

    private lateinit var sectionViews: Map<String, LinearLayout>
    private lateinit var railButtons: Map<String, Button>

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
        screenMatrix = findViewById(R.id.screenMatrix)
        screenTask = findViewById(R.id.screenTask)
        screenSettings = findViewById(R.id.screenSettings)

        sectionViews = mapOf(
            "bg" to findViewById(R.id.sectionBg),
            "hints" to findViewById(R.id.sectionHints),
            "stops" to findViewById(R.id.sectionStops),
            "fx" to findViewById(R.id.sectionFx),
            "verdict" to findViewById(R.id.sectionVerdict),
        )
        railButtons = mapOf(
            "bg" to findViewById(R.id.railBg),
            "hints" to findViewById(R.id.railHints),
            "stops" to findViewById(R.id.railStops),
            "fx" to findViewById(R.id.railFx),
            "verdict" to findViewById(R.id.railVerdict),
        )
        railButtons.forEach { (id, btn) -> btn.setOnClickListener { activateSection(id) } }
        findViewById<Button>(R.id.railMute).setOnClickListener { engine.stopFx() }

        findViewById<Button>(R.id.btnPickFolder).setOnClickListener { pickFolder() }
        findViewById<Button>(R.id.btnImportZip).setOnClickListener { pickZip() }
        findViewById<Button>(R.id.btnChangeFolder).setOnClickListener { engine.stopAll(); pickFolder() }
        findViewById<Button>(R.id.btnSettings).setOnClickListener { showSettings() }
        findViewById<Button>(R.id.btnSettingsBack).setOnClickListener { showMatrix() }
        findViewById<Button>(R.id.btnTaskDone).setOnClickListener { onTaskDone() }
        findViewById<Button>(R.id.btnTaskBack).setOnClickListener { showMatrix() }
        findViewById<Button>(R.id.btnTestBg).setOnClickListener { testSound(isBg = true) }
        findViewById<Button>(R.id.btnTestVoice).setOnClickListener { testSound(isBg = false) }

        activateSection("bg")
        restoreLastFolder()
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
        if (mapped != null && screenTask.visibility == View.VISIBLE) {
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
        playFx(ref)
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
        engine.release()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            screenSettings.visibility == View.VISIBLE -> showMatrix()
            screenTask.visibility == View.VISIBLE -> showMatrix()
            else -> super.onBackPressed()
        }
    }

    // ---------- Экраны ----------

    private fun allScreens() = listOf(screenPicker, screenMatrix, screenTask, screenSettings)

    private fun showScreen(v: View) {
        allScreens().forEach { it.visibility = if (it == v) View.VISIBLE else View.GONE }
    }

    private fun showPicker() {
        showScreen(screenPicker)
        if (rootDoc != null) renderPicker()
    }
    private fun showMatrix() {
        showScreen(screenMatrix)
        renderMatrix()
    }
    private fun showSettings() {
        showScreen(screenSettings)
        renderSettings()
        renderKeys()
    }

    private fun activateSection(id: String) {
        railButtons.forEach { (rid, btn) ->
            btn.isSelected = rid == id
            btn.setTextColor(if (rid == id) Color.parseColor("#E8ECF1") else Color.parseColor("#6E7B88"))
        }
        sectionViews.forEach { (sid, v) -> v.visibility = if (sid == id) View.VISIBLE else View.GONE }
    }

    // ---------- Выбор папки / пикер квестов ----------

    private fun restoreLastFolder() {
        val last = getSharedPreferences("prefs", MODE_PRIVATE).getString(PREF_LAST_FOLDER, null)
        if (last != null && openRoot(Uri.parse(last))) {
            // если в корне лежит quest.json напрямую (старое поведение) — сразу открываем
            if (store.hasQuestJson()) loadQuest() else renderPicker()
        } else {
            showPicker()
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
                    if (store.hasQuestJson()) loadQuest() else renderPicker()
                } else {
                    showPicker()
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
        rootDoc = DocumentFile.fromTreeUri(this, uri)
        true
    } catch (e: Exception) {
        false
    }

    private fun loadQuest() {
        engine.stopAll()
        quest = store.loadQuest()
        if (quest == null || quest!!.tasks.isEmpty()) {
            showPicker()
            findViewById<TextView>(R.id.tvPickerHint).text =
                "quest.json не читается или не содержит заданий.\nПроверьте формат (см. README)."
            return
        }
        val folder = activeQuestUri
            ?: getSharedPreferences("prefs", MODE_PRIVATE).getString(PREF_LAST_FOLDER, "")!!
        done = progress.loadDone(folder)
        showMatrix()
    }

    // ---------- Пикер: список квестов + импорт ZIP ----------

    private fun renderPicker() {
        val root = rootDoc ?: return
        val list = findViewById<LinearLayout>(R.id.listQuests)
        list.removeAllViews()
        val hint = findViewById<TextView>(R.id.tvPickerHint)
        hint.text = "Квесты в выбранной папке:"

        val quests = QuestStore.questFoldersIn(root)
        if (quests.isEmpty()) {
            val tv = TextView(this)
            tv.text = "Пока пусто. Импортируйте zip с квестом (quest.json + аудио)\nили скопируйте папку квеста сюда."
            tv.setTextColor(Color.parseColor("#5E6B78"))
            tv.setPadding(0, 24, 0, 24)
            list.addView(tv)
        }
        for (qf in quests) {
            val b = MaterialButton(this)
            b.text = "▶  " + (qf.name ?: "квест")
            b.isAllCaps = false
            b.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            b.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#1B2127"))
            b.setTextColor(Color.parseColor("#D7DEE5"))
            val dp = resources.displayMetrics.density
            b.setPadding((14 * dp).toInt(), (14 * dp).toInt(), (14 * dp).toInt(), (14 * dp).toInt())
            b.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = (6 * dp).toInt()
            }
            b.setOnClickListener { openQuestFolder(qf) }
            list.addView(b)
        }
    }

    private fun openQuestFolder(dir: DocumentFile) {
        engine.stopAll()
        store.openDoc(dir)
        activeQuestUri = dir.uri.toString()
        loadQuest()
    }

    /** Распаковать zip в новую подпапку корня; подпапка = имя zip. */
    private fun importZip(zipUri: Uri) {
        val root = rootDoc
        if (root == null) {
            Toast.makeText(this, "Сначала выберите папку для квестов", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val zipName = queryDisplayName(zipUri) ?: "quest.zip"
            val base = zipName.removeSuffix(".zip").removeSuffix(".ZIP").ifBlank { "quest" }
            var dirName = base
            var n = 2
            while (root.findDir(dirName) != null) dirName = "$base ($n)"; n++
            val target = root.createDirectory(dirName)
                ?: throw IllegalStateException("Не удалось создать подпапку $dirName")

            val stream: InputStream = contentResolver.openInputStream(zipUri)
                ?: throw IllegalStateException("Не удалось открыть zip")
            var count = 0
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
            Toast.makeText(this, "Импортировано файлов: $count", Toast.LENGTH_SHORT).show()
            renderPicker()
            // сразу открываем импортированный квест, если в нём есть quest.json
            if (target.findFile("quest.json") != null) openQuestFolder(target)
            else renderPicker()
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка импорта: ${e.message}", Toast.LENGTH_LONG).show()
        }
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

    // ---------- Матрица заданий ----------

    private fun renderMatrix() {
        val q = quest ?: return
        val grid = findViewById<GridLayout>(R.id.gridTasks)
        grid.removeAllViews()
        val gap = (resources.displayMetrics.density * 6).toInt()

        // Порядок фиксированный, как в квесте; выполненные помечаются ✔ на месте.
        val ordered = q.tasks.sortedBy { it.num }
        ordered.forEach { task ->
            val b = MaterialButton(this)
            b.text = if (task.id in done) "✔ ${task.num}. ${task.name}" else "${task.num}. ${task.name}"
            b.isAllCaps = false
            b.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            b.setTextColor(Color.parseColor(if (task.id in done) "#5E6B78" else "#D7DEE5"))
            b.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#1B2127"))
            b.layoutParams = GridLayout.LayoutParams().apply {
                width = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(gap, gap, gap, gap)
            }
            b.setOnClickListener { showTask(task) }
            grid.addView(b)
        }
        val left = q.tasks.count { it.id !in done }
        findViewById<TextView>(R.id.tvMatrixSub).text =
            "${q.tasks.size} заданий · ${done.size} выполнено"
    }

    // ---------- Экран задания ----------

    private fun showTask(task: Task) {
        currentTaskId = task.id
        showScreen(screenTask)
        findViewById<TextView>(R.id.tvTaskName).text = "${task.num}. ${task.name}"
        findViewById<TextView>(R.id.tvTaskText).text = task.text
        val sol = findViewById<TextView>(R.id.tvTaskSolution)
        sol.text = task.solution ?: ""
        sol.visibility = if (task.solution != null) View.VISIBLE else View.GONE
        renderAudioButtons(task.audio)
        activateSection("bg")
    }

    private fun renderAudioButtons(audio: AudioSet) {
        fun fill(container: LinearLayout, items: List<Pair<String, AudioRef>>, play: (AudioRef) -> Boolean) {
            container.removeAllViews()
            items.forEach { (label, ref) ->
                val b = Button(this)
                b.text = label
                styleAudioButton(b)
                b.setOnClickListener { play(ref) }
                container.addView(b, linearParams())
            }
        }

        val bgBtns = listOfNotNull(
            audio.bg.calm?.let { "🌙  ${it.label}" to it },
            audio.bg.tense?.let { "⚡  ${it.label}" to it },
            audio.bg.active?.let { "🔥  ${it.label}" to it },
        )
        val bgContainer = sectionViews["bg"]!!
        bgContainer.removeAllViews()

        // громкость фона — первая строка секции
        val volRow = LinearLayout(this)
        volRow.orientation = LinearLayout.HORIZONTAL
        volRow.gravity = Gravity.CENTER_VERTICAL
        volRow.setPadding(0, (4 * resources.displayMetrics.density).toInt(), 0, (10 * resources.displayMetrics.density).toInt())
        val tv = TextView(this)
        tv.text = "Громкость фона"
        tv.setTextColor(Color.parseColor("#6E7B88"))
        tv.textSize = 12f
        val seek = SeekBar(this)
        seek.max = 100
        seek.progress = 80
        seek.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = (10 * resources.displayMetrics.density).toInt()
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, v: Int, fromUser: Boolean) { engine.setBgVolume(v / 100f) }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        volRow.addView(tv)
        volRow.addView(seek)
        bgContainer.addView(volRow)

        val offBtn = Button(this)
        offBtn.text = "⏹  Фон — выкл"
        styleAudioButton(offBtn)
        offBtn.setOnClickListener { engine.stopBg() }
        bgContainer.addView(offBtn, linearParams())
        bgBtns.forEach { (label, ref) ->
            val b = Button(this)
            b.text = label
            styleAudioButton(b)
            b.setOnClickListener {
                val uri = store.resolve(ref.file) ?: return@setOnClickListener
                engine.playBg(ref.file, uri)
            }
            bgContainer.addView(b, linearParams())
        }

        fill(sectionViews["hints"]!!, audio.hints.map { "💡  ${it.label}" to it }) { playFx(it) }
        fill(sectionViews["stops"]!!, audio.stop.map { "✋  ${it.label}" to it }) { playFx(it) }
        fill(sectionViews["fx"]!!, audio.misc.map { "▶  ${it.label}" to it }) { playFx(it) }

        val verdict = sectionViews["verdict"]!!
        verdict.removeAllViews()
        audio.success?.let { ref ->
            val b = Button(this)
            b.text = "🎉  ${ref.label}"
            styleAudioButton(b)
            b.setTextColor(Color.parseColor("#9DC9A8"))
            b.setOnClickListener { playFx(ref) }
            verdict.addView(b, linearParams())
        }
        audio.fail?.let { ref ->
            val b = Button(this)
            b.text = "✕  ${ref.label}"
            styleAudioButton(b)
            b.setTextColor(Color.parseColor("#D69E9E"))
            b.setOnClickListener { playFx(ref) }
            verdict.addView(b, linearParams())
        }
    }

    private fun styleAudioButton(b: Button) {
        b.isAllCaps = false
        b.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        b.background = this.getDrawable(R.drawable.rail_btn)
        b.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#1B2127"))
        b.setTextColor(Color.parseColor("#C4CDD6"))
        val dp = resources.displayMetrics.density
        b.setPadding((14 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
    }

    private fun linearParams(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = (8 * resources.displayMetrics.density).toInt() }

    private fun playFx(ref: AudioRef): Boolean {
        val uri = store.resolve(ref.file) ?: return false
        return engine.playFx(uri)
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
            row.background = this.getDrawable(R.drawable.rail_btn)
            row.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#171C21"))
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

    private fun testSound(isBg: Boolean) {
        val q = quest
        if (isBg) {
            val ref = q?.tasks?.firstOrNull { it.audio.bg.calm != null }?.audio?.bg?.calm
                ?: AudioRef("тест фона", "bg_calm.mp3")
            val uri = store.resolve(ref.file)
            if (uri != null) engine.playBg(ref.file, uri)
            else Toast.makeText(this, "Нет файла фона в папке квеста", Toast.LENGTH_SHORT).show()
        } else {
            val ref = q?.tasks?.firstOrNull { it.audio.hints.isNotEmpty() }?.audio?.hints?.first()
                ?: q?.tasks?.firstOrNull { it.audio.misc.isNotEmpty() }?.audio?.misc?.first()
            if (ref != null) {
                val uri = store.resolve(ref.file)
                if (uri != null) engine.playFx(uri)
                else Toast.makeText(this, "Файл не найден в папке квеста", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "В квесте нет реплик для проверки", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ---------- Завершение задания ----------

    private fun onTaskDone() {
        val id = currentTaskId ?: return
        done.add(id)
        val folder = getSharedPreferences("prefs", MODE_PRIVATE).getString(PREF_LAST_FOLDER, "")!!
        progress.save(folder, done)
        engine.stopAll()
        showMatrix()
    }
}
