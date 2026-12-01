package com.wangzan101.mika.core.screen.user

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Test

/** 不支持视频流的主屏端口不能退回无障碍截图。 */
class MainScreenVideoPortTest {
    @Test fun unavailableByDefault() = runTest {
        val screen = object : MainScreenPort {
            override suspend fun beginWatch() = true
            override suspend fun endWatch() = Unit
            override suspend fun foreground(): String? = null
            override suspend fun capture(packageName: String): MainScreenPort.Capture = error("不能退回截图")
        }
        assertFalse(screen.beginVideo())
    }
}
