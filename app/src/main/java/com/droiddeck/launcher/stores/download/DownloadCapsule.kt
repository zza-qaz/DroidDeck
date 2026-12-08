package com.droiddeck.launcher.stores.download

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.formatBytes
import com.droiddeck.launcher.stores.formatSpeed
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Dynamic-island style capsule that floats over the system UI while store downloads run.
 *
 * Xiaomi's real "focus notification" island is gated behind a platform-signature permission that
 * third-party APKs cannot hold, so this draws an overlay window with the same shape and behaviour:
 * collapsed it is a single pill with a progress ring, tapping it expands to show throughput and
 * pause/cancel controls.
 *
 * Requires [Settings.canDrawOverlays]; when the permission is missing nothing is drawn and the
 * regular foreground notification remains the only surface.
 */
class DownloadCapsule private constructor(private val app: Context) {

    private val wm = app.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val view = CapsuleView(app) { toggleExpanded() }
    private var added = false
    private var expanded = false
    private var entry: DownloadEntry? = null
    private var queued = 0

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        y = topOffset(app)
    }

    private fun topOffset(context: Context): Int {
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val status = if (id > 0) context.resources.getDimensionPixelSize(id) else dp(24)
        return status + dp(6)
    }

    private fun dp(v: Int) = (v * app.resources.displayMetrics.density).roundToInt()

    private fun add() {
        if (added) return
        val manager = wm ?: return
        runCatching { manager.addView(view, params) }
            .onSuccess { added = true; view.enter() }
            .onFailure { Log.w(TAG, "addView failed: ${it.message}") }
    }

    private fun remove() {
        if (!added) return
        added = false
        runCatching { wm?.removeView(view) }
            .onFailure { Log.w(TAG, "removeView failed: ${it.message}") }
    }

    private fun toggleExpanded() {
        expanded = !expanded
        view.expanded = expanded
        view.requestLayout()
    }

    private fun refresh() {
        val rows = StoresState.latestDownloads
        val active = rows.filter { it.isActive }
        val first = active.firstOrNull { it.state == DownloadState.RUNNING } ?: active.firstOrNull()
        if (first == null) {
            entry = null
            if (added) view.exit { remove() }
            return
        }
        entry = first
        queued = active.count { it.state == DownloadState.QUEUED }
        add()
        view.set(entry!!, active.size, queued)
    }

    private class CapsuleView(
        private val context: Context,
        private val onToggle: () -> Unit,
    ) : View(context) {

        private val density = resources.displayMetrics.density
        private fun dp(v: Float) = v * density

        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF2141414.toInt() }
        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(0.8f)
            color = 0x33FFFFFF
        }
        private val ringBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
            strokeCap = Paint.Cap.ROUND
            color = 0x33FFFFFF
        }
        private val ringFg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
            strokeCap = Paint.Cap.ROUND
            color = 0xFF66C0F4.toInt()
        }
        private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val metaPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFB9C4CC.toInt()
            textSize = dp(11f)
        }
        private val actionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF66C0F4.toInt()
            textSize = dp(11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val chipBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1AFFFFFF }

        private val body = RectF()
        private val chipPause = RectF()
        private val chipCancel = RectF()

        private var shownFraction = 0f
        private var targetFraction = 0f
        private var animator: ValueAnimator? = null
        private var appearing = false
        private var disappearing = false
        private var label = ""
        private var meta = ""
        private var percent = 0
        private var multi = 0
        private var key: String? = null

        var expanded: Boolean = false

        private val collapsedHeight = dp(40f)
        private val expandedHeight = dp(84f)
        private val padH = dp(14f)
        private val ringSize = dp(20f)
        private val gap = dp(9f)

        fun set(entry: DownloadEntry, active: Int, queued: Int) {
            key = entry.key
            label = entry.name
            multi = active
            percent = entry.percent
            val parts = ArrayList<String>()
            if (entry.stage == DownloadStage.DOWNLOAD) {
                if (entry.bytesTotal > 0) parts += "${formatBytes(entry.bytesDone)} / ${formatBytes(entry.bytesTotal)}"
                val speed = formatSpeed(entry.speedBps)
                if (speed.isNotEmpty()) parts += speed
                if (entry.etaSeconds >= 0) parts += DownloadNotificationText.eta(entry.etaSeconds)
            } else {
                parts += stageLabel(entry.stage)
                if (entry.stageFraction >= 0f) parts += "${(entry.stageFraction * 100).roundToInt()}%"
            }
            if (queued > 0) parts += queueLabel(queued)
            meta = parts.joinToString(" · ")

            val target = if (entry.state == DownloadState.RUNNING) entry.fraction.coerceIn(0f, 1f) else -1f
            animateTo(target)
            requestLayout()
            invalidate()
        }

        private fun stageLabel(stage: DownloadStage) = when (stage) {
            DownloadStage.MANIFEST -> text("准备清单", "Preparing")
            DownloadStage.DOWNLOAD -> text("下载中", "Downloading")
            DownloadStage.VERIFY -> text("校验中", "Verifying")
            DownloadStage.INSTALL -> text("安装中", "Installing")
            DownloadStage.DONE -> text("已完成", "Done")
        }

        private fun queueLabel(n: Int) = text("排队 $n", "$n queued")

        private fun text(zh: String, en: String) =
            if (Locale.getDefault().language == "zh") zh else en

        private fun animateTo(target: Float) {
            if (target < 0f) {
                targetFraction = -1f
                shownFraction = -1f
                animator?.cancel()
                invalidate()
                return
            }
            if (targetFraction == target) return
            targetFraction = target
            if (shownFraction < 0f) { shownFraction = target; invalidate(); return }
            animator?.cancel()
            animator = ValueAnimator.ofFloat(shownFraction, target).apply {
                duration = 420L
                interpolator = DecelerateInterpolator()
                addUpdateListener { shownFraction = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        fun enter() {
            appearing = true
            disappearing = false
            alpha = 0f
            translationY = -dp(10f)
            animate().alpha(1f).translationY(0f).setDuration(220L).start()
        }

        fun exit(done: () -> Unit) {
            if (disappearing) return
            disappearing = true
            animate().alpha(0f).translationY(-dp(8f)).setDuration(160L)
                .withEndAction {
                    appearing = false
                    done()
                }.start()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val screen = resources.displayMetrics.widthPixels
            val maxWidth = min(screen - dp(48f).roundToInt(), dp(340f).roundToInt())
            val pctText = "$percent%"
            val pctW = titlePaint.measureText(pctText)
            val multiW = if (multi > 1) titlePaint.measureText(" +${multi - 1}") else 0f
            val nameRoom = (maxWidth - padH * 2 - ringSize - gap - pctW - multiW - dp(10f)).coerceAtLeast(dp(48f))
            val nameW = min(titlePaint.measureText(label), nameRoom)

            val w = (padH * 2 + ringSize + gap + nameW + multiW + dp(8f) + pctW).roundToInt()
            val h = if (expanded) expandedHeight else collapsedHeight
            setMeasuredDimension(w, h.roundToInt())
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val radius = min(collapsedHeight, h) / 2f

            body.set(0f, 0f, w, h)
            canvas.drawRoundRect(body, radius, radius, bg)
            canvas.drawRoundRect(body, radius, radius, border)

            val cy = collapsedHeight / 2f
            val ringL = padH
            val ringRect = RectF(ringL, cy - ringSize / 2f, ringL + ringSize, cy + ringSize / 2f)
            canvas.drawArc(ringRect, -90f, 360f, false, ringBg)
            if (shownFraction >= 0f) {
                canvas.drawArc(ringRect, -90f, 360f * shownFraction, false, ringFg)
            } else {
                val angle = (SystemClock.uptimeMillis() / 2L % 360L).toFloat()
                canvas.drawArc(ringRect, angle, 100f, false, ringFg)
                postInvalidateOnAnimation()
            }

            val textLeft = ringL + ringSize + gap
            val pctText = "$percent%"
            val pctW = titlePaint.measureText(pctText)
            val multiText = if (multi > 1) " +${multi - 1}" else ""
            val multiW = titlePaint.measureText(multiText)
            val nameRight = w - padH - pctW - dp(8f) - multiW
            val nameRoom = (nameRight - textLeft).coerceAtLeast(0f)
            val name = TextUtils.ellipsize(label, titlePaint, nameRoom, TextUtils.TruncateAt.END)
            val baseline = cy - (titlePaint.descent() + titlePaint.ascent()) / 2f
            canvas.drawText(name, 0, name.length, textLeft, baseline, titlePaint)
            if (multiText.isNotEmpty()) {
                canvas.drawText(multiText, textLeft + titlePaint.measureText(name, 0, name.length), baseline, metaPaint)
            }
            canvas.drawText(pctText, w - padH - pctW, baseline, titlePaint)

            if (!expanded) return

            val metaBaseline = collapsedHeight + dp(14f)
            canvas.drawText(meta, padH, metaBaseline, metaPaint)

            val chipH = dp(24f)
            val chipY = h - dp(12f) - chipH / 2f
            val pauseLabel = text("暂停", "Pause")
            val cancelLabel = text("取消", "Cancel")
            val pauseW = actionPaint.measureText(pauseLabel) + dp(22f)
            val cancelW = actionPaint.measureText(cancelLabel) + dp(22f)
            chipPause.set(padH, chipY - chipH / 2f, padH + pauseW, chipY + chipH / 2f)
            chipCancel.set(chipPause.right + dp(8f), chipY - chipH / 2f, chipPause.right + dp(8f) + cancelW, chipY + chipH / 2f)
            drawChip(canvas, chipPause, pauseLabel)
            drawChip(canvas, chipCancel, cancelLabel)
        }

        private fun drawChip(canvas: Canvas, rect: RectF, label: String) {
            val r = rect.height() / 2f
            canvas.drawRoundRect(rect, r, r, chipBg)
            val baseline = rect.centerY() - (actionPaint.descent() + actionPaint.ascent()) / 2f
            canvas.drawText(label, rect.left + dp(11f), baseline, actionPaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action != MotionEvent.ACTION_UP) return true
            if (expanded && chipPause.contains(event.x, event.y)) {
                entryKey()?.let { StoreDownloadService.pauseOverlay(context, it) }
                return true
            }
            if (expanded && chipCancel.contains(event.x, event.y)) {
                entryKey()?.let { StoreDownloadService.cancelOverlay(context, it) }
                return true
            }
            onToggle()
            return true
        }

        private fun entryKey(): String? = key
    }

    companion object {
        private const val TAG = "DownloadCapsule"

        @Volatile
        private var instance: DownloadCapsule? = null

        fun attach(context: Context) {
            val app = context.applicationContext
            if (!Settings.canDrawOverlays(app)) {
                Log.i(TAG, "overlay permission missing, capsule disabled")
                return
            }
            if (instance == null) instance = DownloadCapsule(app)
            val inst = instance ?: return
            Handler(Looper.getMainLooper()).post { inst.refresh() }
        }

        fun update() {
            val inst = instance ?: return
            Handler(Looper.getMainLooper()).post { inst.refresh() }
        }

        fun detach() {
            val inst = instance ?: return
            instance = null
            Handler(Looper.getMainLooper()).post {
                inst.entry = null
                inst.view.exit { inst.remove() }
            }
        }
    }
}