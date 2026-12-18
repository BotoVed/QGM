package ru.boss.qgm

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri

/**
 * Звуковой движок квеста.
 * - Один плеер для фона (зациклен, играет, пока не сменён/не остановлен).
 * - Реплики (подсказки, стоп-фразы, успех/неуспех, прочие) поверх фона:
 *   каждая запускает собственный плеер; предыдущая реплика при этом прерывается.
 */
class SoundEngine(private val appContext: Context) {

    private var bgPlayer: MediaPlayer? = null
    private var bgKey: String? = null          // какой файл сейчас на фоне
    private val fxPlayers = ArrayList<MediaPlayer>()
    private var bgVolume = 0.8f

    /** Предпочитаемые устройства вывода: фон и реплики могут идти в разные. */
    @Volatile var bgRoute: android.media.AudioDeviceInfo? = null
    @Volatile var fxRoute: android.media.AudioDeviceInfo? = null

    /** Перенаправить уже играющие плееры (при смене настроек или появлении/пропаже устройства). */
    fun reroute() {
        bgPlayer?.let { runCatching { it.preferredDevice = bgRoute } }
        synchronized(fxPlayers) {
            for (p in fxPlayers) runCatching { p.preferredDevice = fxRoute }
        }
    }

    /** Включить/переключить фон. Повторный вызов с тем же файлом — ничего не делает. */
    fun playBg(file: String, uri: Uri) {
        if (bgKey == file && bgPlayer?.isPlaying == true) return
        stopBg()
        val p = MediaPlayer()
        try {
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            p.setDataSource(appContext, uri)
            p.isLooping = true
            p.setVolume(bgVolume, bgVolume)
            bgRoute?.let { runCatching { p.preferredDevice = it } }
            p.prepare()
            p.start()
            bgPlayer = p
            bgKey = file
        } catch (e: Exception) {
            p.release()
            bgKey = null
        }
    }

    fun stopBg() {
        bgPlayer?.let { p ->
            runCatching { if (p.isPlaying) p.stop() }
            p.release()
        }
        bgPlayer = null
        bgKey = null
    }

    val isBgPlaying: Boolean
        get() = bgPlayer?.isPlaying == true

    val currentBgFile: String?
        get() = bgKey

    /** Реплика поверх фона. Прерывает предыдущую реплику. */
    fun playFx(uri: Uri): Boolean = try {
        stopFx()
        val p = MediaPlayer()
        p.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        p.setDataSource(appContext, uri)
        fxRoute?.let { runCatching { p.preferredDevice = it } }
        p.prepare()
        p.start()
        p.setOnCompletionListener {
            runCatching { p.release() }
            synchronized(fxPlayers) { fxPlayers.remove(p) }
        }
        synchronized(fxPlayers) { fxPlayers.add(p) }
        true
    } catch (e: Exception) {
        false
    }

    /** Остановить все реплики (не трогая фон). */
    fun stopFx() {
        synchronized(fxPlayers) {
            for (p in fxPlayers) {
                runCatching { if (p.isPlaying) p.stop() }
                runCatching { p.release() }
            }
            fxPlayers.clear()
        }
    }

    fun setBgVolume(vol: Float) {
        bgVolume = vol
        bgPlayer?.setVolume(vol, vol)
    }

    /** Полная остановка всего звука. */
    fun stopAll() {
        stopBg()
        stopFx()
    }

    fun release() {
        stopAll()
    }
}
