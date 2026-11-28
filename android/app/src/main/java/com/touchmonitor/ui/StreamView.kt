package com.touchmonitor.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.touchmonitor.net.Protocol
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 全屏画面 + 触控采集 + 顶部下拉长按手势。
 *
 * 坐标约定：对外一律给「帧内容归一化坐标」0..1，
 * 内部用 (srcRect, dstRect) 把视图坐标映射过去，保证缩放/适应/填充/拉伸下点击都准确。
 */
class StreamView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0,
) : View(context, attrs, defStyle) {

    interface Callback {
        /** action: down / move / up ; button: left / right */
        fun onPointer(nx: Float, ny: Float, action: String, button: String)
        fun onScroll(dx: Float, dy: Float)
        /** 平移视图（归一化帧坐标增量，负值表示视图往内容右下走） */
        fun onPan(dnx: Float, dny: Float)
        fun onOpenMenu()
        fun onRightClick()
    }

    companion object {
        private const val HOT_ZONE = 42f
        private const val DRAG_ARM = 26f
        private const val HOLD_MS = 550L
        private const val STILL_MS = 320L
        private const val TAP_MAX_MOVE = 14f
        private const val TAP_MAX_MS = 450L
        /** 指针在屏幕上至少要有的像素高度，保证 800x480 的小屏上看得见。 */
        private const val MIN_CURSOR_PX = 26f
    }

    var callback: Callback? = null

    var touchMode: String = Protocol.TOUCH_MOUSE
    var fitMode: String = Protocol.FIT_FIT

    /** 顶部手势提示的显示截止时间（毫秒时间戳），0 表示不显示。 */
    var hintUntilMs: Long = 0L

    /** 最近一次收到画面的时间；配合 [connected] 用来判断画面是否已停滞。 */
    @Volatile
    var lastFrameAtMs: Long = 0L

    @Volatile
    var connected: Boolean = false

    private val stalePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF6B6B.toInt()
        textSize = 22f
    }

    // ---- 远端鼠标指针（服务端的 BitBlt 抓不到光标，只能单独推过来叠画） ----
    @Volatile
    var cursorX = 0f
    @Volatile
    var cursorY = 0f
    @Volatile
    var cursorVisible = false

    @Volatile
    private var cursorBmp: Bitmap? = null
    @Volatile
    private var cursorHotX = 0
    @Volatile
    private var cursorHotY = 0

    private val cursorDst = RectF()
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF111114.toInt()
        style = Paint.Style.FILL
    }
    private val arrowPath = android.graphics.Path()

    fun setCursorPos(nx: Float, ny: Float, visible: Boolean) {
        cursorX = nx.coerceIn(0f, 1f)
        cursorY = ny.coerceIn(0f, 1f)
        cursorVisible = visible
        postInvalidateOnAnimation()
    }

    /** 服务端推来的指针位图；传 null 表示退回内置箭头。 */
    fun setCursorImage(bmp: Bitmap?, hx: Int, hy: Int) {
        val old = cursorBmp
        cursorBmp = bmp
        cursorHotX = hx
        cursorHotY = hy
        // 主线程调用，替换掉的位图可以立刻回收，避免长时间跑堆积
        if (old != null && old !== bmp && !old.isRecycled) {
            old.recycle()
        }
        postInvalidateOnAnimation()
    }

    var zoom: Float = 1f
        set(value) {
            field = max(1f, value)
            invalidate()
        }
    var focusX: Float = 0.5f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }
    var focusY: Float = 0.5f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    private val lock = Any()
    private var display: Bitmap? = null
    private var displayCanvas: Canvas? = null
    private var frameW = 0
    private var frameH = 0

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dimPaint = Paint()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE8E8EC.toInt()
        textSize = 27f
        textAlign = Paint.Align.CENTER
    }
    private val gripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x59FFFFFF
        style = Paint.Style.FILL
    }

    private val srcRect = Rect()
    private val dstRect = RectF()

    // ---- 顶部下拉长按 ----
    private var gActive = false
    private var gStartX = 0f
    private var gStartY = 0f
    private var gStartMs = 0L
    private var gDrag = 0f
    private var gArmed = false
    private var gArmMs = 0L
    private var gLastMoveMs = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val holdChecker = object : Runnable {
        override fun run() {
            if (!gActive) return
            val now = System.currentTimeMillis()
            if (gArmed && now - gArmMs >= HOLD_MS && now - gLastMoveMs >= STILL_MS) {
                gActive = false
                invalidate()
                callback?.onOpenMenu()
                return
            }
            handler.postDelayed(this, 80L)
        }
    }

    // ---- 指针状态 ----
    private var leftDown = false
    private var downX = 0f
    private var downY = 0f
    private var downMs = 0L
    private var movedDist = 0f

    private var multi = false
    private var multiAvgX = 0f
    private var multiAvgY = 0f
    private var multiMove = 0f
    private var multiDownMs = 0L

    private var scrollActive = false
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    /** 由 NetClient 调用，内部会把像素拷进长驻位图，调用方随后可 recycle 源图。 */
    fun present(src: Bitmap) {
        lastFrameAtMs = System.currentTimeMillis()
        synchronized(lock) {
            if (display == null || display!!.width != src.width || display!!.height != src.height) {
                display = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
                displayCanvas = Canvas(display!!)
                frameW = src.width
                frameH = src.height
            }
            displayCanvas!!.drawBitmap(src, 0f, 0f, null)
        }
        postInvalidateOnAnimation()
    }

    fun hasFrame(): Boolean = synchronized(lock) { display != null }

    fun frameSize(): Pair<Int, Int> = synchronized(lock) { Pair(frameW, frameH) }

    // ------------------------------------------------------------------ 绘制

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val bmp = synchronized(lock) { display }
        if (bmp == null) {
            canvas.drawText("等待画面…", width / 2f, height / 2f, textPaint)
            drawGrip(canvas)
            drawHint(canvas)
            return
        }
        computeRects(bmp.width, bmp.height)
        // present() 会往同一张位图里写像素，这里必须持锁画完，否则会撕裂
        synchronized(lock) {
            canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
        }
        drawGrip(canvas)
        drawHint(canvas)
        drawStale(canvas)

        if (gActive) {
            val t = (gDrag / DRAG_ARM).coerceIn(0f, 1f)
            val a = (0.25f + 0.35f * t).coerceIn(0f, 0.6f)
            dimPaint.color = ((a * 255).toInt() shl 24)
            val h = (HOT_ZONE + gDrag).coerceAtMost(height * 0.35f)
            canvas.drawRect(0f, 0f, width.toFloat(), h, dimPaint)
            canvas.drawText(
                if (gArmed) "继续长按…松开即打开菜单" else "向下拖动，然后长按",
                width / 2f, HOT_ZONE + 26f, textPaint
            )
        }

        drawCursor(canvas)
    }

    private fun drawHint(canvas: Canvas) {
        if (hintUntilMs <= 0L || System.currentTimeMillis() > hintUntilMs) return
        dimPaint.color = 0x8F000000.toInt()
        canvas.drawRoundRect(
            width / 2f - 190f, 26f, width / 2f + 190f, 74f, 10f, 10f, dimPaint
        )
        canvas.drawText("顶部下拉并长按，打开菜单", width / 2f, 57f, textPaint)
    }

    /**
     * 远端鼠标指针。位置是归一化的帧坐标，画的时候要经过 (srcRect -> dstRect) 映射，
     * 这样缩放/适应/填充/平移下指针都指得准。
     */
    private fun drawCursor(canvas: Canvas) {
        if (!cursorVisible) return
        val fw: Int
        val fh: Int
        synchronized(lock) {
            fw = frameW
            fh = frameH
        }
        if (fw <= 0 || fh <= 0) return

        val fx = cursorX * fw
        val fy = cursorY * fh
        if (fx < srcRect.left || fx > srcRect.right || fy < srcRect.top || fy > srcRect.bottom) {
            return
        }
        val sx = max(srcRect.width().toFloat(), 1f)
        val sy = max(srcRect.height().toFloat(), 1f)
        val vx = dstRect.left + (fx - srcRect.left) / sx * dstRect.width()
        val vy = dstRect.top + (fy - srcRect.top) / sy * dstRect.height()

        val bmp = cursorBmp
        if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
            // 桌面被缩小多少，指针就跟着缩；但保证最小 26px，否则在小屏上看不见
            val frameScale = dstRect.width() / sx
            val s = max(frameScale, MIN_CURSOR_PX / bmp.height)
            val dw = bmp.width * s
            val dh = bmp.height * s
            val dx = vx - cursorHotX * s
            val dy = vy - cursorHotY * s
            cursorDst.set(dx, dy, dx + dw, dy + dh)
            canvas.drawBitmap(bmp, null, cursorDst, bmpPaint)
        } else {
            drawFallbackArrow(canvas, vx, vy)
        }
    }

    /** 服务端没给出指针位图时的兜底箭头。 */
    private fun drawFallbackArrow(canvas: Canvas, x: Float, y: Float) {
        val s = MIN_CURSOR_PX / 18f
        arrowPath.rewind()
        arrowPath.moveTo(x, y)
        arrowPath.lineTo(x, y + 17f * s)
        arrowPath.lineTo(x + 4.6f * s, y + 12.6f * s)
        arrowPath.lineTo(x + 8.2f * s, y + 18f * s)
        arrowPath.lineTo(x + 10.6f * s, y + 16.4f * s)
        arrowPath.lineTo(x + 7.2f * s, y + 11.2f * s)
        arrowPath.lineTo(x + 12.4f * s, y + 10.6f * s)
        arrowPath.close()
        canvas.drawPath(arrowPath, fillPaint)
        canvas.drawPath(arrowPath, outlinePaint)
    }

    /**
     * 画面停滞检测：连着超过 3 秒没来新帧就在右上角标红提醒。
     * 抓帧线程挂掉时客户端这边是完全静默的，没有这个提示很难发现。
     */
    private fun drawStale(canvas: Canvas) {
        val last = lastFrameAtMs
        if (!connected || last <= 0L) return
        val age = System.currentTimeMillis() - last
        if (age < 3000) return
        val label = "画面已停滞 %.0f 秒".format(age / 1000.0)
        val w = stalePaint.measureText(label) + 24f
        dimPaint.color = 0xB0202028.toInt()
        canvas.drawRoundRect(
            width - w - 14f, 40f, width - 14f, 76f, 8f, 8f, dimPaint
        )
        canvas.drawText(label, width - w / 2f - 14f, 65f, stalePaint)
        // 画面停了就没人再调 invalidate，这里自己续上，让秒数能走
        postInvalidateDelayed(500)
    }

    private fun drawGrip(canvas: Canvas) {
        val w = 54f
        val h = 5f
        val cx = width / 2f
        canvas.drawRoundRect(cx - w / 2, 9f, cx + w / 2, 9f + h, 3f, 3f, gripPaint)
    }

    /**
     * 计算 (srcRect, dstRect)：
     *  - 适应 fit    : 整帧等比缩放，留黑边
     *  - 填充 fill   : 整帧等比放大到盖满视图，超出裁掉
     *  - 拉伸 stretch: 整帧非等比铺满
     *  zoom > 1 时只显示帧的一部分，放大倍率 = zoom。
     */
    private fun computeRects(fw: Int, fh: Int) {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f || fw <= 0 || fh <= 0) {
            srcRect.set(0, 0, max(fw, 1), max(fh, 1))
            dstRect.set(0f, 0f, 0f, 0f)
            return
        }
        val sx: Float
        val sy: Float
        when (fitMode) {
            Protocol.FIT_STRETCH -> {
                sx = vw / fw
                sy = vh / fh
            }
            Protocol.FIT_FILL -> {
                val s = max(vw / fw, vh / fh)
                sx = s
                sy = s
            }
            else -> {
                val s = min(vw / fw, vh / fh)
                sx = s
                sy = s
            }
        }
        val z = zoom.coerceAtLeast(1f)
        val dsx = sx * z
        val dsy = sy * z

        val visW = min(fw.toFloat(), vw / dsx)
        val visH = min(fh.toFloat(), vh / dsy)

        val left = (focusX * fw - visW / 2f).coerceIn(0f, fw - visW)
        val top = (focusY * fh - visH / 2f).coerceIn(0f, fh - visH)
        srcRect.set(left.toInt(), top.toInt(), (left + visW).toInt(), (top + visH).toInt())

        val dw = visW * dsx
        val dh = visH * dsy
        val dl = (vw - dw) / 2f
        val dt = (vh - dh) / 2f
        dstRect.set(dl, dt, dl + dw, dt + dh)
    }

    /** 视图坐标 -> 帧归一化坐标。落在黑边外返回 null。 */
    private fun mapToFrame(x: Float, y: Float): FloatArray? {
        val fw: Int
        val fh: Int
        synchronized(lock) {
            fw = frameW
            fh = frameH
        }
        if (fw <= 0 || fh <= 0) return null
        computeRects(fw, fh)
        val dw = dstRect.width()
        val dh = dstRect.height()
        if (dw <= 0f || dh <= 0f) return null
        val nx = (x - dstRect.left) / dw
        val ny = (y - dstRect.top) / dh
        if (nx < 0f || nx > 1f || ny < 0f || ny > 1f) return null
        val fx = (srcRect.left + nx * srcRect.width()) / fw
        val fy = (srcRect.top + ny * srcRect.height()) / fh
        return floatArrayOf(fx.coerceIn(0f, 1f), fy.coerceIn(0f, 1f))
    }

    // ------------------------------------------------------------------ 触控

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (topGesture(ev)) return true

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> onDown(ev)
            MotionEvent.ACTION_POINTER_DOWN -> onPointerDown(ev)
            MotionEvent.ACTION_MOVE -> onMove(ev)
            MotionEvent.ACTION_POINTER_UP -> onPointerUp(ev)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onUp(ev)
        }
        return true
    }

    private fun onDown(ev: MotionEvent) {
        multi = false
        movedDist = 0f
        downMs = System.currentTimeMillis()
        downX = ev.x
        downY = ev.y
        lastTouchX = ev.x
        lastTouchY = ev.y
        scrollActive = false

        when (touchMode) {
            Protocol.TOUCH_MOUSE -> {
                val p = mapToFrame(ev.x, ev.y) ?: return
                leftDown = true
                callback?.onPointer(p[0], p[1], "down", "left")
            }
            Protocol.TOUCH_SCROLL -> {
                scrollActive = true
            }
            Protocol.TOUCH_PAN -> {
                scrollActive = true
            }
        }
    }

    private fun onPointerDown(ev: MotionEvent) {
        if (ev.pointerCount < 2) return
        // 第二根手指落下：取消单指拖拽，转入双指手势
        if (leftDown) {
            val p = mapToFrame(downX, downY)
            if (p != null) callback?.onPointer(p[0], p[1], "up", "left")
            leftDown = false
        }
        scrollActive = false
        multi = true
        multiMove = 0f
        multiDownMs = System.currentTimeMillis()
        multiAvgX = avgX(ev)
        multiAvgY = avgY(ev)
    }

    private fun onMove(ev: MotionEvent) {
        if (multi) {
            val ax = avgX(ev)
            val ay = avgY(ev)
            val dx = ax - multiAvgX
            val dy = ay - multiAvgY
            multiMove += hypot(dx, dy)
            multiAvgX = ax
            multiAvgY = ay

            if (multiMove > 10f) {
                if (zoom > 1.01f) {
                    // 缩放态下双指拖动 = 平移视图
                    val fw = synchronized(lock) { frameW }
                    val fh = synchronized(lock) { frameH }
                    if (fw > 0 && fh > 0) {
                        computeRects(fw, fh)
                        val dnx = -dx / max(dstRect.width(), 1f) * (srcRect.width() / fw.toFloat())
                        val dny = -dy / max(dstRect.height(), 1f) * (srcRect.height() / fh.toFloat())
                        callback?.onPan(dnx, dny)
                    }
                } else {
                    // 未缩放时双指拖动 = 滚轮
                    callback?.onScroll(0f, -dy / 42f)
                }
            }
            return
        }

        val dx = ev.x - lastTouchX
        val dy = ev.y - lastTouchY
        lastTouchX = ev.x
        lastTouchY = ev.y
        movedDist += hypot(dx, dy)

        when {
            leftDown -> {
                val p = mapToFrame(ev.x, ev.y) ?: return
                callback?.onPointer(p[0], p[1], "move", "left")
            }
            scrollActive && touchMode == Protocol.TOUCH_SCROLL -> {
                callback?.onScroll(0f, -dy / 42f)
            }
            scrollActive && touchMode == Protocol.TOUCH_PAN -> {
                val fw = synchronized(lock) { frameW }
                val fh = synchronized(lock) { frameH }
                if (fw > 0 && fh > 0) {
                    computeRects(fw, fh)
                    val dnx = -dx / max(dstRect.width(), 1f) * (srcRect.width() / fw.toFloat())
                    val dny = -dy / max(dstRect.height(), 1f) * (srcRect.height() / fh.toFloat())
                    callback?.onPan(dnx, dny)
                }
            }
        }
    }

    private fun onPointerUp(ev: MotionEvent) {
        // 从双指回到单指，重置为普通移动，避免误触发
        if (ev.pointerCount - 1 == 1) {
            multi = false
            lastTouchX = ev.x
            lastTouchY = ev.y
            movedDist = 0f
        }
    }

    private fun onUp(ev: MotionEvent) {
        val wasMulti = multi
        val quickTap = movedDist < TAP_MAX_MOVE && System.currentTimeMillis() - downMs < TAP_MAX_MS
        val tapMulti = wasMulti && multiMove < TAP_MAX_MOVE &&
            System.currentTimeMillis() - multiDownMs < TAP_MAX_MS

        when {
            tapMulti -> callback?.onRightClick()
            leftDown -> {
                val p = mapToFrame(ev.x, ev.y) ?: mapToFrame(downX, downY)
                if (p != null) callback?.onPointer(p[0], p[1], "up", "left")
            }
            !wasMulti && quickTap -> {
                // 滚动/平移模式下，单指点一下 = 一次左键点击
                val p = mapToFrame(ev.x, ev.y) ?: mapToFrame(downX, downY)
                if (p != null) {
                    callback?.onPointer(p[0], p[1], "down", "left")
                    callback?.onPointer(p[0], p[1], "up", "left")
                }
            }
        }

        leftDown = false
        multi = false
        scrollActive = false
    }

    private fun avgX(ev: MotionEvent): Float {
        var s = 0f
        for (i in 0 until ev.pointerCount) s += ev.getX(i)
        return s / ev.pointerCount
    }

    private fun avgY(ev: MotionEvent): Float {
        var s = 0f
        for (i in 0 until ev.pointerCount) s += ev.getY(i)
        return s / ev.pointerCount
    }

    // ------------------------------------------------------- 顶部下拉长按手势

    private fun topGesture(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (ev.y > HOT_ZONE) return false
                gActive = true
                gStartX = ev.x
                gStartY = ev.y
                gStartMs = System.currentTimeMillis()
                gDrag = 0f
                gArmed = false
                gLastMoveMs = System.currentTimeMillis()
                handler.removeCallbacks(holdChecker)
                handler.postDelayed(holdChecker, 80L)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!gActive) return false
                val dy = ev.y - gStartY
                if (dy > gDrag) gDrag = dy
                if (hypot(ev.x - gStartX, dy) > 12f) {
                    gLastMoveMs = System.currentTimeMillis()
                }
                if (!gArmed && gDrag >= DRAG_ARM) {
                    gArmed = true
                    gArmMs = System.currentTimeMillis()
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!gActive) return false
                handler.removeCallbacks(holdChecker)
                val wasArmed = gArmed
                gActive = false
                invalidate()
                val dt = System.currentTimeMillis() - gStartMs
                if (!wasArmed && gDrag < TAP_MAX_MOVE && dt < TAP_MAX_MS) {
                    // 顶栏上快速点一下：当作普通点击透传给电脑
                    val p = mapToFrame(gStartX, gStartY)
                    if (p != null) {
                        callback?.onPointer(p[0], p[1], "down", "left")
                        callback?.onPointer(p[0], p[1], "up", "left")
                    }
                }
                return true
            }
        }
        return gActive
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(holdChecker)
        super.onDetachedFromWindow()
    }
}
