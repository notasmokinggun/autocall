package com.autocall.phone

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * What the microphone is hearing, drawn as a strip of bars that scrolls left, newest
 * on the right. It is the quickest way to answer "can it hear me?": speak, and the
 * line moves. While the assistant itself is talking the microphone is ignored, and
 * the line lies flat.
 */
class LevelLine @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val barWidth = 3f * density
    private val gap = 3f * density
    private val minBar = 2f * density
    private val levels = FloatArray(160)
    private var head = 0
    private var lastSampleAt = 0L
    private var smoothed = 0f

    private val live = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.jc_brass)
        strokeCap = Paint.Cap.ROUND
        strokeWidth = barWidth
    }
    private val idle = Paint(live).apply { color = ContextCompat.getColor(context, R.color.jc_outline_variant) }

    /** Where the level comes from, 0..32767. Read on every frame while the view is on screen. */
    var source: () -> Int = { 0 }

    // With "remove animations" switched on in Android, the strip updates a few times a
    // second instead of gliding.
    private val sampleEveryMs = if (ValueAnimator.areAnimatorsEnabled()) 40L else 250L

    private val tick = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            if (now - lastSampleAt >= sampleEveryMs) {
                lastSampleAt = now
                // Loudness is perceived roughly as the root of the signal level.
                val target = sqrt(min(1f, max(0, source()) / 9000f))
                smoothed = if (target > smoothed) target else smoothed * 0.7f + target * 0.3f
                levels[head] = smoothed
                head = (head + 1) % levels.size
                invalidate()
            }
            postOnAnimation(this)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        postOnAnimation(tick)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val mid = height / 2f
        val room = height / 2f - barWidth
        var x = width - barWidth / 2f
        var i = (head - 1 + levels.size) % levels.size
        var drawn = 0
        while (x > barWidth && drawn < levels.size) {
            val v = levels[i]
            val half = max(minBar / 2f, v * room)
            canvas.drawLine(x, mid - half, x, mid + half, if (v > 0.04f) live else idle)
            x -= barWidth + gap
            i = (i - 1 + levels.size) % levels.size
            drawn++
        }
    }
}

object Fmt {
    /** "7:21 am" today, "23 Nov" for earlier days: a clock time stops being useful after midnight. */
    fun time(at: Long): String {
        val then = Calendar.getInstance().apply { timeInMillis = at }
        val now = Calendar.getInstance()
        val sameDay = then.get(Calendar.YEAR) == now.get(Calendar.YEAR) &&
            then.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
        return if (sameDay) SimpleDateFormat("h:mm a", Locale.ENGLISH).format(Date(at)).lowercase(Locale.ENGLISH)
        else SimpleDateFormat("d MMM", Locale.ENGLISH).format(Date(at))
    }

    fun dateTime(at: Long): String =
        SimpleDateFormat("d MMM, h:mm a", Locale.ENGLISH).format(Date(at))

    fun rupees(amount: Long): String = "₹$amount"

    /** A menu price, with paise only when there are some: "₹45", "₹12.50". */
    fun price(amount: Double): String = "₹" + Menu.fmtPrice(amount)

    fun duration(seconds: Long): String =
        if (seconds < 60) "$seconds s" else "${seconds / 60} min ${seconds % 60} s"

    fun number(n: String): String = n.ifBlank { "Hidden number" }

    /** What happened on a call, in the words staff would use. */
    fun outcome(code: String): String = when (code) {
        "order_placed" -> "Order taken"
        "order_failed" -> "Order could not be placed"
        "no_order" -> "No order"
        "caller_hung_up" -> "Caller hung up"
        "no_response" -> "Nobody spoke"
        "closed" -> "Called outside opening hours"
        "handoff" -> "Passed to staff"
        "callback" -> "Wants a call back"
        "stopped" -> "Stopped"
        "wrong_number" -> "Wrong number"
        "abusive" -> "Ended, abusive caller"
        "time_limit" -> "Ran past the time limit"
        "speech_failure" -> "The speech service failed"
        "agent_failure" -> "The assistant failed"
        "error" -> "Something went wrong"
        else -> code.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    fun things(n: Int): String = if (n == 1) "1 thing needs" else "$n things need"
}
