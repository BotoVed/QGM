package ru.boss.qgm

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * Сохранение прогресса: какие задания выполнены.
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

    fun save(folderUri: String, done: Set<String>) {
        val arr = JSONArray()
        done.forEach { arr.put(it) }
        prefs.edit().putString(folderUri, JSONObject().put("done", arr).toString()).apply()
    }

    /** Убрать сохранённый прогресс конкретного квеста (после удаления папки). */
    fun clear(folderUri: String) {
        prefs.edit().remove(folderUri).apply()
    }
}
