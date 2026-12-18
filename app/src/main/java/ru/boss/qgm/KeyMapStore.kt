package ru.boss.qgm

import android.content.Context
import org.json.JSONObject

/**
 * Привязки кнопок BT-клавиатуры/пульта к действиям в сцене.
 * Хранится JSON {"<keyCode>": "<action>"}; action: hint1..hint3, stop1..stop3, success, fail.
 */
class KeyMapStore(context: Context) {

    private val prefs = context.getSharedPreferences("key_map", Context.MODE_PRIVATE)

    companion object {
        const val HINT1 = "hint1"
        const val HINT2 = "hint2"
        const val HINT3 = "hint3"
        const val STOP1 = "stop1"
        const val STOP2 = "stop2"
        const val STOP3 = "stop3"
        const val SUCCESS = "success"
        const val FAIL = "fail"

        val ACTIONS = listOf(
            HINT1, HINT2, HINT3,
            STOP1, STOP2, STOP3,
            SUCCESS, FAIL,
        )
    }

    private fun load(): MutableMap<Int, String> {
        val obj = JSONObject(prefs.getString("map", "{}") ?: "{}")
        val out = mutableMapOf<Int, String>()
        for (k in obj.keys()) out[k.toInt()] = obj.getString(k)
        return out
    }

    private fun save(map: Map<Int, String>) {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k.toString(), v) }
        prefs.edit().putString("map", obj.toString()).apply()
    }

    fun all(): Map<Int, String> = load()

    /** Привязать кнопку к действию (старую привязку этой кнопки и этого действия снимаем). */
    fun bind(action: String, keyCode: Int) {
        val map = load().toMutableMap()
        map.values.removeAll { it == action }
        map[keyCode] = action
        save(map)
    }

    fun actionFor(keyCode: Int): String? = load()[keyCode]

    fun clearFor(action: String) {
        val map = load().toMutableMap()
        map.values.removeAll { it == action }
        save(map)
    }

    /** Человекочитаемое имя клавиши: "KEYCODE_PAGE_DOWN" -> "PAGE DOWN". */
    fun keyName(keyCode: Int): String =
        android.view.KeyEvent.keyCodeToString(keyCode)
            .removePrefix("KEYCODE_").replace('_', ' ')
}
