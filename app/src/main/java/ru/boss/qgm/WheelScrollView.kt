package ru.boss.qgm

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.ScrollView

/**
 * ScrollView, который отдаёт scroll-события колеса внешнего устройства (пульт JX-11)
 * приложению ДО штатной прокрутки: иначе ScrollView молча съедает колесо
 * и скроллит список, а MainActivity.onGenericMotionEvent никогда не вызывается.
 *
 * ВАЖНО: конструктор обязан принимать (Context, AttributeSet) и передавать его в super —
 * иначе инфлейтер теряет XML-атрибуты (включая android:id), и findViewById по id не находит view.
 */
class WheelScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ScrollView(context, attrs) {

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL &&
            MainActivity.remoteWheelHook?.invoke(event) == true) {
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }
}
