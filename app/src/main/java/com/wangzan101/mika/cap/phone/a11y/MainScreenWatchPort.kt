package com.wangzan101.mika.cap.phone.a11y

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.PowerManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.capsule.CapsuleController
import com.wangzan101.mika.cap.phone.shell.HelperHub
import com.wangzan101.mika.cap.phone.shell.ScreencapRaw
import com.wangzan101.mika.core.device.access.AppAccessPolicy
import com.wangzan101.mika.core.screen.user.HintHud
import com.wangzan101.mika.core.screen.user.MainScreenPort
import com.wangzan101.mika.core.screen.uistate.RawFrame
import com.wangzan101.mika.media.BitmapImageOps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * core 两个看屏端口(主屏 + 胶囊提示)的实现:
 * 用无障碍检查前台；麻将用无障碍截图，斗地主经 shell 截主屏，只在指定 App 占着最上面窗口时给图;
 * 看屏期间把悬浮胶囊停到不挡牌桌的位置,截图前胶囊真压着要认的地方才临时藏一下,结束后还原。
 * 同一时间只允许一个看屏(第二个任务拿到 busy)。
 */
class MainScreenWatchPort(
    private val context: Context,
    private val appAccess: AppAccessPolicy,
    private val helper: HelperHub,
    private val capsule: () -> CapsuleController?,
) : MainScreenPort, HintHud {
    override fun jjDumpDirectory() = context.getExternalFilesDir(null)?.resolve("jjdump")
    override fun jjReplayDirectory() = if (BuildConfig.DEBUG) jjDumpDirectory() else null
    /** 上一次截图开始(或拿到图)的时刻;两张之间至少隔 [SHOT_INTERVAL_MS]。 */
    @Volatile private var lastShotAt = 0L

    override suspend fun beginWatch(): Boolean {
        val now = SystemClock.uptimeMillis()
        synchronized(WATCH_LOCK) {
            val held = watchOwner
            // 同一时间只允许一个看屏;占着的那次异常没了(超过一次看屏的上限)才算作废。
            if (held != null && held !== this && now - watchSince < STALE_WATCH_MS) return false
            watchOwner = this
            watchSince = now
        }
        return try {
            // 胶囊此刻在不在屏幕上,只用来留一条日志:看屏照样继续,提示等胶囊显示出来再闪(任务侧按 flash 的返回值重试)。
            val docked = withContext(Dispatchers.Main.immediate) { capsule()?.beginWatchDock() ?: false }
            if (!docked) Log.w(TAG, "watch started while the capsule is not shown; hints retry until it is")
            true
        } catch (e: Throwable) {
            // 还没真正开起来就被取消:别把「正在看屏」占着。
            releaseWatch()
            throw e
        }
    }

    override suspend fun endWatch() {
        // 已经被当成作废、由另一个看屏接手时,别去动人家的胶囊位置。
        val mine = synchronized(WATCH_LOCK) { watchOwner === this }
        if (mine) withContext(Dispatchers.Main.immediate) { capsule()?.endWatchDock() }
        releaseWatch()
    }

    private fun releaseWatch() = synchronized(WATCH_LOCK) { if (watchOwner === this) watchOwner = null }

    override val showing: Boolean get() = capsule()?.showing?.value == true

    override suspend fun flash(text: String, ms: Long): Boolean =
        withContext(Dispatchers.Main.immediate) { capsule()?.flashHint(text, ms) ?: false }

    override suspend fun show(text: String): Boolean =
        withContext(Dispatchers.Main.immediate) { capsule()?.showHint(text) ?: false }

    override suspend fun clear() {
        withContext(Dispatchers.Main.immediate) { capsule()?.clearHint() }
    }

    /** 用户主屏最上面那个 App;锁屏、有系统窗口盖着、读不出、或不止一个 App 窗口时为 null。 */
    override suspend fun foreground(): String? = withContext(Dispatchers.IO) {
        runCatching {
            val service = ScreenAccessibility.instance.value ?: return@runCatching null
            if (locked()) return@runCatching null
            frontApp(service)
        }.getOrNull()
    }

    override suspend fun capture(packageName: String): MainScreenPort.Capture = capture(packageName, emptyList())

    override suspend fun capture(packageName: String, rows: List<Int>): MainScreenPort.Capture = try {
        captureOnce(packageName, rows)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        MainScreenPort.Capture.Skip
    }

    private suspend fun captureOnce(packageName: String, rows: List<Int>): MainScreenPort.Capture {
        if (rows.isNotEmpty() && helper.shell.value == null) return MainScreenPort.Capture.Unavailable
        val service = ScreenAccessibility.instance.value ?: return MainScreenPort.Capture.Unavailable
        if (locked()) return MainScreenPort.Capture.Skip
        if (frontApp(service) != packageName) return MainScreenPort.Capture.Skip
        if (!appAccess.current().canShare(packageName)) return MainScreenPort.Capture.Skip
        val cap = capsule()
        if (cap != null && withContext(Dispatchers.Main.immediate) { cap.cardOpen }) return MainScreenPort.Capture.Skip
        if (rows.isNotEmpty()) return captureShell(service, packageName, cap, rows)
        // 系统限制两次截图的间隔:在藏起浮层之前等,别让胶囊陪着一块等。
        val wait = SHOT_INTERVAL_MS - (SystemClock.uptimeMillis() - lastShotAt)
        if (wait > 0) delay(wait)
        val bmp = shoot(service, packageName, cap) ?: return MainScreenPort.Capture.Skip
        lastShotAt = SystemClock.uptimeMillis()
        return withContext(Dispatchers.Default) {
            try {
                if (rows.isNotEmpty() && bmp.width <= bmp.height) return@withContext MainScreenPort.Capture.Portrait
                if (rows.any { it !in 0 until bmp.height }) return@withContext MainScreenPort.Capture.Skip
                val frame = rows.takeIf { it.isNotEmpty() }?.let {
                    RawFrame(bmp.width, bmp.height, it.distinct().associateWith { y ->
                        IntArray(bmp.width).also { pixels -> bmp.getPixels(pixels, 0, bmp.width, 0, y, bmp.width, 1) }
                    })
                }
                val bytes = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }.toByteArray()
                if (BitmapImageOps.isMostlyBlack(bytes)) MainScreenPort.Capture.Skip else MainScreenPort.Capture.Ok(bytes, frame)
            } finally {
                bmp.recycle()
            }
        }
    }

    /** 经现有 shell 助手读取主屏；无障碍仍负责前台判断和胶囊避让。 */
    private suspend fun captureShell(service: ScreenAccessibility, packageName: String, cap: CapsuleController?, rows: List<Int>): MainScreenPort.Capture {
        val shell = helper.shell.value ?: return MainScreenPort.Capture.Unavailable
        suspend fun shot(): ScreencapRaw.Frame? = withContext(Dispatchers.IO) {
            if (frontApp(service) != packageName || locked() || !appAccess.current().canShare(packageName)) return@withContext null
            val fd = shell.openMainScreencap() ?: return@withContext null
            ParcelFileDescriptor.AutoCloseInputStream(fd).use { ScreencapRaw.read(it) }
        }
        val raw = try {
            if (cap == null) shot() else withContext(Dispatchers.Main.immediate) {
                val metrics = service.resources.displayMetrics
                cap.hiddenForCapture(WatchGeometry.recognizeRegions(metrics.widthPixels, metrics.heightPixels)) { shot() }
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) {
            return if (helper.shell.value == null) MainScreenPort.Capture.Unavailable else MainScreenPort.Capture.Skip
        } ?: return if (helper.shell.value == null) MainScreenPort.Capture.Unavailable else MainScreenPort.Capture.Skip
        if (helper.shell.value !== shell) return MainScreenPort.Capture.Unavailable
        if (frontApp(service) != packageName || locked() || !appAccess.current().canShare(packageName)) return MainScreenPort.Capture.Skip
        if (raw.width <= raw.height) return MainScreenPort.Capture.Portrait
        if (rows.any { it !in 0 until raw.height }) return MainScreenPort.Capture.Skip
        return withContext(Dispatchers.Default) {
            val bmp = Bitmap.createBitmap(raw.width, raw.height, Bitmap.Config.ARGB_8888)
            try {
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(raw.rgba))
                val frame = RawFrame(raw.width, raw.height, rows.distinct().associateWith { y ->
                    IntArray(raw.width).also { pixels -> bmp.getPixels(pixels, 0, raw.width, 0, y, raw.width, 1) }
                })
                val jpeg = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }.toByteArray()
                if (BitmapImageOps.isMostlyBlack(jpeg)) MainScreenPort.Capture.Skip else MainScreenPort.Capture.Ok(jpeg, frame)
            } finally { bmp.recycle() }
        }
    }

    /** 截一张;胶囊压着要认的地方时先藏起来。返回的 Bitmap 由调用方回收。 */
    private suspend fun shoot(service: ScreenAccessibility, packageName: String, cap: CapsuleController?): Bitmap? {
        if (frontApp(service) != packageName) return null
        val metrics = service.resources.displayMetrics
        val regions = WatchGeometry.recognizeRegions(metrics.widthPixels, metrics.heightPixels)
        val shot = if (cap == null) {
            service.takeMainScreenshot()
        } else {
            withContext(Dispatchers.Main.immediate) {
                cap.hiddenForCapture(regions) { service.takeMainScreenshot() }
            }
        }
        return (shot as? ScreenAccessibility.MainShot.Ok)?.bitmap
    }

    /**
     * 主屏最上面那个 App 的包名。要求:最上面的 App 窗口拿着焦点(Mika 的浮层不抢焦点,不算)、
     * 屏上只有一个 App 窗口(分屏、浮窗就不发)、没有盖住大半屏的系统窗口(通知栏、系统弹窗)。
     */
    private fun frontApp(service: ScreenAccessibility): String? {
        val windows = service.windowsOn(Display.DEFAULT_DISPLAY)
        val apps = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val top = apps.maxByOrNull { it.layer } ?: return null
        if (!top.isFocused) return null
        val pkg = top.root?.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return null
        if (apps.any { it !== top && it.root?.packageName?.toString() != pkg }) return null
        val bounds = Rect().also(top::getBoundsInScreen)
        // 状态栏、导航条(<15% 高)不算;拉下来的通知栏、系统弹窗、音量面板这类要跳过。
        val covered = windows.any { w ->
            if (w.type != AccessibilityWindowInfo.TYPE_SYSTEM || w.layer <= top.layer) return@any false
            val r = Rect().also(w::getBoundsInScreen)
            r.width() >= bounds.width() / 2 && r.height() >= bounds.height() * 15 / 100
        }
        return pkg.takeUnless { covered }
    }

    /** 锁屏或熄屏时不截:截出来是锁屏画面,也没法确认前台。 */
    private fun locked(): Boolean {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        if (keyguard?.isDeviceLocked == true) return true
        val power = context.getSystemService(PowerManager::class.java)
        return power?.isInteractive != true
    }

    private companion object {
        const val TAG = "MikaWatch"
        /** 整个进程共用一个看屏名额:第二个任务的端口实例看到它占着就报 busy。 */
        val WATCH_LOCK = Any()
        var watchOwner: MainScreenWatchPort? = null
        var watchSince = 0L
        /** 一次看屏最长 60 分钟;占着的没了(收尾没走到)超过这个时间才算作废。 */
        const val STALE_WATCH_MS = 61L * 60 * 1000
        /** 两张截图之间至少这么久(系统限制两次截图的最小间隔)。 */
        const val SHOT_INTERVAL_MS = 1_000L
        /** 认牌只需要看清牌面;85 比 PNG 小一个数量级。 */
        const val JPEG_QUALITY = 85
    }
}
