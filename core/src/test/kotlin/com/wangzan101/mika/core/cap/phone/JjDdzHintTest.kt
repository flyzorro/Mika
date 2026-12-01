package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.screen.user.HintHud
import com.wangzan101.mika.core.screen.user.MainScreenPort
import com.wangzan101.mika.core.screen.uistate.RawFrame
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import javax.imageio.ImageIO

class JjDdzHintTest {
    @Test fun joiningMidgameWaitsForNextDealWithoutAdvice() = runTest {
        assertEquals(listOf("下一局开始提示"), watchFrames(listOf("lead", "lead", "lead")))
    }

    @Test fun nextDealResumesBiddingAfterJoiningMidgame() = runTest {
        assertEquals(listOf("下一局开始提示", "不叫"), watchFrames(listOf("lead", "lead", "call_beach", "call_beach")))
    }

    @Test fun unresolvedHistoryWaitsForNextDealOnce() = runTest {
        assertEquals(listOf("不叫", "本局记牌出错，下局再提示", "不叫"),
            watchFrames(listOf("call_beach") + List(20) { "follow" } + listOf("call_beach")))
    }

    @Test fun farmerAdviceUsesObservedLandlordAndHistory() = runTest {
        fun load(name: String): RawFrame {
            val image = ImageIO.read(javaClass.getResourceAsStream("/ddz-jj/$name.jpg")!!)
            return RawFrame(image.width, image.height, JjDdzScreen.ROWS.associateWith { image.getRGB(0, it, image.width, 1, null, 0, image.width) })
        }
        val frames = listOf(load("call_beach")) + List(5) { load("left_turn") } + List(8) { load("follow") }
        var index = 0
        var front = true
        val main = object : MainScreenPort {
            override suspend fun beginWatch() = true
            override suspend fun endWatch() = Unit
            override suspend fun foreground() = if (front) "cn.jj" else "other"
            override suspend fun capture(packageName: String): MainScreenPort.Capture = MainScreenPort.Capture.Skip
            override suspend fun capture(packageName: String, rows: List<Int>): MainScreenPort.Capture {
                if (index >= frames.size) { front = false; return MainScreenPort.Capture.Skip }
                return MainScreenPort.Capture.Ok(byteArrayOf(index.toByte()), frames[index++])
            }
        }
        val hud = object : HintHud {
            override val showing = true
            override suspend fun flash(text: String, ms: Long) = true
        }
        val oldDetect = JjDdzHint.detect
        val oldBid = JjDdzHint.bid
        val oldAdvise = JjDdzHint.advise
        val oldClock = JjDdzHint.clock
        val oldTurnClock = PhoneDdzTurn.clock
        val requests = mutableListOf<String>()
        try {
            JjDdzHint.clock = { testScheduler.currentTime + 1 }
            PhoneDdzTurn.clock = { testScheduler.currentTime + 1 }
            val replay = javaClass.getResourceAsStream("/ddz-jj/replay-bottom-1800.tsv")!!.bufferedReader().use { it.readLines() }
            val hand = JjCards.parse(replay[1])!!
            val plays = replay.drop(2).filter { it.startsWith("36718\t") }.single().substringAfterLast('\t').let { JjCards.parse(it)!! }
            JjDdzHint.detect = { _, jpeg -> if (jpeg.single().toInt() == 0) hand else hand + plays }
            JjDdzHint.bid = { _, _ -> PhoneDdzTurn.BidAdvice(0) }
            JjDdzHint.advise = { _, body -> requests += body; """{"play":[]}""" }
            JjDdzHint.execute(Args(JjDdzHint.def, Json.parseToJsonElement("""{"advisor":"http://mac"}""").jsonObject),
                toolDispatcher(FakeScreen(), mainScreen = main, hintHud = hud).ctx)
            assertEquals("landlord_up", Json.parseToJsonElement(requests.first()).jsonObject["seat"].toString().trim('"'))
            assertEquals("[[\"3\",\"3\"],[]]", Json.parseToJsonElement(requests.first()).jsonObject["history"].toString())
        } finally {
            JjDdzHint.detect = oldDetect; JjDdzHint.bid = oldBid; JjDdzHint.advise = oldAdvise
            JjDdzHint.clock = oldClock; PhoneDdzTurn.clock = oldTurnClock
        }
    }
    @Test fun portraitLobbyCanRemainForSixtyFrames() = runTest {
        var captures = 0
        val main = object : MainScreenPort {
            override suspend fun beginWatch() = true
            override suspend fun endWatch() = Unit
            override suspend fun foreground() = if (captures < 60) "cn.jj" else "other"
            override suspend fun capture(packageName: String): MainScreenPort.Capture = MainScreenPort.Capture.Skip
            override suspend fun capture(packageName: String, rows: List<Int>): MainScreenPort.Capture {
                if (captures >= 60) return MainScreenPort.Capture.Skip
                captures++
                return MainScreenPort.Capture.Portrait
            }
        }
        val hud = object : HintHud {
            override val showing = true
            override suspend fun flash(text: String, ms: Long): Boolean = error("大厅不应提示")
        }
        val oldClock = JjDdzHint.clock
        val oldDetect = JjDdzHint.detect
        try {
            JjDdzHint.clock = { testScheduler.currentTime }
            JjDdzHint.detect = { _, _ -> error("大厅不应认牌") }
            val result = JjDdzHint.execute(Args(JjDdzHint.def, Json.parseToJsonElement("""{"advisor":"http://mac"}""").jsonObject),
                toolDispatcher(FakeScreen(), mainScreen = main, hintHud = hud).ctx)
            assertEquals(60, captures)
            assertEquals("app_left", result.content["stopped"]?.toString()?.trim('"'))
        } finally { JjDdzHint.clock = oldClock; JjDdzHint.detect = oldDetect }
    }

    @Test fun stableTurnRecognizesEveryCapturedFrame() = runTest {
        val image = ImageIO.read(javaClass.getResourceAsStream("/ddz-jj/lead.jpg")!!)
        val frame = RawFrame(image.width, image.height, JjDdzScreen.ROWS.associateWith { image.getRGB(0, it, image.width, 1, null, 0, image.width) })
        var reads = 0
        var detects = 0
        val capturedAt = mutableListOf<Long>()
        val main = object : MainScreenPort {
            override suspend fun beginWatch() = true
            override suspend fun endWatch() = Unit
            override suspend fun foreground() = if (reads < 6) "cn.jj" else "other"
            override suspend fun capture(packageName: String): MainScreenPort.Capture = error("应请求像素行")
            override suspend fun capture(packageName: String, rows: List<Int>): MainScreenPort.Capture {
                if (reads >= 6) return MainScreenPort.Capture.Skip
                assertEquals("cn.jj", packageName)
                assertEquals(JjDdzScreen.ROWS, rows)
                capturedAt += testScheduler.currentTime
                reads++
                return MainScreenPort.Capture.Ok(byteArrayOf(1), frame)
            }
        }
        val hud = object : HintHud {
            override val showing = true
            override suspend fun flash(text: String, ms: Long) = true
        }
        val oldDetect = JjDdzHint.detect
        val oldClock = JjDdzHint.clock
        val oldBid = JjDdzHint.bid
        try {
            JjDdzHint.clock = { testScheduler.currentTime }
            JjDdzHint.bid = { _, _ -> PhoneDdzTurn.BidAdvice(0) }
            JjDdzHint.detect = { _, _ ->
                detects++
                (0 until 17).map { i -> JjCard(DdzCards.RANKS[i / 2], 100.0 + i * 45, 770.0, 130.0 + i * 45, 850.0, 0.99) }
            }
            JjDdzHint.execute(Args(JjDdzHint.def, Json.parseToJsonElement("""{"advisor":"http://mac"}""").jsonObject),
                toolDispatcher(FakeScreen(), mainScreen = main, hintHud = hud).ctx)
            assertEquals(6, reads)
            assertEquals(5, detects)
            assertEquals(listOf(300L, 300L, 300L, 300L, 300L), capturedAt.zipWithNext { a, b -> b - a })
        } finally { JjDdzHint.detect = oldDetect; JjDdzHint.clock = oldClock; JjDdzHint.bid = oldBid }
    }
    private suspend fun TestScope.watchFrames(names: List<String>, unreadable: Boolean = false): List<String> {
        val frames = names.map { name ->
            val image = ImageIO.read(javaClass.getResourceAsStream("/ddz-jj/$name.jpg")!!)
            RawFrame(image.width, image.height, JjDdzScreen.ROWS.associateWith { image.getRGB(0, it, image.width, 1, null, 0, image.width) })
        }
        var index = 0
        var front = true
        val main = object : MainScreenPort {
            override suspend fun beginWatch() = true
            override suspend fun endWatch() = Unit
            override suspend fun foreground() = if (front) "cn.jj" else "other"
            override suspend fun capture(packageName: String): MainScreenPort.Capture = error("应请求像素行")
            override suspend fun capture(packageName: String, rows: List<Int>): MainScreenPort.Capture {
                if (index >= frames.size) { front = false; return MainScreenPort.Capture.Skip }
                return MainScreenPort.Capture.Ok(byteArrayOf(index.toByte()), frames[index++])
            }
        }
        val flashes = mutableListOf<String>()
        val hud = object : HintHud {
            override val showing = true
            override suspend fun flash(text: String, ms: Long): Boolean { flashes += text; return true }
        }
        val oldDetect = JjDdzHint.detect
        val oldClock = JjDdzHint.clock
        val oldBid = JjDdzHint.bid
        try {
            JjDdzHint.clock = { testScheduler.currentTime }
            JjDdzHint.detect = { _, jpeg ->
                assertEquals(index - 1, jpeg.single().toInt())
                val name = names[index - 1]
                if (unreadable) emptyList() else (0 until 17).map { i ->
                    JjCard(DdzCards.RANKS[i / 2], 100.0 + i * 45, 770.0, 130.0 + i * 45, 850.0, 0.99)
                } + if (name == "follow") listOf(JjCard("3", 1600.0, 200.0, 1630.0, 280.0, 0.99)) else emptyList()
            }
            JjDdzHint.bid = { _, _ -> PhoneDdzTurn.BidAdvice(0) }
            JjDdzHint.execute(Args(JjDdzHint.def, Json.parseToJsonElement("""{"advisor":"http://mac"}""").jsonObject),
                toolDispatcher(FakeScreen(), mainScreen = main, hintHud = hud).ctx)
            return flashes
        } finally { JjDdzHint.detect = oldDetect; JjDdzHint.clock = oldClock; JjDdzHint.bid = oldBid }
    }

    @Test fun onlyPassFlashesOnce() = runTest {
        assertEquals(listOf("下一局开始提示"), watchFrames(listOf("only_pass", "only_pass")))
    }

    @Test fun leadWithoutHistoryDoesNotInventAdvice() = runTest {
        assertEquals(listOf("下一局开始提示"), watchFrames(listOf("lead", "lead")))
    }

    @Test fun followWithoutHistoryDoesNotInventAdvice() = runTest {
        assertEquals(listOf("下一局开始提示"), watchFrames(listOf("follow", "follow")))
    }

    @Test fun opponentTurnNeverFlashes() = runTest {
        assertEquals(emptyList<String>(), watchFrames(listOf("left_turn", "right_turn")))
    }

    @Test fun unknownTurnDoesNotInventAdvice() = runTest {
        assertEquals(listOf("下一局开始提示"), watchFrames(listOf("lead", "my_cards_flying", "lead")))
    }

    @Test fun unreadableHandNeverSuggestsAction() = runTest {
        assertEquals(listOf("认不出"), watchFrames(listOf("lead"), unreadable = true))
    }

    @Test fun unavailableScreenReleasesWatch() = runTest {
        var ended = false
        val main = object : MainScreenPort {
            override suspend fun beginWatch() = true
            override suspend fun endWatch() { ended = true }
            override suspend fun foreground(): String? = null
            override suspend fun capture(packageName: String): MainScreenPort.Capture = MainScreenPort.Capture.Unavailable
        }
        val hud = object : HintHud {
            override val showing = true
            override suspend fun flash(text: String, ms: Long) = true
        }
        val result = JjDdzHint.execute(Args(JjDdzHint.def, Json.parseToJsonElement("""{"advisor":"http://mac"}""").jsonObject),
            toolDispatcher(FakeScreen(), mainScreen = main, hintHud = hud).ctx)
        assertEquals("screen_unavailable", result.content["stopped"]?.toString()?.trim('"'))
        org.junit.Assert.assertTrue(result.content["detail"].toString().contains("无线调试"))
        assertEquals(true, ended)
    }

    @Test fun cancellationReleasesWatch() = runTest {
        var ended = false
        val main = object : MainScreenPort {
            override suspend fun beginWatch() = true
            override suspend fun endWatch() { ended = true }
            override suspend fun foreground() = "other"
            override suspend fun capture(packageName: String): MainScreenPort.Capture = MainScreenPort.Capture.Skip
        }
        val hud = object : HintHud {
            override val showing = true
            override suspend fun flash(text: String, ms: Long) = true
        }
        val task = launch {
            JjDdzHint.execute(Args(JjDdzHint.def, Json.parseToJsonElement("""{"advisor":"http://mac"}""").jsonObject),
                toolDispatcher(FakeScreen(), mainScreen = main, hintHud = hud).ctx)
        }
        runCurrent()
        task.cancelAndJoin()
        assertEquals(true, ended)
    }

    @Test fun repeatedCardServiceFailuresStopWatch() = runTest {
        val image = ImageIO.read(javaClass.getResourceAsStream("/ddz-jj/lead.jpg")!!)
        val frame = RawFrame(image.width, image.height, JjDdzScreen.ROWS.associateWith { image.getRGB(0, it, image.width, 1, null, 0, image.width) })
        val main = object : MainScreenPort {
            override suspend fun beginWatch() = true
            override suspend fun endWatch() = Unit
            override suspend fun foreground() = "cn.jj"
            override suspend fun capture(packageName: String): MainScreenPort.Capture = error("应请求像素行")
            override suspend fun capture(packageName: String, rows: List<Int>): MainScreenPort.Capture = MainScreenPort.Capture.Ok(byteArrayOf(1), frame)
        }
        val hud = object : HintHud {
            override val showing = true
            override suspend fun flash(text: String, ms: Long) = true
        }
        val oldDetect = JjDdzHint.detect
        val oldClock = JjDdzHint.clock
        try {
            JjDdzHint.clock = { testScheduler.currentTime }
            JjDdzHint.detect = { _, _ -> null }
            val result = JjDdzHint.execute(Args(JjDdzHint.def, Json.parseToJsonElement("""{"advisor":"http://mac"}""").jsonObject),
                toolDispatcher(FakeScreen(), mainScreen = main, hintHud = hud).ctx)
            assertEquals("service_down", result.content["stopped"]?.toString()?.trim('"'))
        } finally { JjDdzHint.detect = oldDetect; JjDdzHint.clock = oldClock }
    }

    @Test fun timeoutAndLeavingGameStopWatch() = runTest {
        val main = object : MainScreenPort {
            override suspend fun beginWatch() = true
            override suspend fun endWatch() = Unit
            override suspend fun foreground() = "other"
            override suspend fun capture(packageName: String): MainScreenPort.Capture = MainScreenPort.Capture.Skip
        }
        val hud = object : HintHud {
            override val showing = true
            override suspend fun flash(text: String, ms: Long) = true
        }
        val oldClock = JjDdzHint.clock
        try {
            JjDdzHint.clock = { testScheduler.currentTime }
            val args = Args(JjDdzHint.def, Json.parseToJsonElement("""{"advisor":"http://mac"}""").jsonObject)
            val ctx = toolDispatcher(FakeScreen(), mainScreen = main, hintHud = hud).ctx
            val left = JjDdzHint.execute(args, ctx)
            assertEquals("app_left", left.content["stopped"]?.toString()?.trim('"'))
            var reads = 0
            JjDdzHint.clock = { if (++reads <= 2) 0 else 3_600_000L }
            val timeout = JjDdzHint.execute(args, ctx)
            assertEquals("timeout", timeout.content["stopped"]?.toString()?.trim('"'))
        } finally { JjDdzHint.clock = oldClock }
    }

    @Test fun missedTurnAndHandDriftDoNotInventAdvice() = runTest {
        val image = ImageIO.read(javaClass.getResourceAsStream("/ddz-jj/lead.jpg")!!)
        fun frame(changed: Boolean) = RawFrame(image.width, image.height, JjDdzScreen.ROWS.associateWith {
            if (it == 1050) IntArray(image.width) { if (changed) 0xffb4b4b4.toInt() else 0xff000000.toInt() }
            else image.getRGB(0, it, image.width, 1, null, 0, image.width)
        })
        val frames = listOf(frame(false), frame(true))
        var calls = 0
        var reads = 0
        var front = true
        val main = object : MainScreenPort {
            override suspend fun beginWatch() = true
            override suspend fun endWatch() = Unit
            override suspend fun foreground() = if (front) "cn.jj" else "other"
            override suspend fun capture(packageName: String): MainScreenPort.Capture = error("应请求像素行")
            override suspend fun capture(packageName: String, rows: List<Int>): MainScreenPort.Capture {
                if (reads >= frames.size) { front = false; return MainScreenPort.Capture.Skip }
                return MainScreenPort.Capture.Ok(byteArrayOf(1), frames[reads++])
            }
        }
        val flashes = mutableListOf<String>()
        val hud = object : HintHud {
            override val showing = true
            override suspend fun flash(text: String, ms: Long): Boolean { flashes += text; return true }
        }
        val oldDetect = JjDdzHint.detect
        val oldAdvise = JjDdzHint.advise
        val oldClock = JjDdzHint.clock
        try {
            JjDdzHint.clock = { testScheduler.currentTime }
            JjDdzHint.advise = { _, _ -> """{"play":["3"]}""" }
            JjDdzHint.detect = { _, _ ->
                calls++
                (if (calls == 1) 0 until 20 else 1 until 20).map { i ->
                    JjCard(DdzCards.RANKS[i / 2], 100.0 + i * 45, 770.0, 130.0 + i * 45, 850.0, 0.99)
                }
            }
            JjDdzHint.execute(Args(JjDdzHint.def, Json.parseToJsonElement("""{"advisor":"http://mac"}""").jsonObject),
                toolDispatcher(FakeScreen(), mainScreen = main, hintHud = hud).ctx)
            assertEquals(listOf("下一局开始提示"), flashes)
        } finally { JjDdzHint.detect = oldDetect; JjDdzHint.advise = oldAdvise; JjDdzHint.clock = oldClock }
    }

    @Test fun persistentBidClearsOnOpponentTurnAndWatchEnd() = runTest {
        fun frame(name: String): RawFrame {
            val image = ImageIO.read(javaClass.getResourceAsStream("/ddz-jj/$name.jpg")!!)
            return RawFrame(image.width, image.height, JjDdzScreen.ROWS.associateWith { image.getRGB(0, it, image.width, 1, null, 0, image.width) })
        }
        val frames = listOf(frame("call_beach"), frame("left_turn"), frame("call_beach"))
        var index = 0
        val events = mutableListOf<String>()
        val main = object : MainScreenPort {
            override suspend fun beginWatch() = true
            override suspend fun endWatch() = Unit
            override suspend fun foreground() = "cn.jj"
            override suspend fun capture(packageName: String) = MainScreenPort.Capture.Skip
            override suspend fun capture(packageName: String, rows: List<Int>): MainScreenPort.Capture =
                if (index == frames.size) MainScreenPort.Capture.Unavailable else MainScreenPort.Capture.Ok(byteArrayOf((index++).toByte()), frames[index - 1])
        }
        val hud = object : HintHud {
            override val showing = true
            override suspend fun flash(text: String, ms: Long) = true
            override suspend fun show(text: String): Boolean { events += "show:$text"; return true }
            override suspend fun clear() { events += "clear" }
        }
        val oldDetect = JjDdzHint.detect; val oldBid = JjDdzHint.bid; val oldClock = JjDdzHint.clock
        try {
            JjDdzHint.clock = { testScheduler.currentTime + 1 }
            JjDdzHint.detect = { _, jpeg -> (0 until 17).map { i -> JjCard(if (jpeg[0].toInt() == 2 && i == 16) "Q" else DdzCards.RANKS[i / 2], 100.0 + i * 45, 770.0, 130.0 + i * 45, 850.0, 0.99) } }
            JjDdzHint.bid = { _, _ -> PhoneDdzTurn.BidAdvice(0) }
            JjDdzHint.execute(Args(JjDdzHint.def, Json.parseToJsonElement("""{"advisor":"http://mac"}""").jsonObject), toolDispatcher(FakeScreen(), mainScreen = main, hintHud = hud).ctx)
            assertEquals(listOf("show:不叫", "clear", "show:不叫", "clear"), events)
        } finally { JjDdzHint.detect = oldDetect; JjDdzHint.bid = oldBid; JjDdzHint.clock = oldClock }
    }

    @Test fun callFlashesOnceForSameTurn() = runTest {
        val image = ImageIO.read(javaClass.getResourceAsStream("/ddz-jj/call_beach.jpg")!!)
        val frame = RawFrame(image.width, image.height, JjDdzScreen.ROWS.associateWith { image.getRGB(0, it, image.width, 1, null, 0, image.width) })
        var calls = 0
        var reads = 0
        var front = true
        val main = object : MainScreenPort {
            override suspend fun beginWatch() = true
            override suspend fun endWatch() = Unit
            override suspend fun foreground() = if (front) "cn.jj" else "other"
            override suspend fun capture(packageName: String): MainScreenPort.Capture = error("应请求像素行")
            override suspend fun capture(packageName: String, rows: List<Int>): MainScreenPort.Capture {
                if (++reads > 3) { front = false; return MainScreenPort.Capture.Skip }
                return MainScreenPort.Capture.Ok(byteArrayOf(1), frame)
            }
        }
        val flashes = mutableListOf<String>()
        val hud = object : HintHud {
            override val showing = true
            override suspend fun flash(text: String, ms: Long): Boolean { flashes += text; return true }
        }
        val originalDetect = JjDdzHint.detect
        val originalBid = JjDdzHint.bid
        val originalClock = JjDdzHint.clock
        try {
            JjDdzHint.clock = { testScheduler.currentTime }
            JjDdzHint.detect = { _, _ ->
                calls++
                (0 until 17).map { i -> JjCard(DdzCards.RANKS[i / 2], 100.0 + i * 45, 770.0, 130.0 + i * 45, 850.0, 0.99) }
            }
            JjDdzHint.bid = { _, _ -> PhoneDdzTurn.BidAdvice(2) }
            JjDdzHint.execute(Args(JjDdzHint.def, Json.parseToJsonElement("""{"advisor":"http://mac"}""").jsonObject), toolDispatcher(FakeScreen(), mainScreen = main, hintHud = hud).ctx)
            assertEquals(listOf("叫 2 分"), flashes)
        } finally {
            JjDdzHint.detect = originalDetect
            JjDdzHint.bid = originalBid
            JjDdzHint.clock = originalClock
        }
    }
}
