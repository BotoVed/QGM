package ru.boss.qgm

import org.json.JSONArray
import org.json.JSONObject

/** Ссылка на аудиофайл: имя файла в папке квеста + подпись для кнопки. */
data class AudioRef(val label: String, val file: String, val blocksText: String? = null)

/** Фоновые дорожки. */
data class BgTracks(
    val calm: AudioRef?,
    val tense: AudioRef?,
    val active: AudioRef?,
)

/** Пункт чеклиста подготовки. */
data class PrepItem(val text: String, val hint: String?)

/** Набор аудио (глобальный для квеста или оверрайд для задания). */
data class AudioSet(
    val hints: List<AudioRef>,
    val stop: List<AudioRef>,
    val success: AudioRef?,
    val fail: AudioRef?,
    val misc: List<AudioRef>,
    val bg: BgTracks,
    val intro: AudioRef?,          // вступление сцены (озвучивается на старте, можно повторить)
    val free: List<AudioRef>,      // 0–3 свободные реплики сцены
    val defaultBg: String?,        // фон по умолчанию сцены: "calm" | "tense" | "active"
)

data class Task(
    val id: String,          // "task1", "task2"...
    val num: Int,            // порядковый номер (из JSON или по позиции)
    val name: String,
    val text: String,
    val solution: String?,
    val master: String?,     // инструкция для мастера (вкладка «Мастеру»)
    val audio: AudioSet,     // глобальный набор, слитый с оверрайдами задания
)

data class Quest(
    val title: String,
    val cover: String?,            // файл-постер для плитки/инфо
    val description: String?,      // описание для карточки
    val durationMin: Int?,         // метка длительности
    val players: String?,          // метка игроков
    val prep: List<PrepItem>,      // чеклист подготовки перед стартом
    val audio: AudioSet,           // глобальный набор
    val tasks: List<Task>,
)

object QuestParser {

    /** Ошибка разбора с путём поля (для валидации v2): "tasks[2].audio.bg: …" */
    class ValidationException(message: String) : Exception(message)

    private class VCtx {
        val errors = ArrayList<String>()
        fun err(path: String, msg: String) { errors.add("$path: $msg") }
        fun hasErrors() = errors.isNotEmpty()
        fun summary() = errors.joinToString("; ")
    }

    private val KNOWN_BG_KEYS = setOf("calm", "tense", "active")

    private fun isBadPath(p: String) =
        p.isEmpty() || p.startsWith('/') || p.contains("..") || p.contains(':') || p.contains("\\\\") ||
            android.util.Patterns.WEB_URL.matcher(p).matches()

    private fun checkRef(v: JSONObject?, path: String, ctx: VCtx) {
        if (v == null) return
        val file = v.optString("file", "")
        if (isBadPath(file)) ctx.err(path, "некорректный путь файла: '$file'")
        if (v.optString("label", "").isEmpty()) ctx.err(path, "пустой label")
    }

    private fun checkAudioSet(o: JSONObject?, path: String, ctx: VCtx) {
        if (o == null) return
        for (key in listOf("intro", "success", "fail")) {
            val v = o.opt(key) ?: continue
            when (v) {
                is JSONObject -> checkRef(v, "$path.$key", ctx)
                JSONObject.NULL -> {}
                else -> ctx.err("$path.$key", "ожидается объект или null")
            }
        }
        for (key in listOf("hints", "stop", "misc", "free")) {
            val arr = o.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val v = arr.get(i)
                if (v is JSONObject) checkRef(v, "$path.$key[$i]", ctx)
                else ctx.err("$path.$key[$i]", "ожидается объект")
            }
        }
        val bg = o.opt("bg") ?: return
        when (bg) {
            is String -> if (bg.lowercase() !in KNOWN_BG_KEYS) ctx.err("$path.bg", "селектор должен быть calm|tense|active, а не '$bg'")
            is JSONObject -> {
                for (k in bg.keys()) if (k !in KNOWN_BG_KEYS) ctx.err("$path.bg", "неизвестный ключ '$k'")
                for (k in KNOWN_BG_KEYS) bg.optJSONObject(k)?.let { checkRef(it, "$path.bg.$k", ctx) }
            }
            JSONObject.NULL -> {}
            else -> ctx.err("$path.bg", "ожидается строка-селектор, объект-карта или null")
        }
    }

    fun parse(jsonText: String): Quest {
        val root = JSONObject(jsonText)
        // версия формата: 2 — ожидаемая; отсутствует — допускаем (наследие v1); другое число — понятная ошибка
        if (root.has("formatVersion")) {
            val ver = root.optInt("formatVersion", -1)
            if (ver != 2) throw ValidationException("Неизвестная версия формата квеста: $ver (ожидается 2)")
        }
        val ctx = VCtx()
        if (root.optString("title", "").isEmpty()) ctx.err("title", "пустой title")
        checkAudioSet(root.optJSONObject("audio"), "audio", ctx)
        val globalAudio = parseAudioSet(root.optJSONObject("audio") ?: JSONObject())

        val tasksJson = root.optJSONArray("tasks") ?: JSONArray()
        if (tasksJson.length() == 0) ctx.err("tasks", "пустой список заданий")
        val tasks = ArrayList<Task>(tasksJson.length())
        for (i in 0 until tasksJson.length()) {
            val t = tasksJson.getJSONObject(i)
            val override = t.optJSONObject("audio")
            if (t.optString("name", "").isEmpty()) ctx.err("tasks[$i].name", "пустое name")
            if (t.optString("text", "").isEmpty()) ctx.err("tasks[$i].text", "пустой text")
            checkAudioSet(override, "tasks[$i].audio", ctx)
            val audio = mergeAudio(globalAudio, override)
            tasks.add(
                Task(
                    id = "task${i + 1}",
                    num = if (t.has("num") && t.get("num") is Int) t.getInt("num") else i + 1,
                    name = t.optString("name", "Задание ${i + 1}"),
                    text = t.optString("text", ""),
                    solution = t.optString("solution", "").takeIf { it.isNotEmpty() },
                    master = t.optString("master", "").takeIf { it.isNotEmpty() },
                    audio = audio,
                )
            )
        }
        if (ctx.hasErrors()) throw ValidationException(ctx.summary())
        return Quest(
            title = root.optString("title", "Квест"),
            cover = root.optString("cover", "").takeIf { it.isNotEmpty() },
            description = root.optString("description", "").takeIf { it.isNotEmpty() },
            durationMin = root.optInt("durationMin", 0).takeIf { it > 0 },
            players = root.optString("players", "").takeIf { it.isNotEmpty() },
            prep = parsePrep(root.optJSONArray("prep")),
            audio = globalAudio,
            tasks = tasks,
        )
    }

    private fun parsePrep(arr: JSONArray?): List<PrepItem> {
        if (arr == null) return emptyList()
        val out = ArrayList<PrepItem>(arr.length())
        for (i in 0 until arr.length()) {
            when (val v = arr.get(i)) {
                is String -> out.add(PrepItem(v, null))
                is JSONObject -> {
                    val text = v.optString("text", "")
                    if (text.isNotEmpty()) out.add(PrepItem(text, v.optString("hint", "").takeIf { it.isNotEmpty() }))
                }
            }
        }
        return out
    }

    private fun parseAudioSet(o: JSONObject): AudioSet = AudioSet(
        hints = parseRefs(o.optJSONArray("hints")),
        stop = parseRefs(o.optJSONArray("stop")),
        success = parseRef(o.opt("success")),
        fail = parseRef(o.opt("fail")),
        misc = parseRefs(o.optJSONArray("misc")),
        bg = parseBg(o.optJSONObject("bg") ?: JSONObject()),
        intro = parseRef(o.opt("intro")),
        free = parseRefs(o.optJSONArray("free")),
        defaultBg = null,
    )

    /** Оверрайды задания мерджатся с глобальным набором: не заданное — берётся из глобального. */
    private fun mergeAudio(global: AudioSet, override: JSONObject?): AudioSet {
        if (override == null) return global
        val globalBg = global.bg
        var bg = globalBg
        var defaultBg: String? = null
        // "bg": null — явное отключение фона (не наследовать глобальный);
        // на Android JSONObject.NULL — обычный Object, поэтому проверяем isNull()
        if (override.isNull("bg")) {
            bg = BgTracks(null, null, null)
        } else when (val bgVal = override.opt("bg")) {
            // "bg": "tense" — фон по умолчанию сцены (фолбэк — глобальный)
            is String -> defaultBg = listOf("calm", "tense", "active").firstOrNull { it == bgVal.lowercase() }
            is JSONObject -> bg = BgTracks(
                calm = parseRef(bgVal.opt("calm")) ?: globalBg.calm,
                tense = parseRef(bgVal.opt("tense")) ?: globalBg.tense,
                active = parseRef(bgVal.opt("active")) ?: globalBg.active,
            )
        }
        return AudioSet(
            hints = if (override.has("hints")) parseRefs(override.optJSONArray("hints")) else global.hints,
            stop = if (override.has("stop")) parseRefs(override.optJSONArray("stop")) else global.stop,
            success = if (override.has("success")) parseRef(override.opt("success")) else global.success,
            fail = if (override.has("fail")) parseRef(override.opt("fail")) else global.fail,
            misc = if (override.has("misc")) parseRefs(override.optJSONArray("misc")) else global.misc,
            bg = bg,
            intro = if (override.has("intro")) parseRef(override.opt("intro")) else global.intro,
            free = if (override.has("free")) parseRefs(override.optJSONArray("free")) else global.free,
            defaultBg = defaultBg,
        )
    }

    /** Элемент может быть строкой ("h1.mp3") или объектом {"file": "...", "label": "..."}. */
    private fun parseRefs(arr: JSONArray?): List<AudioRef> {
        if (arr == null) return emptyList()
        val out = ArrayList<AudioRef>(arr.length())
        for (i in 0 until arr.length()) {
            parseRef(arr.get(i))?.let { out.add(it) }
        }
        return out
    }

    private fun parseRef(v: Any?): AudioRef? = when (v) {
        null -> null
        is String -> AudioRef(labelFromFileName(v), v)
        is JSONObject -> {
            val file = v.optString("file", "")
            if (file.isEmpty()) null
            else AudioRef(
                label = v.optString("label", labelFromFileName(file)),
                file = file,
                blocksText = parseBlocksText(v.optJSONArray("blocks")),
            )
        }
        else -> null
    }

    /** blocks: [{"text": ...}, ...] (mood и прочее игнорируем) → тексты через \\n; пусто → null. */
    private fun parseBlocksText(arr: JSONArray?): String? {
        if (arr == null) return null
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val el = arr.optJSONObject(i) ?: continue
            val text = el.optString("text", "")
            if (text.isNotEmpty()) out.add(text)
        }
        return out.joinToString("\\n").takeIf { it.isNotEmpty() }
    }

    private fun parseBg(o: JSONObject): BgTracks = BgTracks(
        calm = parseRef(o.opt("calm"))?.withBgLabel("Спокойный фон"),
        tense = parseRef(o.opt("tense"))?.withBgLabel("Тревожный фон"),
        active = parseRef(o.opt("active"))?.withBgLabel("Активный фон"),
    )

    /** Для фоновой дорожки без явной подписи — человекочитаемое название по ключу. */
    private fun AudioRef.withBgLabel(friendly: String): AudioRef =
        if (label == labelFromFileName(file)) copy(label = friendly) else this

    private fun labelFromFileName(fileName: String): String =
        fileName.substringBeforeLast('.').replace('_', ' ').replace('-', ' ')
}
