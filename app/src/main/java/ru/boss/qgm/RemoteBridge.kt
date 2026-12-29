package ru.boss.qgm

import android.view.KeyEvent

/**
 * Мост между фоновым сервисом (QgmMediaService) и живой MainActivity:
 * сервис вызывает handler при любых media-кнопках, Activity регистрирует
 * реализацию в onCreate и снимает при полном выходе.
 */
object RemoteBridge {
    @Volatile var handler: ((KeyEvent) -> Boolean)? = null
}
