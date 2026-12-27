package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.screen.uistate.RawFrame
import com.wangzan101.mika.core.screen.user.HintHud
import com.wangzan101.mika.core.screen.user.MainScreenPort
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.imageio.ImageIO

/** 现场帧仅保留按钮、闹钟、地主和立牌识别用的像素行；牌框取同帧 /cards 响应。 */
class JjDdzHintLiveReplayTest {
    private data class Sample(val frame: RawFrame, val cards: List<JjCard>, val number: Int = -1, val at: Long? = null, val failed: Boolean = false)

    private fun replay(name: String): List<Sample> {
        val image = ImageIO.read(javaClass.getResourceAsStream("/ddz-jj/$name-rows.png")!!)
        val lines = javaClass.getResourceAsStream("/ddz-jj/$name.tsv")!!.bufferedReader().use { it.readLines() }
        return lines.mapIndexed { index, line ->
            val rows = JjDdzScreen.ROWS.mapIndexed { row, y ->
                y to image.getRGB(0, index * JjDdzScreen.ROWS.size + row, image.width, 1, null, 0, image.width)
            }.toMap()
            Sample(RawFrame(image.width, 1080, rows), JjCards.parse(line.substringAfter('\t'))!!, line.substringBefore('\t').toInt())
        }
    }

    private fun call(cards: List<JjCard>): Sample {
        val image = ImageIO.read(javaClass.getResourceAsStream("/ddz-jj/call_beach.jpg")!!)
        val rows = JjDdzScreen.ROWS.associateWith { image.getRGB(0, it, image.width, 1, null, 0, image.width) }
        return Sample(RawFrame(image.width, image.height, rows), cards.filter { it.cy >= 700 })
    }

    private suspend fun TestScope.watch(samples: List<Sample>, events: MutableList<String> = mutableListOf()): Pair<List<String>, List<String>> {
        var index = 0
        var front = true
        val main = object : MainScreenPort {
            override suspend fun beginWatch() = true
            override suspend fun endWatch() = Unit
            override suspend fun foreground() = if (front) "cn.jj" else "other"
            override suspend fun capture(packageName: String): MainScreenPort.Capture = MainScreenPort.Capture.Skip
            override suspend fun capture(packageName: String, rows: List<Int>): MainScreenPort.Capture {
                if (index == samples.size) { front = false; return MainScreenPort.Capture.Skip }
                val current = samples[index].at
                val previous = samples.getOrNull(index - 1)?.at
                delay(if (current != null && previous != null) (current - previous - 300).coerceAtLeast(0) else 600)
                return MainScreenPort.Capture.Ok(byteArrayOf((index shr 24).toByte(), (index shr 16).toByte(), (index shr 8).toByte(), index.toByte()), samples[index++].frame)
            }
        }
        val flashes = mutableListOf<String>()
        val requests = mutableListOf<String>()
        val hud = object : HintHud {
            override val showing = true
            override suspend fun flash(text: String, ms: Long): Boolean { flashes += text; return true }
            override suspend fun show(text: String): Boolean { events += "show:$text"; flashes += text; return true }
            override suspend fun clear() { events += "clear" }
        }
        val oldDetect = JjDdzHint.detect
        val oldBid = JjDdzHint.bid
        val oldAdvise = JjDdzHint.advise
        val oldClock = JjDdzHint.clock
        val oldTurnClock = PhoneDdzTurn.clock
        try {
            JjDdzHint.clock = { testScheduler.currentTime + 1 }
            PhoneDdzTurn.clock = { testScheduler.currentTime + 1 }
            JjDdzHint.detect = { _, jpeg -> samples[java.nio.ByteBuffer.wrap(jpeg).int].let { if (it.failed) null else it.cards } }
            JjDdzHint.bid = { _, _ -> PhoneDdzTurn.BidAdvice(0) }
            JjDdzHint.advise = { _, body ->
                requests += body
                if (body.contains("\"6\"") && requests.size == 1) """{"play":["6"]}""" else """{"play":[]}"""
            }
            JjDdzHint.execute(Args(JjDdzHint.def, Json.parseToJsonElement("""{"advisor":"http://mac"}""").jsonObject),
                toolDispatcher(FakeScreen(), mainScreen = main, hintHud = hud).ctx)
            return flashes to requests
        } finally {
            JjDdzHint.detect = oldDetect; JjDdzHint.bid = oldBid; JjDdzHint.advise = oldAdvise
            JjDdzHint.clock = oldClock; PhoneDdzTurn.clock = oldTurnClock
        }
    }

    /** 指向设备拉回的 hint-replay-*.gz，即可在测试中回放整手。 */
    internal suspend fun TestScope.watchReplayFile(file: java.io.File): Pair<List<String>, List<String>> =
        watch(JjHintReplay.read(file).map { Sample(it.frame, it.cards.orEmpty(), at = it.at, failed = it.cards == null) })

    private fun recorded(name: String): List<Sample> =
        JjHintReplay.read(javaClass.getResourceAsStream("/ddz-jj/$name.gz")!!).map {
            Sample(it.frame, it.cards.orEmpty(), at = it.at, failed = it.cards == null)
        }

    private fun assertTracked(flashes: List<String>) {
        assertFalse("flashes=$flashes", "本局记牌出错，下局再提示" in flashes || "下一局开始提示" in flashes)
    }

    @Test fun delayedPassBubbleDoesNotCountAgainAfterTheBomb() = runTest {
        val frames = recorded("late-bomb-pass")
        val (flashes, requests) = watch(listOf(call(frames.first().cards)) + frames)
        // 炸弹前已经在正常给提示。随后实录保留我出 J、左家出大王和下一次过牌。
        assertTrue("requests=$requests", requests.any { it.contains("""["5","5"],["6","6"]]""") })
        assertTracked(flashes)
    }

    @Test fun settlementRevealDoesNotStartAHand() = runTest {
        val frames = recorded("spring-settlement-reveal")
        val nextCall = recorded("late-small-joker").first()
        val (flashes, requests) = watch(listOf(call(frames.first().cards)) + frames + nextCall)
        assertEquals(listOf("不叫", "不叫"), flashes)
        assertTrue("requests=$requests", requests.isEmpty())
    }

    @Test fun returningHandAfterAnOpponentFinishesDoesNotStartAHand() = runTest {
        // 过场暂时收起手牌。牌回来后，右家的末张仍在桌上，立牌已归零。
        val opening = recorded("fast-bj-play").take(2)
        val ending = recorded("settlement-winner-zero")
        val nextCall = recorded("late-small-joker").first()
        assertEquals(mapOf(DdzSide.Left to 11, DdzSide.Right to 0), JjDdzScreen.counts(ending.last().frame))
        val (flashes, requests) = watch(opening + ending + nextCall)
        assertEquals(listOf("不叫", "不叫"), flashes)
        assertTrue("requests=$requests", requests.isEmpty())
    }

    @Test fun incompleteOpeningReadsDoNotHideTheNextDeals() = runTest {
        // 第 12、13 手开局先读到一张低分牌。随后读稳 17 张，底牌翻开时牌框短暂落在左家。
        val (flashes, requests) = watch(recorded("uncertain-first-deal"))
        assertTracked(flashes)
        val histories = requests.map { Json.parseToJsonElement(it).jsonObject.getValue("history").toString() }
        assertTrue("histories=$histories", """[["4"],["5"]]""" in histories)
        assertTrue("histories=$histories", """[["8","8","8","3"],["10","10","10","4"]]""" in histories)
    }

    @Test fun clockReturnWaitsForOpponentPlayWhenTheirCountDropped() = runTest {
        val (flashes, requests) = watch(recorded("late-small-joker"))
        assertTracked(flashes)
        assertTrue("requests=$requests", requests.any { request ->
            Json.parseToJsonElement(request).jsonObject.getValue("history").toString()
                .endsWith("""["A"],[],["SJ"],[],[],["9","9"],["K","K"]]""")
        })
    }

    @Test fun visibleHintSurvivesAnEmptyHandRead() = runTest {
        val frames = recorded("fast-bj-play")
        val lead = frames.indexOfFirst { JjDdzScreen.read(it.frame).phase == DdzPhase.Lead }
        val firstLead = frames[lead]
        val empty = firstLead.copy(cards = emptyList(), at = firstLead.at!! + 300)
        val (flashes, _) = watch(frames.take(lead + 1) + empty)
        assertEquals(listOf("不叫", "出 6"), flashes)
    }

    /** 真机 2026-12-25 自动出牌实录:左家出大王,游戏替我过牌,右家不出,左家再领出。
     *  编号重复的帧当时没存图:牌取服务器日志,像素沿用画面相同的前一帧。 */
    private fun autoPassedBigJoker(
        name: String, landlord: DdzSeat, before: List<List<String>>, after: List<List<String>>, turn: DdzSeat = DdzSeat.Right,
        myTurn: Boolean = true,
    ) {
        val s = JjDdzTurn.Session("http://mac:3426", 1)
        val tracker = DdzTracker(DdzSettlingPolicy.HUMAN).also { it.restore(landlord, emptyList(), before, turn) }
        s.tracker = tracker
        replay(name).forEach { sample ->
            val table = JjCards.table(sample.cards, sample.frame.width)
            JjDdzTurn.observeFrame(s, table, JjDdzScreen.read(sample.frame), 0, JjDdzScreen.counts(sample.frame, includeZero = false))
        }
        assertEquals("trace=${tracker.trace}", null, tracker.broken)
        assertEquals("trace=${tracker.trace}", before + after, tracker.history)
        assertEquals("trace=${tracker.trace}", myTurn, tracker.ready())
    }

    @Test fun nightTableCountsAreReadInEveryFrame() {
        fun counts(name: String) = replay(name).associate { it.number to JjDdzScreen.counts(it.frame) }
        fun both(left: Int, right: Int) = mapOf(DdzSide.Left to left, DdzSide.Right to right)
        assertEquals((6..20).associateWith { if (it < 10) both(6, 15) else if (it < 13) both(5, 15) else both(4, 15) }, counts("auto-pass-bj-nine"))
        assertEquals((2..20).associateWith { if (it < 4) both(4, 3) else if (it < 7) both(4, 2) else if (it < 15) both(3, 2) else both(1, 2) },
            counts("auto-pass-bj-fives"))
    }

    @Test fun bigJokerOverMyTwoIsRecordedWhenTheGamePassesForMe() = autoPassedBigJoker(
        "auto-pass-bj-nine", DdzSeat.Left,
        """9876543 789XJQK - - 7 Q A 2 - - 5 A 2 - - KKK3 - - 7 2""".moves(),
        """- B - - 9""".moves(),
    )

    @Test fun bigJokerOverTheLandlordsTwoIsRecordedWhenTheGamePassesForMe() = autoPassedBigJoker(
        "auto-pass-bj-fives", DdzSeat.Right,
        """76543 AKQJX - - 3334 - QQQ5 - - 66 99 - AA - - 88 XX 22 - - 9 2 - S - - 777 - - K - - J - - X J - A""".moves(),
        """2 B - - 55""".moves(),
    )

    @Test fun newLeadRightAfterTheBigJokerIsRecordedWhenMyPassIsNotShown() = autoPassedBigJoker(
        "fast-pair-lead", DdzSeat.Right,
        """5 X K A 2 - - 876543 - 987654 QJX987 - - 4 Q - K""".moves(),
        """- B - - 33 -""".moves(), turn = DdzSeat.Me,
    )

    @Test fun twosUnderTheFlashAreRecordedFromTheNightTableCounts() = autoPassedBigJoker(
        "flash-twos", DdzSeat.Right,
        """X J K A 2 - S - B - - 3334 - - 55999 - - 88""".moves(),
        """QQ AA - 22 - - 8""".moves(), myTurn = false,
    )

    private fun String.moves() = split(' ').map { move ->
        move.filter { it != '-' }.map { when (it) { 'X' -> "10"; 'S' -> "SJ"; 'B' -> "BJ"; else -> it.toString() } }
    }

    @Test fun bigJokerIsRecordedAfterSingleFrameOfMyButtons() = runTest {
        // 第 11 手：我出大王时左家的不出还在读稳，接着两家不出，我再领出。
        val (flashes, requests) = watch(recorded("fast-bj-play"))
        assertTracked(flashes)
        assertEquals(
            """[["3","3"],["8","8"],["10","10"],["K","K"],["A","A"],[],[],["10"],["K"],["2"],["SJ"],[],["BJ"],[],[]]""",
            Json.parseToJsonElement(requests.last()).jsonObject.getValue("history").toString(),
        )
    }

    @Test fun myQueenFollowsLeftPlayThatSettlesAfterIPlay() = runTest {
        // 第 13 手：左家的 4 刚读稳，右家闹钟已经亮，我的 Q 应排在两家之间。
        val (flashes, requests) = watch(recorded("queued-q-play"))
        assertTracked(flashes)
        assertEquals(
            """[["3"],["4"],["Q"],["K"],["SJ"],[],["BJ"],[],[],["Q"],[]]""",
            Json.parseToJsonElement(requests.last()).jsonObject.getValue("history").toString(),
        )
    }

    @Test fun visiblePlayConfirmsHandDifferenceWhenMyButtonsAreMissed() = runTest {
        // 跳过第一次跟牌按钮，仍能从桌面 Q 和手牌差额确认自出。
        val frames = recorded("queued-q-play")
        fun follow(sample: Sample) = JjDdzScreen.read(sample.frame).phase == DdzPhase.Follow
        val before = frames.takeWhile { !follow(it) }
        val samples = before + frames.drop(before.size).dropWhile(::follow)
        val (flashes, requests) = watch(samples)
        assertTracked(flashes)
        assertEquals(
            """[["3"],["4"],["Q"],["K"],["SJ"],[],["BJ"],[],[],["Q"],[]]""",
            Json.parseToJsonElement(requests.last()).jsonObject.getValue("history").toString(),
        )
    }

    @Test fun doublePassBeforeTableClearsIsRecordedInOrder() = runTest {
        // 第 14 手：左家和我快速过 KK，气泡清掉后右家领 4。
        val (flashes, requests) = watch(recorded("fast-double-pass"))
        assertTracked(flashes)
        assertEquals(
            """[["3","3"],["5","5"],["7","7"],["J","J"],["K","K"],[],[],["4"],["J"]]""",
            Json.parseToJsonElement(requests.last()).jsonObject.getValue("history").toString(),
        )
    }

    @Test fun smallJokerPrecedesThePassOnTheNextTurn() = runTest {
        // 第 17 手：先以小王压 2，再对大王过牌。左家接着领顺子时仍有提示。
        val frames = recorded("queued-sj-play")
        assertTrue(frames.any { JjCards.table(it.cards, it.frame.width).mine == DdzSeen.Cards(listOf("SJ")) })
        val (flashes, _) = watch(frames)
        assertTracked(flashes)
        assertEquals("不出", flashes.last())
    }

    @Test fun recordedFileCanDriveHintWatch() = runTest {
        val dir = java.nio.file.Files.createTempDirectory("jj-watch-replay").toFile()
        try {
            val sample = call(replay("live-hand-drift")[0].cards)
            JjHintReplay { dir }.record(1, 1_000, sample.frame, sample.cards)
            val (flashes, _) = watchReplayFile(dir.listFiles()!!.single())
            assertTrue("flashes=$flashes", "不叫" in flashes)
        } finally { dir.deleteRecursively() }
    }

    @Test fun myPassWhileOpponentPassSettlesDoesNotBreakHistory() = runTest {
        val frames = replay("live-hand-drift")
        // 现场录制止于过牌：再用同一组像素行模拟右家领 7、左家过，检验下一次请求的完整历史。
        fun rightSeven(sample: Sample) = sample.copy(cards = sample.cards.map { card ->
            if (card.rank == "2" && card.cy in 160.0..450.0 && card.cx > 1400) card.copy(rank = "7") else card
        })
        fun frame(number: Int) = frames.single { it.number == number }
        val samples = listOf(call(frames[0].cards)) + frames.filter { it.number < 20 }.flatMap { listOf(it, it) } +
            frames.filter { it.number >= 20 } + List(4) { frame(24) } + List(4) { rightSeven(frame(20)) } + List(12) { rightSeven(frame(22)) }
        val events = mutableListOf<String>()
        val (flashes, requests) = watch(samples, events)
        assertTrue("events=$events", events.zipWithNext().any { (a, b) -> a.startsWith("show:") && b == "clear" })
        assertTrue("events=$events", events.count { it.startsWith("show:") } >= 3)
        assertTrue("events=$events", events.last() == "clear")
        assertTrue("requests=$requests flashes=$flashes", requests.size >= 3)
        assertTrue("last=${requests.last()}", requests.last().contains("\"history\":[[\"4\"],[\"6\"],[\"K\"],[\"A\"],[],[\"2\"],[],[],[\"7\"],[]]"))
        assertFalse("flashes=$flashes", "下一局开始提示" in flashes)
    }

    @Test fun newDealWithOpponentBiddingIsNotMidgame() = runTest {
        val old = replay("live-hand-drift")
        val next = replay("live-next-hand")
        val samples = listOf(call(old[0].cards)) + List(6) { next[0] } + next.drop(1).flatMap { listOf(it, it, it) }
        val (flashes, requests) = watch(samples)
        assertFalse("flashes=$flashes", "下一局开始提示" in flashes)
        assertTrue("requests=$requests flashes=$flashes", requests.isNotEmpty())
    }
}
