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

    fun parse(jsonText: String): Quest {
        val root = JSONObject(jsonText)
        val globalAudio = parseAudioSet(root.optJSONObject("audio") ?: JSONObject())

        val tasksJson = root.optJSONArray("tasks") ?: JSONArray()
        val tasks = ArrayList<Task>(tasksJson.length())
        for (i in 0 until tasksJson.length()) {
            val t = tasksJson.getJSONObject(i)
            val override = t.optJSONObject("audio")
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
        when (val bgVal = override.opt("bg")) {
            // "bg": "tense" — фон по умолчанию сцены (фолбэк — глобальный)
            is String -> defaultBg = listOf("calm", "tense", "active").firstOrNull { it == bgVal.lowercase() }
            is JSONObject -> {
                bg = BgTracks(
                    calm = parseRef(bgVal.opt("calm")) ?: globalBg.calm,
                    tense = parseRef(bgVal.opt("tense")) ?: globalBg.tense,
                    active = parseRef(bgVal.opt("active")) ?: globalBg.active,
                )
            }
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
