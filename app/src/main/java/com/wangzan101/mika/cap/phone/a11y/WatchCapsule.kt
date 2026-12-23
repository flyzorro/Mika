package com.wangzan101.mika.cap.phone.a11y

import kotlinx.coroutines.flow.StateFlow

/** 看屏要用到的悬浮胶囊:由上层实现、注入给 [MainScreenWatchPort],能力层不引用胶囊界面。全部在主线程调。 */
interface WatchCapsule {
    val showing: StateFlow<Boolean>
    /** 卡片展开着(用户正在 Mika 卡片里操作):这时截主屏没有意义。 */
    val cardOpen: Boolean
    fun beginWatchDock(): Boolean
    fun endWatchDock()
    fun flashHint(text: String, ms: Long): Boolean
    fun showHint(text: String): Boolean
    fun clearHint()
    suspend fun <T> hiddenForCapture(regions: List<WatchRect>, block: suspend () -> T): T
}
