package ru.boss.qgm

import org.json.JSONArray
import org.json.JSONObject

/** Ссылка на аудиофайл: имя файла в папке квеста + подпись для кнопки. */
data class AudioRef(val label: String, val file: String)

/** Фоновые дорожки. */
data class BgTracks(
    val calm: AudioRef?,
    val tense: AudioRef?,
    val active: AudioRef?,
)

/** Набор аудио (глобальный для квеста или оверрайд для задания). */
data class AudioSet(
    val hints: List<AudioRef>,
    val stop: List<AudioRef>,
    val success: AudioRef?,
    val fail: AudioRef?,
    val misc: List<AudioRef>,
    val bg: BgTracks,
)

data class Task(
    val id: String,          // "task1", "task2"...
    val num: Int,            // порядковый номер (из JSON или по позиции)
    val name: String,
    val text: String,
    val solution: String?,
    val audio: AudioSet,     // глобальный набор, слитый с оверрайдами задания
)

data class Quest(
    val title: String,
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
                    audio = audio,
                )
            )
        }
        return Quest(
            title = root.optString("title", "Квест"),
            tasks = tasks,
        )
    }

    private fun parseAudioSet(o: JSONObject): AudioSet = AudioSet(
        hints = parseRefs(o.optJSONArray("hints")),
        stop = parseRefs(o.optJSONArray("stop")),
        success = parseRef(o.opt("success")),
        fail = parseRef(o.opt("fail")),
        misc = parseRefs(o.optJSONArray("misc")),
        bg = parseBg(o.optJSONObject("bg") ?: JSONObject()),
    )

    /** Оверрайды задания мерджатся с глобальным набором: не заданное — берётся из глобального. */
    private fun mergeAudio(global: AudioSet, override: JSONObject?): AudioSet {
        if (override == null) return global
        val globalBg = global.bg
        val bgObj = override.optJSONObject("bg")
        val bg = BgTracks(
            calm = if (bgObj != null) parseRef(bgObj.opt("calm")) ?: globalBg.calm else globalBg.calm,
            tense = if (bgObj != null) parseRef(bgObj.opt("tense")) ?: globalBg.tense else globalBg.tense,
            active = if (bgObj != null) parseRef(bgObj.opt("active")) ?: globalBg.active else globalBg.active,
        )
        return AudioSet(
            hints = if (override.has("hints")) parseRefs(override.optJSONArray("hints")) else global.hints,
            stop = if (override.has("stop")) parseRefs(override.optJSONArray("stop")) else global.stop,
            success = if (override.has("success")) parseRef(override.opt("success")) else global.success,
            fail = if (override.has("fail")) parseRef(override.opt("fail")) else global.fail,
            misc = if (override.has("misc")) parseRefs(override.optJSONArray("misc")) else global.misc,
            bg = bg,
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
            else AudioRef(v.optString("label", labelFromFileName(file)), file)
        }
        else -> null
    }

    private fun parseBg(o: JSONObject): BgTracks = BgTracks(
        calm = parseRef(o.opt("calm")),
        tense = parseRef(o.opt("tense")),
        active = parseRef(o.opt("active")),
    )

    private fun labelFromFileName(fileName: String): String =
        fileName.substringBeforeLast('.').replace('_', ' ').replace('-', ' ')
}
