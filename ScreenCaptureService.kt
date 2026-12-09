package com.legend.aiassistant.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.legend.aiassistant.engine.PossessionDetector
import com.legend.aiassistant.engine.TacticalRadarEngine
import com.legend.aiassistant.model.KnobId
import com.legend.aiassistant.model.XRay
import com.legend.aiassistant.util.GameBus
import com.legend.aiassistant.util.ScreenUtils

/**
 * Captura a tela via MediaProjection em 50% de escala, 15 FPS, numa HandlerThread dedicada.
 * - Leitura em lote com bitmap.getPixels (nunca getPixel em loop).
 * - image.close() sempre no finally.
 * - Alimenta o [TacticalRadarEngine] e publica a decisão no [GameBus].
 */
class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.legend.aiassistant.START_CAPTURE"
        const val ACTION_STOP = "com.legend.aiassistant.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "result_data"

        private const val TAG = "LegendCapture"
        private const val CHANNEL_ID = "legend_capture"
        private const val NOTIF_ID = 1001
        private const val SCALE = 0.5f
        private const val TARGET_FPS = 15
        private const val FRAME_INTERVAL_MS = 1000L / TARGET_FPS
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private val frameLock = Any()
    private var frameBitmap: Bitmap? = null
    private var radarPixels = IntArray(0)
    private val patch = IntArray(25)

    private var screenW = 0
    private var screenH = 0
    private var lastFrameMs = 0L
    private var stopping = false

    private val engine = TacticalRadarEngine()
    private val possessionDetector = PossessionDetector()

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            handler?.post {
                stopCapture()
                stopSelf()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startCapture(intent)
            ACTION_STOP -> {
                stopCapture()
                stopSelf()
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    // =====================================================================================
    // Início / fim
    // =====================================================================================
    private fun startCapture(intent: Intent) {
        if (projection != null) return

        // Android 14/15: o tipo do serviço em primeiro plano é passado explicitamente.
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
        }
        if (data == null) {
            Log.e(TAG, "Intent de MediaProjection ausente")
            stopSelf()
            return
        }

        val size = ScreenUtils.realSize(this)
        screenW = size.x
        screenH = size.y
        val readerW = ((screenW * SCALE).toInt() and 1.inv()).coerceAtLeast(2)
        val readerH = ((screenH * SCALE).toInt() and 1.inv()).coerceAtLeast(2)

        val t = HandlerThread("LegendCapture", Process.THREAD_PRIORITY_URGENT_DISPLAY)
        t.start()
        thread = t
        val h = Handler(t.looper)
        handler = h

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(resultCode, data)
        projection = proj
        // Android 14+: o callback deve ser registrado antes de createVirtualDisplay.
        proj.registerCallback(projectionCallback, h)

        val reader = ImageReader.newInstance(readerW, readerH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ r -> onFrame(r) }, h)

        virtualDisplay = proj.createVirtualDisplay(
            "LegendCapture",
            readerW, readerH, ScreenUtils.densityDpi(this),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, h
        )

        GameBus.colorSampler = { x, y -> sampleColor(x, y) }
        GameBus.captureRunning = true
        stopping = false
    }

    private fun stopCapture() {
        if (stopping) return
        stopping = true
        GameBus.captureRunning = false
        GameBus.colorSampler = null
        GameBus.aiEnabled = false

        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null
        try {
            projection?.unregisterCallback(projectionCallback)
            projection?.stop()
        } catch (_: Throwable) {}
        projection = null

        synchronized(frameLock) {
            frameBitmap?.recycle()
            frameBitmap = null
        }
        thread?.quitSafely()
        thread = null
        handler = null
        engine.reset()
        possessionDetector.reset()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    // =====================================================================================
    // Loop de frames
    // =====================================================================================
    private fun onFrame(reader: ImageReader) {
        var image: Image? = null
        try {
            image = reader.acquireLatestImage() ?: return
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameMs < FRAME_INTERVAL_MS) return   // limita a ~15 FPS (o finally fecha a imagem)
            lastFrameMs = now
            processImage(image, now)
        } catch (t: Throwable) {
            Log.e(TAG, "Erro ao processar frame", t)
        } finally {
            image?.close()
        }
    }

    private fun processImage(image: Image, now: Long) {
        val plane = image.planes[0]
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val bmpW = rowStride / pixelStride
        val imgW = image.width
        val imgH = image.height

        val cfg = GameBus.config(this)
        val sx = imgW / screenW.toFloat()
        val sy = imgH / screenH.toFloat()

        // recorte do radar em coordenadas do bitmap reduzido
        var rl = (cfg.radar.left * sx).toInt().coerceIn(0, imgW - 16)
        var rt = (cfg.radar.top * sy).toInt().coerceIn(0, imgH - 16)
        var rr = (cfg.radar.right * sx).toInt().coerceIn(rl + 16, imgW)
        var rb = (cfg.radar.bottom * sy).toInt().coerceIn(rt + 16, imgH)
        val rw = rr - rl
        val rh = rb - rt

        val posKnob = cfg.knob(KnobId.POSSESSION)
        val ppx = (posKnob.x * sx).toInt().coerceIn(2, imgW - 3)
        val ppy = (posKnob.y * sy).toInt().coerceIn(2, imgH - 3)

        var luminance = 0f
        synchronized(frameLock) {
            var bmp = frameBitmap
            if (bmp == null || bmp.width != bmpW || bmp.height != imgH) {
                bmp?.recycle()
                bmp = Bitmap.createBitmap(bmpW, imgH, Bitmap.Config.ARGB_8888)
                frameBitmap = bmp
            }
            val buffer = plane.buffer
            buffer.rewind()
            bmp!!.copyPixelsFromBuffer(buffer)

            if (radarPixels.size < rw * rh) radarPixels = IntArray(rw * rh)
            bmp.getPixels(radarPixels, 0, rw, rl, rt, rw, rh)

            // pixel de posse: 5x5 em lote, média de luminância
            bmp.getPixels(patch, 0, 5, ppx - 2, ppy - 2, 5, 5)
            var sum = 0L
            for (c in patch) {
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                sum += (r * 299 + g * 587 + b * 114) / 1000
            }
            luminance = sum.toFloat() / patch.size
        }

        if (GameBus.resetRequested) {
            GameBus.resetRequested = false
            engine.reset()
            possessionDetector.reset()
        }

        val possession = possessionDetector.update(luminance)
        var decision = engine.analyze(radarPixels, rw, rh, now, cfg, possession)
        if (!GameBus.aiEnabled && !decision.paused) {
            decision = decision.copy(paused = true)
        }
        GameBus.decision = decision
        GameBus.xray = XRay(engine.ballOk, engine.allyCount, engine.enemyCount, decision.label)
    }

    /** Média 5x5 ao redor de (x, y) em coordenadas de TELA; usado pela Captura Rápida de Cor. */
    private fun sampleColor(screenX: Float, screenY: Float): Int? {
        synchronized(frameLock) {
            val bmp = frameBitmap ?: return null
            val reader = imageReader ?: return null
            if (screenW <= 0 || screenH <= 0) return null
            val sx = reader.width / screenW.toFloat()
            val sy = reader.height / screenH.toFloat()
            val px = (screenX * sx).toInt().coerceIn(2, reader.width - 3)
            val py = (screenY * sy).toInt().coerceIn(2, reader.height - 3)
            val arr = IntArray(25)
            bmp.getPixels(arr, 0, 5, px - 2, py - 2, 5, 5)
            var a = 0L
            var r = 0L
            var g = 0L
            var b = 0L
            for (c in arr) {
                a += (c ushr 24) and 0xFF
                r += (c shr 16) and 0xFF
                g += (c shr 8) and 0xFF
                b += c and 0xFF
            }
            val n = arr.size
            return ((a / n).toInt() shl 24) or ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
        }
    }

    // =====================================================================================
    // Notificação
    // =====================================================================================
    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(com.legend.aiassistant.R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(com.legend.aiassistant.R.string.notif_title))
            .setContentText(getString(com.legend.aiassistant.R.string.notif_text))
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
}
