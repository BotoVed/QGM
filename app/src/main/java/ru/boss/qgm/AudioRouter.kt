package ru.boss.qgm

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/**
 * Список аудиовыходов (динамики, проводные, Bluetooth) + выбор устройства
 * отдельно для фона и для реплик. Выбор сохраняется по сигнатуре
 * "тип:имя", т.к. числовой id устройства живёт только в рамках сессии.
 */
class AudioRouter(context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val prefs = context.getSharedPreferences("audio_routing", Context.MODE_PRIVATE)

    data class DeviceOption(
        val signature: String,      // "" = как в системе
        val name: String,
        val subtitle: String?,
    )

    fun listOutputs(): List<DeviceOption> {
        val out = ArrayList<DeviceOption>()
        out.add(DeviceOption("", "Как в системе", "по умолчанию"))
        for (d in audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            val type = typeLabel(d.type)
            val name = d.productName?.toString()?.takeIf { it.isNotBlank() } ?: type
            val sub = when {
                d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth"
                d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET -> "провод"
                d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "встроенный"
                else -> null
            }
            out.add(DeviceOption("${d.type}:${name}", name, sub))
        }
        // дедуп по сигнатуре
        return out.distinctBy { it.signature }
    }

    private fun typeLabel(t: Int): String = when (t) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Динамики"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Проводные наушники"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Проводная гарнитура"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth-устройство"
        else -> "Аудиовыход"
    }

    /** Найти текущее подключённое устройство по сохранённой сигнатуре. */
    fun resolve(signature: String): AudioDeviceInfo? {
        if (signature.isEmpty()) return null
        val (typeStr, _) = signature.split(":", limit = 2).let { if (it.size == 2) it else listOf(it[0], "") }
        val type = typeStr.toIntOrNull() ?: return null
        val name = signature.substringAfter(':')
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.type == type && (it.productName?.toString() ?: "") == name
        }
    }

    fun selectedSignature(isBg: Boolean): String =
        prefs.getString(if (isBg) "bg_device" else "voice_device", "") ?: ""

    fun select(isBg: Boolean, signature: String) {
        prefs.edit().putString(if (isBg) "bg_device" else "voice_device", signature).apply()
    }
}
