package ru.boss.qgm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.view.KeyEvent

/**
 * Foreground-сервис (mediaPlayback), владеющий MediaSession.
 * Держит медиа-кнопки пульта JX-11 привязанными к QGM при выключенном экране:
 * система маршрутизирует media-коды в эту сессию, даже когда Activity погашена.
 *
 * Ограничение (по документации Android): события touch-жестов (колесо, тап JX-11)
 * при выключенном экране не доставляются — доступны только media-коды.
 */
class QgmMediaService : Service() {

    companion object {
        private const val CHANNEL_ID = "qgm_media"
        private const val NOTIF_ID = 47
        @Volatile var keyHandler: ((KeyEvent) -> Boolean)? = null
            @Deprecated("используйте RemoteBridge.handler")

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, QgmMediaService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, QgmMediaService::class.java))
        }
    }

    private var session: android.support.v4.media.session.MediaSessionCompat? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundWithType()
        session = android.support.v4.media.session.MediaSessionCompat(this, "QGM").apply {
            setCallback(object : android.support.v4.media.session.MediaSessionCompat.Callback() {
                override fun onMediaButtonEvent(intent: Intent): Boolean {
                    val ke = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                        ?: return super.onMediaButtonEvent(intent)
                    MainActivity.traceGlobal("media a=${ke.action} code=${ke.keyCode} scan=${ke.scanCode}")
                    return RemoteBridge.handler?.invoke(ke) ?: super.onMediaButtonEvent(intent)
                }
            })
            setPlaybackState(
                android.support.v4.media.session.PlaybackStateCompat.Builder()
                    .setActions(
                        android.support.v4.media.session.PlaybackStateCompat.ACTION_PLAY_PAUSE or
                            android.support.v4.media.session.PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                            android.support.v4.media.session.PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                    )
                    .setState(android.support.v4.media.session.PlaybackStateCompat.STATE_PLAYING, 0, 1f)
                    .build()
            )
            isActive = true
        }
    }

    private fun startForegroundWithType() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "QGM — фон квеста", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
        val notif: Notification = android.app.Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("QGM — квест идёт")
            .setContentText("Управление звуком с пульта доступно при выключенном экране")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onDestroy() {
        session?.isActive = false
        session?.release()
        session = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): Nothing? = null
}
