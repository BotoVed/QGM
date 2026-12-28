package ru.boss.qgm

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * Сохранение прогресса: какие задания выполнены + время по сценам (мс).
 * Ключ — uri выбранной папки, чтобы разные квесты не путались.
 */
class ProgressStore(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences("quest_progress", Context.MODE_PRIVATE)

    fun loadDone(folderUri: String): MutableSet<String> {
        val s = prefs.getString(folderUri, null) ?: return HashSet()
        val arr = JSONObject(s).optJSONArray("done") ?: JSONArray()
        val out = HashSet<String>()
        for (i in 0 until arr.length()) out.add(arr.getString(i))
        return out
    }

    /** Время по сценам: taskId -> миллисекунды (сумма всех заходов в сцену). */
    fun loadSceneTimes(folderUri: String): MutableMap<String, Long> {
        val s = prefs.getString(folderUri, null) ?: return HashMap()
        val obj = JSONObject(s).optJSONObject("times") ?: return HashMap()
        val out = HashMap<String, Long>()
        for (key in obj.keys()) out[key] = obj.optLong(key, 0L)
        return out
    }

    fun save(folderUri: String, done: Set<String>, sceneTimes: Map<String, Long>) {
        val arr = JSONArray()
        done.forEach { arr.put(it) }
        val times = JSONObject()
        sceneTimes.forEach { (k, v) -> times.put(k, v) }
        prefs.edit()
            .putString(folderUri, JSONObject().put("done", arr).put("times", times).toString())
            .apply()
    }

    /** Убрать сохранённый прогресс конкретного квеста (после удаления папки). */
    fun clear(folderUri: String) {
        prefs.edit().remove(folderUri).apply()
    }

    // ---------- Состояние сессии (переживает убитый процесс) ----------

    /** Снапшот таймера/стадии квеста. elapsed — накопленное (без текущего бега), running — идёт ли отсчёт. */
    fun saveSession(folderUri: String, started: Boolean, running: Boolean, stopped: Boolean, elapsed: Long, taskId: String?) {
        prefs.edit()
            .putString(folderUri + ":session", JSONObject()
                .put("started", started)
                .put("running", running)
                .put("stopped", stopped)
                .put("elapsed", elapsed)
                .put("taskId", taskId ?: "")
                .toString())
            .apply()
    }

    /** null — сессии не было (или это был чистый старт без идущего квеста). */
    fun loadSession(folderUri: String): Session? {
        val s = prefs.getString(folderUri + ":session", null) ?: return null
        val o = JSONObject(s)
        if (!o.optBoolean("started")) return null
        return Session(
            running = o.optBoolean("running"),
            stopped = o.optBoolean("stopped"),
            elapsed = o.optLong("elapsed", 0L),
            taskId = o.optString("taskId").ifEmpty { null },
        )
    }

    data class Session(val running: Boolean, val stopped: Boolean, val elapsed: Long, val taskId: String?)
}
