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
}
