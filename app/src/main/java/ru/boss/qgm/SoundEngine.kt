package ru.boss.qgm

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.util.Log
import java.util.concurrent.Executors

/**
 * Звуковой движок квеста.
 * - Один плеер для фона (зациклен, играет, пока не сменён/не остановлен).
 * - Реплики поверх фона: каждая — свой плеер; предыдущая реплика прерывается.
 * Вся работа с MediaPlayer (prepare/release — потенциально блокирующие) уходит
 * в фоновый однопоточный исполнитель, чтобы не замораживать UI-поток.
 */
class SoundEngine(private val appContext: Context) {

    private val executor = Executors.newSingleThreadExecutor()

    @Volatile private var bgKey: String? = null
    @Volatile private var bgPlaying = false
    @Volatile private var bgVolume = 0.8f
    /** Текущая громкость фона (0–1) — для пульта-колесика. */
    @Volatile var bgVolumeValue: Float = bgVolume
        private set
    private var bgPlayer: MediaPlayer? = null          // трогаем только на executor
    private val fxPlayers = ArrayList<MediaPlayer>()   // только на executor

    /** Одноразовый колбэк завершения fx-дорожки (например, успех на «Дальше»). */
    @Volatile var onFxComplete: (() -> Unit)? = null
    /** Конец ЛЮБОЙ fx-реплики (для UI: сброс «ИГРАЕТ»); не путать с onFxComplete («Дальше»). */
    @Volatile var onFxEnded: (() -> Unit)? = null

    /** Предпочитаемые устройства вывода: фон и реплики могут идти в разные. */
    @Volatile var bgRoute: android.media.AudioDeviceInfo? = null
    @Volatile var fxRoute: android.media.AudioDeviceInfo? = null

    /** Перенаправить уже играющие плееры (при смене настроек или появлении/пропаже устройства). */
    fun reroute() {
        executor.execute {
            bgPlayer?.let { runCatching { it.preferredDevice = bgRoute } }
            for (p in fxPlayers) runCatching { p.preferredDevice = fxRoute }
        }
    }

    /** Включить/переключить фон. Повторный вызов с тем же файлом — ничего не делает. */
    fun playBg(file: String, uri: Uri) {
        if (bgKey == file && bgPlaying) return
        bgKey = file
        executor.execute {
            stopBgInternal()
            if (bgKey != file) return@execute   // пока готовили, выбрали другой фон
            val p = MediaPlayer()
            try {
                // Непрерывное воспроизведение при выключенном экране (partial wake lock).
                p.setWakeMode(appContext, android.os.PowerManager.PARTIAL_WAKE_LOCK)
                p.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                p.setDataSource(appContext, uri)
                p.isLooping = true   // фон зациклен до ручной смены/стопа
                p.setVolume(bgVolume, bgVolume)
                bgRoute?.let { runCatching { p.preferredDevice = it } }
                val t0 = System.currentTimeMillis()
                p.prepare()
                val ms = System.currentTimeMillis() - t0
                if (ms > 300) Log.w("QGM", "bg prepare took ${ms}ms")
                p.start()
                bgPlayer = p
                bgPlaying = true
            } catch (e: Exception) {
                runCatching { p.release() }
                if (bgKey == file) { bgKey = null; bgPlaying = false }
            }
        }
    }

    fun stopBg() {
        bgKey = null
        bgPlaying = false
        executor.execute { stopBgInternal() }
    }

    /** Пауза фона с того же места. */
    fun bgPause() {
        bgPlaying = false
        executor.execute { bgPlayer?.let { runCatching { if (it.isPlaying) it.pause() } } }
    }

    /** Продолжить паузированный фон. */
    fun bgResume() {
        if (bgKey == null || bgPlaying) return
        executor.execute {
            bgPlayer?.let {
                runCatching { it.start() }
                bgPlaying = true
            }
        }
    }

    private fun stopBgInternal() {
        bgPlayer?.let { p ->
            runCatching { if (p.isPlaying) p.stop() }
            runCatching { p.release() }
        }
        bgPlayer = null
    }

    val isBgPlaying: Boolean
        get() = bgPlaying

    val currentBgFile: String?
        get() = bgKey

    /** Реплика поверх фона. Прерывает предыдущую реплику. */
    fun playFx(uri: Uri): Boolean {
        executor.execute {
            stopFxInternal()
            val p = MediaPlayer()
            try {
                p.setWakeMode(appContext, android.os.PowerManager.PARTIAL_WAKE_LOCK)
                p.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                p.setDataSource(appContext, uri)
                fxRoute?.let { runCatching { p.preferredDevice = it } }
                val t0 = System.currentTimeMillis()
                p.prepare()
                val ms = System.currentTimeMillis() - t0
                if (ms > 300) Log.w("QGM", "fx prepare took ${ms}ms")
                p.start()
                p.setOnCompletionListener {
                    runCatching { p.release() }
                    fxPlayers.remove(p)
                    onFxEnded?.let { cb -> cb() }
                    onFxComplete?.let { cb ->
                        onFxComplete = null
                        cb()
                    }
                }
                fxPlayers.add(p)
            } catch (e: Exception) {
                runCatching { p.release() }
            }
        }
        return true
    }

    /** Остановить все реплики (не трогая фон). */
    fun stopFx() {
        executor.execute { stopFxInternal() }
    }

    private fun stopFxInternal() {
        // ВАЖНО: onFxComplete здесь НЕ сбрасываем — stopFx() асинхронный, и сброс тут
        // стирал бы колбэк, уже установленный вызывающим кодом (гонка на «Дальше»).
        for (p in fxPlayers) {
            runCatching { if (p.isPlaying) p.stop() }
            runCatching { p.release() }
        }
        fxPlayers.clear()
    }

    fun setBgVolume(vol: Float) {
        bgVolume = vol
        bgVolumeValue = vol
        executor.execute { bgPlayer?.setVolume(vol, vol) }
    }

    /** Полная остановка всего звука. */
    fun stopAll() {
        onFxComplete = null   // ■ Стоп/рестарт: подвешенный «Дальше» не должен сработать от чужого fx
        stopBg()
        stopFx()
    }

    fun release() {
        stopAll()
    }
}
