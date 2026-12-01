package com.wangzan101.mika.cap.phone.a11y

import android.app.Activity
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
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import com.wangzan101.mika.R
import com.wangzan101.mika.core.screen.uistate.RawFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

/** 主屏录制授权和流只属于当前看屏任务。 */
internal object MainScreenVideo {
    private val lock = Any()
    private var pending: CompletableDeferred<Boolean>? = null
    private var bitmap: Bitmap? = null
    private var running = false
    private var frameAt = 0L

    suspend fun start(context: Context): Boolean {
        val result = synchronized(lock) {
            if (pending != null || running) return false
            CompletableDeferred<Boolean>().also { pending = it }
        }
        var started = false
        try {
            context.startActivity(Intent(context, CapturePermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            started = withTimeoutOrNull(60_000) { result.await() } == true
            return started
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        } finally {
            synchronized(lock) { if (pending === result) pending = null }
            if (!started) stop(context)
        }
    }

    fun complete(ok: Boolean) = synchronized(lock) {
        if (pending == null) return@synchronized false
        val accepted = pending?.complete(ok) == true
        running = ok && accepted
        accepted
    }

    fun update(frame: Bitmap) = synchronized(lock) {
        if (!running) { frame.recycle(); return@synchronized }
        bitmap?.recycle()
        bitmap = frame
        frameAt = SystemClock.elapsedRealtime()
    }

    fun raw(rows: List<Int>): RawFrame? = synchronized(lock) {
        val b = bitmap ?: return@synchronized null
        if (!running || SystemClock.elapsedRealtime() - frameAt > 2_000 || rows.any { it !in 0 until b.height }) return@synchronized null
        RawFrame(b.width, b.height, rows.associateWith { y -> IntArray(b.width).also { b.getPixels(it, 0, b.width, 0, y, b.width, 1) } })
    }

    suspend fun jpeg(): ByteArray? = withContext(Dispatchers.Default) {
        synchronized(lock) {
            val b = bitmap ?: return@synchronized null
            if (!running || SystemClock.elapsedRealtime() - frameAt > 2_000) return@synchronized null
            ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        }
    }

    fun stop(context: Context) {
        ended()
        context.stopService(Intent(context, CaptureStreamService::class.java))
    }

    fun ended() {
        synchronized(lock) {
            running = false
            bitmap?.recycle()
            bitmap = null
            pending?.complete(false)
        }
    }
}

/** 透明页只负责系统录屏授权，不操作其他应用。 */
class CapturePermissionActivity : Activity() {
    @Deprecated("Android 12 授权回调")
    override fun onCreate(state: android.os.Bundle?) {
        super.onCreate(state)
        try {
            startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 1)
        } catch (_: Exception) {
            MainScreenVideo.complete(false)
            finish()
        }
    }

    @Deprecated("Android 12 授权回调")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK && data != null) {
            try {
                startForegroundService(Intent(this, CaptureStreamService::class.java).putExtra("result", resultCode).putExtra("data", data))
            } catch (_: Exception) { MainScreenVideo.complete(false) }
        } else MainScreenVideo.complete(false)
        finish()
    }
}

/** MediaProjection 的前台服务，ImageReader 持续保留最新一帧。 */
class CaptureStreamService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var width = 0
    private var height = 0
    private var lastFrame = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("screen_watch", "看屏提示", NotificationManager.IMPORTANCE_LOW))
            val notification = Notification.Builder(this, "screen_watch").setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("正在看屏提示").setOngoing(true).build()
            if (Build.VERSION.SDK_INT >= 29) startForeground(471, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            else startForeground(471, notification)
            val data = intent?.getParcelableExtra<Intent>("data") ?: error("missing capture permission")
            projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(intent.getIntExtra("result", 0), data)
            val worker = HandlerThread("screen-watch").also { it.start(); thread = it }
            val handler = Handler(worker.looper)
            projection!!.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { MainScreenVideo.stop(this@CaptureStreamService) }
            }, handler)
            resize(handler)
            val displays = getSystemService(DisplayManager::class.java)
            displayListener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(id: Int) = Unit
                override fun onDisplayRemoved(id: Int) = Unit
                override fun onDisplayChanged(id: Int) { if (id == Display.DEFAULT_DISPLAY) resize(handler) }
            }.also { displays.registerDisplayListener(it, handler) }
            if (!MainScreenVideo.complete(true)) stopSelf()
        } catch (_: Exception) {
            MainScreenVideo.complete(false)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun resize(handler: Handler) {
        val metrics = DisplayMetrics()
        getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
        if (metrics.widthPixels == width && metrics.heightPixels == height) return
        val next = ImageReader.newInstance(metrics.widthPixels, metrics.heightPixels, PixelFormat.RGBA_8888, 2)
        next.setOnImageAvailableListener({ source ->
            val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = SystemClock.elapsedRealtime()
                if (now - lastFrame < 100) return@setOnImageAvailableListener
                lastFrame = now
                val plane = image.planes[0]
                val padded = image.width + (plane.rowStride - plane.pixelStride * image.width) / plane.pixelStride
                val paddedBitmap = Bitmap.createBitmap(padded, image.height, Bitmap.Config.ARGB_8888)
                paddedBitmap.copyPixelsFromBuffer(plane.buffer)
                val frame = Bitmap.createBitmap(paddedBitmap, 0, 0, image.width, image.height)
                if (frame !== paddedBitmap) paddedBitmap.recycle()
                MainScreenVideo.update(frame)
            } finally { image.close() }
        }, handler)
        val current = display
        if (current == null) {
            display = projection!!.createVirtualDisplay("Mika watch", metrics.widthPixels, metrics.heightPixels, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, next.surface, null, handler)
        } else {
            current.resize(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
            current.surface = next.surface
        }
        reader?.close()
        reader = next
        width = metrics.widthPixels
        height = metrics.heightPixels
    }

    override fun onDestroy() {
        MainScreenVideo.ended()
        displayListener?.let { getSystemService(DisplayManager::class.java).unregisterDisplayListener(it) }
        display?.release()
        reader?.close()
        projection?.stop()
        thread?.quitSafely()
        super.onDestroy()
    }
}
