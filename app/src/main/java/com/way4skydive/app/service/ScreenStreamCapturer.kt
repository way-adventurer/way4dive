package com.way4skydive.app.service

import android.content.Context
import android.content.Intent
import android.graphics.*
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.Base64
import android.view.View
import android.view.WindowManager
import com.way4skydive.app.stream.*
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/** The projection belongs to the foreground service. Encoded frames belong to one task only. */
class ScreenStreamCapturer(
    private val context: Context,
    private val panel: View,
    private val stopped: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("Way4Skydive-Eye").apply { start() }
    private val worker = Handler(thread.looper)
    private val displayBounds get() = context.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
    private val original = displayBounds
    private val ratio = minOf(1f, 720f / maxOf(original.width(), original.height()),
        480f / minOf(original.width(), original.height()))
    private val width = (original.width() * ratio).roundToInt()
    private val height = (original.height() * ratio).roundToInt()
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var closed = false
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() { if (!closed) stopped() }
        override fun onCapturedContentResize(w: Int, h: Int) {
            if (!closed && kotlin.math.abs(w.toFloat()/h - original.width().toFloat()/original.height()) > .03f) stopped()
        }
    }
    class Session(val fps: Int) {
        val frames = FrameRingBuffer()
        val detector = FrameDiffDetector()
        val times = ArrayDeque<Long>()
        var last = 0L
    }
    @Volatile private var active: Session? = null

    fun begin(fps: Int) = Session(fps).also { active = it }
    fun end(session: Session) {
        if (active === session) {
            active = null
            AccessibilityBridge.telemetry.update { it.copy(fps = 0.0, streaming = false) }
        }
        session.frames.clear()
    }

    fun start(result: Int, data: Intent) {
        val p = checkNotNull(context.getSystemService(MediaProjectionManager::class.java)!!
            .getMediaProjection(result, data))
        projection = p
        p.registerCallback(callback, main)
        val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        reader = r
        display = checkNotNull(p.createVirtualDisplay("Way4Skydive", width, height,
            context.resources.displayMetrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            r.surface, null, main))
        r.setOnImageAvailableListener({ source ->
            try {
                source.acquireLatestImage()?.use { image ->
                    val session = active ?: return@use
                    val now = SystemClock.elapsedRealtime()
                    if (now - session.last < (1000 + session.fps - 1) / session.fps) return@use
                    session.last = now
                    val bitmap = unpack(image)
                    main.post {
                        if (active !== session || original != displayBounds) {
                            bitmap.recycle()
                            if (!closed && original != displayBounds) stopped()
                            return@post
                        }
                        val id = AccessibilityBridge.service?.safeWindow()
                        if (id == null) {
                            bitmap.recycle()
                            session.frames.clear()
                            return@post
                        }
                        val pos = IntArray(2)
                        panel.getLocationOnScreen(pos)
                        val mask = RectF(pos[0]*ratio, pos[1]*ratio, (pos[0]+panel.width)*ratio,
                            (pos[1]+panel.height)*ratio)
                        if (!worker.post { encode(session, bitmap, mask, now, id) }) bitmap.recycle()
                    }
                }
            } catch (_: RuntimeException) { main.post { if (!closed) stopped() } }
        }, worker)
    }

    private fun unpack(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        if (plane.rowStride == width * 4) bitmap.copyPixelsFromBuffer(buffer)
        else {
            val packed = java.nio.ByteBuffer.allocate(width * height * 4)
            for (row in 0 until height) {
                buffer.limit(row * plane.rowStride + width * 4)
                buffer.position(row * plane.rowStride)
                packed.put(buffer)
            }
            packed.rewind()
            bitmap.copyPixelsFromBuffer(packed)
        }
        return bitmap
    }

    private fun encode(s: Session, b: Bitmap, mask: RectF, time: Long, window: Int) {
        try {
            if (active !== s) return
            Canvas(b).drawRect(mask, Paint().apply { color = Color.BLACK })
            val small = Bitmap.createScaledBitmap(b, 32, 32, false)
            val pixels = IntArray(1024)
            small.getPixels(pixels, 0, 32, 0, 0, 32, 32)
            if (small !== b) small.recycle()
            val gray = s.detector.sample(pixels, 32, 32)
            val motion = s.detector.detect(gray)
            val out = ByteArrayOutputStream()
            check(b.compress(Bitmap.CompressFormat.JPEG, 50, out))
            val frame = Frame(time, Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP), motion, gray, window)
            s.times.addLast(time)
            if (s.times.size > 6) s.times.removeFirst()
            val rate = if (s.times.size > 1) (s.times.size-1)*1000.0 / (time-s.times.first()) else 0.0
            main.post {
                if (active === s && AccessibilityBridge.service?.safeWindow() == window) {
                    s.frames.append(frame)
                    AccessibilityBridge.telemetry.update { it.copy(fps = rate, motion = motion) }
                }
            }
        } catch (_: RuntimeException) { main.post { if (!closed) stopped() } }
        finally { b.recycle() }
    }

    fun close() {
        closed = true
        active?.let(::end)
        projection?.unregisterCallback(callback)
        display?.release()
        reader?.setOnImageAvailableListener(null, null)
        worker.post { reader?.close() }
        thread.quitSafely()
        projection?.stop()
    }
}
