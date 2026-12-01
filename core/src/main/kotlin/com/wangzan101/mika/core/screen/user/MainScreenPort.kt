package com.wangzan101.mika.core.screen.user

/**
 * 用户主屏(不是 Mika 的虚拟屏)此刻的样子:前台是哪个 App、能不能截一张画面。
 */
interface MainScreenPort {
    /** JJ 看屏诊断记录目录；不可用时不保存。 */
    fun jjDumpDirectory(): java.io.File? = null
    /** 整手逐帧回放目录，由宿主按构建类型或诊断设置启用。 */
    fun jjReplayDirectory(): java.io.File? = null
    /**
     * 开始看屏:同一时间只允许一个看屏,已被占着时返回 false(调用方报 busy)。
     * 成功时由实现把悬浮胶囊挪到不挡牌桌的位置,结束由 [endWatch] 还原。
     */
    suspend fun beginWatch(): Boolean

    /** 结束看屏:恢复用户原来的胶囊位置,放开占用。可以重复调用。 */
    suspend fun endWatch()

    /** 用户主屏最上面的 App 包名;锁屏、通知栏或系统弹窗盖在上面、读不出时为 null。 */
    suspend fun foreground(): String?

    /** 截一张用户主屏。只有 [foreground] 也是 [packageName] 时才给图。 */
    suspend fun capture(packageName: String): Capture

    /** 同一截图里另外读取指定像素行；不支持行读取的实现可只返回 JPEG。 */
    suspend fun capture(packageName: String, rows: List<Int>): Capture = capture(packageName)

    sealed interface Capture {
        /** 原分辨率的一帧 JPEG。 */
        class Ok(val jpeg: ByteArray, val frame: com.wangzan101.mika.core.screen.uistate.RawFrame? = null) : Capture

        /** 请求像素行时遇到竖屏；画面可用，但不是横屏牌桌。 */
        data object Portrait : Capture

        /** 这一轮不发:锁屏、防截屏、归属变了、画面不可用。 */
        data object Skip : Capture

        /** 无障碍服务不在了(截不到图),看屏该停。 */
        data object Unavailable : Capture
    }
}
