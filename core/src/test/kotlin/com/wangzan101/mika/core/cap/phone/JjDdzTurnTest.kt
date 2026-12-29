package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.tool.ArgError
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.screen.uistate.RawFrame
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.VisibleTextLine
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import javax.imageio.ImageIO

/** 牌由电脑认:测试里 [JjDdzTurn.detect] 按顺序回预先摆好的牌,用完了回 null(连着认不了就停下,测试也就结束)。 */
class JjDdzTurnTest {
    @get:Rule val temp = TemporaryFolder()
    private var now = 0L

    @Before fun stub() {
        PhoneDdzTurn.probeAdvisor = { true }
        PhoneDdzTurn.adviseBid = { _, _ -> null }
        PhoneDdzTurn.advise = { _, _ -> null }
        PhoneDdzTurn.clock = { now }
        JjDdzTurn.think = {}
    }

    @After fun restore() {
        PhoneDdzTurn.probeAdvisor = DdzAdvisor::probe
        PhoneDdzTurn.clock = System::currentTimeMillis
        JjDdzTurn.detect = JjCards::detect
    }

    private fun frame(name: String): RawFrame {
        val image = ImageIO.read(javaClass.getResourceAsStream("/ddz-jj/$name.jpg")!!)
        return RawFrame(image.width, image.height, JjDdzScreen.ROWS.associateWith { image.getRGB(0, it, image.width, 1, null, 0, image.width) })
    }

    private open class Game(var app: String, var frame: RawFrame, private val dump: File? = null) : ScreenPort by FakeScreen() {
        val taps = mutableListOf<Pair<Int, Int>>()
        private var shots = 0
        override suspend fun peek() = ScreenSnapshot("p1", app, emptyList(), frame.width, frame.height)
        override suspend fun rawFrame(rows: List<Int>) = frame
        override suspend fun quickShot() = byteArrayOf((++shots).toByte())
        override fun jjDumpDirectory() = dump
        override suspend fun quickTap(x: Int, y: Int): Boolean { taps += x to y; return true }
        override suspend fun pressAt(x: Int, y: Int, holdMs: Long): Boolean = quickTap(x, y)
    }

    /** 手牌一排:点数框从 x=500 起每张 96,上沿平放 770、抬起 735。 */
    private fun hand(ranks: List<String>, lifted: Set<Int> = emptySet()) = ranks.mapIndexed { i, r ->
        val y = if (i in lifted) 735.0 else 770.0
        JjCard(r, 500.0 + i * 96, y, 545.0 + i * 96, y + 78, 0.99)
    }

    private fun replies(vararg frames: List<JjCard>) {
        val queue = ArrayDeque(frames.toList())
        JjDdzTurn.detect = { _, _ -> queue.removeFirstOrNull() }
    }

    private suspend fun run(game: Game, json: String, ctx: ToolContext = toolDispatcher(game).ctx): ToolExecution =
        PhoneDdzTurn.execute(Args(PhoneDdzTurn.def, Json.parseToJsonElement(json).jsonObject), ctx)

    private fun ToolExecution.text(key: String) = content[key]?.jsonPrimitive?.content

    private val start = """{"action":"start","mode":"human","advisor":"http://mac:3426","auto":true}"""
    private val seventeen = listOf("BJ", "2", "2", "A", "K", "Q", "Q", "J", "10", "9", "8", "7", "6", "5", "4", "3", "3")

    @Test fun jjGoesToItsOwnTurnLoop() = runTest {
        replies()
        val result = run(Game(JjDdzScreen.PACKAGE, frame("final_page")), start)
        assertEquals("jj", result.text("game"))
        // 电脑一次都没认出来:停下,一下都没点
        assertEquals("paused", result.text("state"))
        assertEquals(DdzSessionReason.SERVICE_UNAVAILABLE, result.text("reason"))
    }

    @Test fun writesOneSettlementAfterAnAnimationAndPreservesTheActualBid() = runTest {
        val dir = temp.newFolder("jjdump")
        val scenery = frame("beach_scenery")
        val settlement = frame("table_again")
        assertTrue(JjDdzScreen.payoutVisible(settlement))
        val ocrShots = mutableListOf<Int>()
        val game = object : Game(JjDdzScreen.PACKAGE, frame("call_sea_2412"), dir) {
            override suspend fun readShotText(jpeg: ByteArray): List<VisibleTextLine> {
                ocrShots += jpeg.single().toInt()
                return when (jpeg.single().toInt()) {
                    10 -> listOf(VisibleTextLine("+10", listOf(277, 504, 364, 611)))
                    else -> listOf(VisibleTextLine("100х3", listOf(595, 27, 644, 63)))
                }
            }
        }
        val ctx = toolDispatcher(game).ctx
        PhoneDdzTurn.adviseBid = { _, _ -> PhoneDdzTurn.BidAdvice(1) }
        val sixteen = hand(seventeen.dropLast(1))
        var reads = 0
        JjDdzTurn.detect = { _, _ ->
            when (++reads) {
                1 -> hand(seventeen).also { game.frame = scenery }
                2 -> sixteen
                in 3..8 -> emptyList()
                9 -> sixteen.also { game.frame = settlement }
                else -> emptyList()
            }
        }
        val log = captureLog {
            // End after the settlement tap; do not start another game in this fixture.
            JjDdzTurn.think = { game.app = "other" }
            now = 6_000
            run(game, start.replace("\"auto\":true", "\"auto\":true,\"hands\":2"), ctx)
            run(game, """{"action":"stop"}""", ctx)
            awaitHandLine(dir)
        }
        val json = dir.parentFile.resolve("jjhands").listFiles()!!.single().readLines().single()
        assertEquals(1, log.lineSequence().count { it == "JJTRACE hand_result $json" })
        val row = Json.decodeFromString<JjHandResult>(json)
        assertEquals(1, row.hand)
        assertTrue(row.session.isNotBlank() && row.time > 0)
        assertEquals("mac", row.advisor_host)
        assertEquals(true, row.advisor_reachable)
        assertEquals(JjBid(0, 1, "advisor", listOf(JjBidButton(0, true), JjBidButton(1, false),
            JjBidButton(2, false), JjBidButton(3, true))), row.bid)
        assertEquals("settlement", row.end)
        assertEquals(true, row.win)
        assertEquals("settlement_score", row.evidence)
        assertEquals(10, row.score_change)
        assertEquals(listOf(10), ocrShots)
        assertTrue(row.ocr_ms != null)
        assertEquals(null, row.stakes)
        assertEquals(null, row.stakes_source)
        assertEquals(null, row.multiplier)
    }

    @Test fun capturesShortHarbourPayoutDuringSlowOpponentCardRead() = replayHarbourPayout(resultPage = true)

    @Test fun preservesPayoutWhenOldCardReadReturnsAfterThePopup() = replayHarbourPayout(resultPage = false)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun replayHarbourPayout(resultPage: Boolean) = runTest {
        val dir = temp.newFolder("jjdump")
        val active = frame("left_turn")
        val result = frame("final_page")
        // Scaled Mika preview from 16:26:15, cropped to the game. These are the normalized
        // Vision OCR boxes from that crop, including both opponents and our signed total.
        val photo = ImageIO.read(javaClass.getResource("/ddz-jj/harbour-settlement-preview.jpg"))
        val harbour = RawFrame(2412, 1080, JjDdzScreen.ROWS.associateWith { y ->
            IntArray(2412) { x -> photo.getRGB(x * photo.width / 2412, y * photo.height / 1080) }
        })
        val transition = RawFrame(2412, 1080, JjDdzScreen.ROWS.associateWith { IntArray(2412) })
        assertEquals(DdzPhase.Other, JjDdzScreen.read(harbour).phase)
        assertTrue(!JjDdzScreen.payoutVisible(harbour))
        val game = object : Game(JjDdzScreen.PACKAGE, active, dir) {
            fun scene() = when (currentTime) {
                in 400L until 1_200L -> transition
                in 1_200L until 2_400L -> harbour
                in 2_400L until 3_000L -> transition
                in 3_000L..Long.MAX_VALUE -> if (resultPage) result else transition
                else -> active
            }
            override suspend fun rawFrame(rows: List<Int>) = scene()
            override suspend fun quickShot() = byteArrayOf(when (scene()) {
                active -> 1
                transition -> 2
                harbour -> 3
                else -> 4
            })
            override suspend fun readShotText(jpeg: ByteArray) = if (jpeg.single().toInt() == 3) listOf(
                VisibleTextLine("-600", listOf(247, 588, 363, 677)),
                VisibleTextLine("+1200", listOf(249, 223, 394, 313)),
                VisibleTextLine("-515", listOf(868, 380, 898, 409)),
                VisibleTextLine("-503", listOf(253, 684, 333, 723)),
                VisibleTextLine("193/210 100x6", listOf(407, 18, 595, 64)),
            ) else emptyList()
        }
        PhoneDdzTurn.clock = { currentTime }
        var calls = 0
        JjDdzTurn.detect = { _, jpeg ->
            calls++
            assertTrue("sample leaked to /cards", jpeg.single().toInt() != 3)
            if (calls == 2) delay(3_500)
            if (calls <= 2) hand(seventeen) else emptyList()
        }
        assertEquals("result", run(game, start).text("state"))
        val row = Json.decodeFromString<JjHandResult>(awaitHandLine(dir))
        assertEquals(8, calls)
        assertEquals(false, row.win)
        assertEquals(-600, row.score_change)
        assertEquals("settlement_score", row.evidence)
        assertEquals(6.0, row.multiplier)
        assertTrue(row.end_frames in 5..17)
        assertTrue(row.ocr_frames in 1..6)
        assertTrue(row.end_probes >= row.end_frames - 1)
    }

    @Test fun lastCardTapFollowedByAnEmptyHandWinsWithoutPayoutOrCompleteHistory() = runTest {
        val dir = temp.newFolder("jjdump")
        val transition = RawFrame(2412, 1080, JjDdzScreen.ROWS.associateWith { IntArray(2412) })
        val game = object : Game(JjDdzScreen.PACKAGE, frame("lead"), dir) {
            override suspend fun quickTap(x: Int, y: Int): Boolean {
                if (y == JjDdzScreen.TAP_Y) frame = transition
                return super.quickTap(x, y)
            }
        }
        val ranks = listOf("3")
        val lifted = hand(ranks, setOf(0))
        replies(hand(ranks), hand(ranks), hand(ranks), lifted, lifted, *Array(6) { emptyList() })
        assertEquals("result", run(game, start).text("state"))
        val row = Json.decodeFromString<JjHandResult>(awaitHandLine(dir))
        assertEquals(true, row.win)
        assertEquals("badge_zero", row.evidence)
        assertEquals("me", row.winner)
        assertTrue(!row.history_complete)
    }

    /** 真机 12-27 第十二场第 2 局:「自动出牌中」盖住最后一张小王,时有时无、把握都不到 0.8,20 多秒后才亮积分。 */
    private fun coveredLastCard(scores: List<Double?>) = runTest {
        val dir = temp.newFolder("jjdump")
        val lead = frame("lead")
        val covered = frame("last_card_covered")
        // 比赛里的积分画面没有「再来一局」,不会当成结算页
        val again = frame("table_again")
        val payout = RawFrame(again.width, again.height, JjDdzScreen.ROWS.associateWith { y ->
            if (y == 925 || y == 1000) IntArray(again.width) else again.row(y)!!
        })
        assertEquals(DdzPhase.Other, JjDdzScreen.read(payout).phase)
        assertTrue(JjDdzScreen.payoutVisible(payout))
        val transition = RawFrame(2412, 1080, JjDdzScreen.ROWS.associateWith { IntArray(2412) })
        val result = frame("final_page")
        var playedAt = -1L
        fun scene() = when (if (playedAt < 0) -1 else currentTime - playedAt) {
            -1L -> lead
            in 0L until 24_000L -> covered
            in 24_000L until 27_000L -> payout
            in 27_000L until 35_000L -> transition
            else -> result
        }
        val game = object : Game(JjDdzScreen.PACKAGE, lead, dir) {
            override suspend fun rawFrame(rows: List<Int>) = scene()
            override suspend fun quickShot() = byteArrayOf(if (scene() === payout) 9 else 1)
            override suspend fun quickTap(x: Int, y: Int): Boolean {
                if (y == JjDdzScreen.TAP_Y && playedAt < 0) playedAt = currentTime
                return super.quickTap(x, y)
            }
            override suspend fun readShotText(jpeg: ByteArray) =
                if (jpeg.single().toInt() == 9) listOf(VisibleTextLine("+300", listOf(302, 588, 416, 672))) else emptyList()
        }
        PhoneDdzTurn.clock = { currentTime }
        val ranks = listOf("SJ", "3", "3")
        var before = 0
        var during = 0
        JjDdzTurn.detect = { _, _ ->
            when {
                playedAt < 0 -> hand(ranks, if (++before > 3) setOf(1, 2) else emptySet())
                scene() === covered -> scores.getOrNull(during++ % scores.size)?.let { listOf(JjCard("SJ", 1116.0, 775.0, 1156.0, 963.0, it)) }.orEmpty()
                else -> emptyList()
            }
        }
        assertEquals("result", run(game, start.replace("\"auto\":true", "\"auto\":true,\"hands\":2")).text("state"))
        val row = Json.decodeFromString<JjHandResult>(awaitHandLine(dir))
        assertEquals("settlement_score", row.evidence)
        assertEquals(300, row.score_change)
        assertEquals(true, row.win)
    }

    @Test fun coveredLastCardNeverReadStillGetsItsScore() = coveredLastCard(listOf(null))

    @Test fun flickeringLastCardIsNotANewDeal() = coveredLastCard(
        listOf(0.55, null, 0.68, null, 0.79, null, null, null, 0.59, null, 0.5, null, 0.57, null, null, null, null, null, null))

    /** 真机 2026-12-25 第三场第 5 局:游戏替我出了大王和最后一张 5,傍晚牌桌的立牌没读出来,赢了却记成未知。 */
    @Test fun lastCardPlayedByTheGameWinsOnTheDuskTable() = runTest {
        val dusk = frame("dusk_last_card")
        assertEquals(mapOf(DdzSide.Left to 1, DdzSide.Right to 10), JjDdzScreen.counts(dusk))
        val dir = temp.newFolder("jjdump")
        val game = Game(JjDdzScreen.PACKAGE, frame("left_turn"), dir)
        var reads = 0
        JjDdzTurn.detect = { _, _ ->
            when (++reads) {
                1 -> hand(seventeen)
                2, 3 -> hand(listOf("5"))
                in 4..6 -> { game.frame = dusk; listOf(card("5", 1150.0, 507.0)) }
                else -> emptyList()
            }
        }
        assertEquals("result", run(game, start).text("state"))
        val row = Json.decodeFromString<JjHandResult>(awaitHandLine(dir))
        assertEquals(true, row.win)
        assertEquals("me", row.winner)
    }

    @Test fun nextHandBidsWhileLastHandOcrIsPending() = runTest {
        val dir = temp.newFolder("jjdump")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val game = object : Game(JjDdzScreen.PACKAGE, frame("beach_scenery"), dir) {
            override suspend fun readShotText(jpeg: ByteArray): List<VisibleTextLine> {
                entered.complete(Unit)
                try {
                    release.await()
                    return listOf(VisibleTextLine("100х3", listOf(595, 27, 644, 63)))
                } finally {
                    finished.complete(Unit)
                }
            }

            override suspend fun quickTap(x: Int, y: Int): Boolean {
                // The second hand can actually tap its bid while the writer is waiting.
                withContext(Dispatchers.IO) { withTimeout(2_000) { entered.await() } }
                assertTrue(!finished.isCompleted)
                app = "other"
                return super.quickTap(x, y)
            }
        }
        val call = frame("call_beach")
        var reads = 0
        JjDdzTurn.detect = { _, _ ->
            when (++reads) {
                1, 8 -> hand(seventeen)
                7 -> emptyList<JjCard>().also { game.frame = call }
                else -> emptyList()
            }
        }
        try {
            run(game, start.replace("\"auto\":true", "\"auto\":true,\"hands\":2"))
            assertEquals(1, game.taps.size)
        } finally {
            release.complete(Unit)
        }
        val row = Json.decodeFromString<JjHandResult>(awaitHandLine(dir))
        assertEquals(1, row.hand)
        assertEquals("last_table", row.stakes_source)
        assertEquals(3.0, row.multiplier)
    }

    @Test fun settlementWithVisibleCardsWaitsForSixEmptyReads() = runTest {
        val settlement = frame("table_again")
        val dir = temp.newFolder("jjdump")
        var ocrAttempts = 0
        val game = object : Game(JjDdzScreen.PACKAGE, frame("beach_scenery"), dir) {
            override suspend fun readShotText(jpeg: ByteArray): List<VisibleTextLine> {
                ocrAttempts++
                error("OCR offline")
            }
        }
        var reads = 0
        JjDdzTurn.detect = { _, _ ->
            when (++reads) {
                1 -> hand(seventeen).also { game.frame = settlement }
                2 -> hand(seventeen)
                else -> emptyList()
            }
        }
        assertEquals("result", run(game, start).text("state"))
        assertEquals(8, reads)
        val row = Json.decodeFromString<JjHandResult>(awaitHandLine(dir))
        assertEquals(2, ocrAttempts) // result and last table
        val dumped = withContext(Dispatchers.IO) {
            withTimeout(2_000) {
                var files = dir.listFiles().orEmpty().filter { it.name.startsWith("hand_1_") }
                while (files.none { it.length() > 0 }) {
                    delay(10)
                    files = dir.listFiles().orEmpty().filter { it.name.startsWith("hand_1_") }
                }
                files
            }
        }
        assertTrue(dumped.any { it.readBytes().contentEquals(byteArrayOf(2)) })
        assertEquals("settlement", row.end)
        assertEquals("unknown", row.evidence)
    }

    private suspend fun awaitHandLine(dir: File): String = withContext(Dispatchers.IO) {
        withTimeout(5_000) {
            var text: String?
            do {
                text = dir.parentFile.resolve("jjhands").listFiles()?.singleOrNull()?.readText()
                if (text?.endsWith("\n") != true) delay(10)
            } while (text?.endsWith("\n") != true)
            text.trimEnd()
        }
    }

    @Test fun stoppingMidHandKeepsFailureCountersAndSkipsOcr() = runTest {
        val dir = temp.newFolder("jjdump")
        val game = object : Game(JjDdzScreen.PACKAGE, frame("follow"), dir) {
            override suspend fun readShotText(jpeg: ByteArray): List<VisibleTextLine> = error("OCR offline")
        }
        val auto = frame("auto_play")
        now = 6_000
        val ctx = toolDispatcher(game).ctx
        var reads = 0
        JjDdzTurn.detect = { _, _ ->
            when (++reads) {
                1 -> hand(listOf("4", "3")).also { game.frame = auto }
                2, 3 -> hand(listOf("4", "3"))
                else -> null
            }
        }
        assertEquals("paused", run(game, start, ctx).text("state"))
        run(game, """{"action":"stop"}""", ctx)
        val row = Json.decodeFromString<JjHandResult>(awaitHandLine(dir))
        assertEquals("stopped", row.end)
        assertEquals(null, row.ocr_ms)
        assertEquals(mapOf("rules_fallback" to 1, "auto_play" to 1, "cancel_auto" to 1, "cards_error" to 4), row.failures)
        assertEquals(mapOf(DdzSessionReason.JOINED_MID_GAME to 1), row.tracker_breaks)
        assertEquals("unknown", row.evidence)
        assertEquals(null, row.win)
    }

    @Test fun bidsThreeWhenDouZeroLikesTheHand() = runTest {
        PhoneDdzTurn.adviseBid = { _, _ -> PhoneDdzTurn.BidAdvice(3, 0.8) }
        replies(hand(seventeen), hand(seventeen))
        val game = Game(JjDdzScreen.PACKAGE, frame("call_beach"))
        run(game, start)
        val three = JjDdzScreen.read(game.frame).buttons[3]
        assertEquals(listOf(three.x to JjDdzScreen.TAP_Y), game.taps)
    }

    @Test fun bidsAgainAfterARedeal() = runTest {
        // 都不叫重新发牌:手牌一直没空,新发的 17 张也要叫(真机 10:02 没叫,超时进了托管)
        PhoneDdzTurn.adviseBid = { _, _ -> PhoneDdzTurn.BidAdvice(3, 0.8) }
        val game = Game(JjDdzScreen.PACKAGE, frame("call_beach"))
        val redealt = listOf("SJ", "2", "A", "K", "K", "K", "K", "J", "10", "10", "8", "8", "7", "7", "6", "4", "3")
        // 一帧认牌之后换下一帧画面:叫分 → 别人叫分(没按钮)→ 新发的牌又轮到我叫
        val steps = ArrayDeque(listOf(hand(seventeen) to "beach_scenery", hand(seventeen) to "call_beach", hand(redealt) to "call_beach", hand(redealt) to "call_beach"))
        JjDdzTurn.detect = { _, _ -> steps.removeFirstOrNull()?.let { (cards, next) -> game.frame = frame(next); cards } }
        run(game, start)
        val three = JjDdzScreen.read(frame("call_beach")).buttons[3]
        assertEquals(listOf(three.x to JjDdzScreen.TAP_Y, three.x to JjDdzScreen.TAP_Y), game.taps)
    }

    @Test fun passesOnTheGrayThreeWhenTheBidIsTaken() = runTest {
        // 别人叫过 2 分:1、2 灰了,规则想叫 1 分也不行,不叫
        PhoneDdzTurn.adviseBid = { _, _ -> PhoneDdzTurn.BidAdvice(1, 0.5) }
        replies(hand(seventeen))
        val game = Game(JjDdzScreen.PACKAGE, frame("call_sea_2412"))
        run(game, start)
        assertEquals(JjDdzScreen.read(game.frame).buttons[0].x, game.taps.single().first)
    }

    @Test fun cannotBeatTapsTheOnlyButton() = runTest {
        replies(hand(listOf("4", "3")))
        val game = Game(JjDdzScreen.PACKAGE, frame("only_pass"))
        run(game, start)
        assertEquals(JjDdzScreen.read(game.frame).buttons.single().x to JjDdzScreen.TAP_Y, game.taps.single())
    }

    @Test fun decidesAgainWhenTheLandlordLeadsWithoutABreakInFollow() = runTest {
        val fixture = javaClass.getResourceAsStream("/ddz-jj/replay-2210.tsv")!!.bufferedReader().use { it.readLines() }
        val dealt = JjCards.parse(fixture[1])!!
        val onlyPass = frame("only_pass")
        val follow = frame("follow")
        val game = Game(JjDdzScreen.PACKAGE, frame("left_turn"))
        val reads = ArrayDeque(fixture.drop(2))
        JjDdzTurn.detect = { _, _ ->
            reads.removeFirstOrNull()?.let { row ->
                val (line, seconds, boxes) = row.split('\t', limit = 3)
                now = seconds.toLong() * 1_000
                when (line) {
                    "48465" -> game.frame = onlyPass
                    "48470" -> game.frame = follow
                }
                dealt + JjCards.parse(boxes)!!
            }
        }
        val histories = mutableListOf<String>()
        PhoneDdzTurn.advise = { _, request ->
            histories += Json.parseToJsonElement(request).jsonObject["history"].toString()
            """{"play":[]}"""
        }

        val result = run(game, start)
        val firstPass = JjDdzScreen.read(onlyPass).buttons.single().x to JjDdzScreen.TAP_Y
        val nextPass = JjDdzScreen.read(follow).buttons.first().x to JjDdzScreen.TAP_Y
        assertEquals(listOf(firstPass, nextPass), game.taps)
        assertEquals(listOf("""[["5","5","4","4","3","3"],[],[],["9","8","7","6","5"],[]]"""), histories)
        assertEquals(null, result.text("douzeroOff"))
    }

    @Test fun keepsTheSameFollowDecisionThroughMyPlayAndOneNoisyFrame() = runTest {
        val follow = frame("follow")
        val game = Game(JjDdzScreen.PACKAGE, frame("left_turn"))
        val play = JjDdzScreen.read(follow).buttons[2].x to JjDdzScreen.TAP_Y
        val select = 906 to JjCards.HAND_TAP_Y
        val leftPass = card("PASS", 650.0, 200.0)
        val right = card("J", 1600.0, 272.0)
        val mine = card("K", 1140.0, 510.0)
        var reads = 0
        var afterPlay = 0
        JjDdzTurn.detect = { _, _ ->
            now += 500
            if (++reads == 2) game.frame = follow
            when {
                reads > 22 -> null
                play in game.taps -> hand(seventeen.filterNot { it == "K" }) + mine + leftPass +
                    if (++afterPlay == 2) right.copy(rank = "Q") else right
                select in game.taps -> hand(seventeen, setOf(4)) + leftPass + right
                else -> hand(seventeen) + leftPass + right
            }
        }
        var decisions = 0
        PhoneDdzTurn.advise = { _, _ ->
            decisions++
            """{"play":["K"]}"""
        }

        val result = run(game, start)
        assertTrue(afterPlay > 2)
        assertEquals(listOf(select, play), game.taps)
        assertEquals(1, decisions)
        assertEquals(null, result.text("douzeroOff"))
    }

    @Test fun tapsPlayAgainOnTheTableButNotOnTheFinalPage() = runTest {
        now = 60_000
        val two = """{"action":"start","mode":"human","advisor":"http://mac:3426","auto":true,"hands":2}"""
        replies(emptyList(), emptyList())
        val table = Game(JjDdzScreen.PACKAGE, frame("table_again"))
        run(table, two)
        val again = JjDdzScreen.read(table.frame).buttons.single()
        assertEquals(listOf(again.x to JjDdzScreen.AGAIN_TAP_Y), table.taps)

        // 真机 2026-12-25 19:56:淘汰后点了终局页的「再来一局」,没有用户同意就重新报了名
        replies(emptyList(), emptyList())
        val final = Game(JjDdzScreen.PACKAGE, frame("final_page"))
        assertEquals("result", run(final, two).text("state"))
        assertTrue(final.taps.isEmpty())
    }

    @Test fun recordsTheLastHandBeforeStoppingOnTheFinalPage() = runTest {
        val dir = temp.newFolder("jjdump")
        val game = Game(JjDdzScreen.PACKAGE, frame("beach_scenery"), dir)
        var reads = 0
        JjDdzTurn.detect = { _, _ -> if (++reads == 1) hand(seventeen).also { game.frame = frame("final_page") } else emptyList() }
        val result = run(game, """{"action":"start","mode":"human","advisor":"http://mac:3426","auto":true,"hands":30}""")
        assertEquals("result", result.text("state"))
        assertEquals("1", result.text("handsPlayed"))
        assertTrue(game.taps.isEmpty())
        assertEquals("settlement", Json.decodeFromString<JjHandResult>(awaitHandLine(dir)).end)
    }

    @Test fun staysInJjUntilThirtyHandsEnd() = runTest {
        val dealt = hand(seventeen)
        var reads = 0
        JjDdzTurn.detect = { _, _ -> if (reads++ % 7 == 0) dealt else emptyList() }
        val game = Game(JjDdzScreen.PACKAGE, frame("beach_scenery"))
        val result = run(game, """{"action":"start","mode":"human","advisor":"http://mac:3426","auto":true,"hands":30}""")
        assertEquals("result", result.text("state"))
        assertEquals("30", result.text("handsPlayed"))
        assertEquals(210, reads)
    }

    @Test fun sendsTheVotedBottomToDouZero() = runTest {
        val fixture = javaClass.getResourceAsStream("/ddz-jj/replay-bottom-1800.tsv")!!.bufferedReader().use { it.readLines() }
        val dealt = JjCards.parse(fixture[1])!!
        val frames = fixture.drop(2).map { dealt + JjCards.parse(it.substringAfterLast('\t'))!! }
        val game = Game(JjDdzScreen.PACKAGE, frame("left_turn"))
        val follow = frame("follow")
        var reads = 0
        JjDdzTurn.detect = { _, _ ->
            if (reads == frames.lastIndex) game.frame = follow
            val index = reads++
            frames.getOrNull(index) ?: frames.last().takeIf { index < frames.size + 6 }
        }
        var sentBottom: String? = null
        PhoneDdzTurn.advise = { _, request ->
            sentBottom = Json.parseToJsonElement(request).jsonObject["bottom"].toString()
            """{"play":[]}"""
        }
        run(game, start)
        assertEquals("""["2","10","6"]""", sentBottom)
    }

    @Test fun sendsTheNewBottomEvenWhenThePreviousRowLingersAfterBidding() = runTest {
        val top = javaClass.getResourceAsStream("/ddz-jj/replay-bottom-2236.tsv")!!.bufferedReader().use {
            it.readLines().drop(1).associate { line ->
                line.substringBefore('\t').toInt() to JjCards.parse(line.substringAfterLast('\t'))!!
            }
        }
        val dealt = hand("BJ A A A K Q Q J J J 10 8 7 6 5 4 3".split(' '))
        val full = hand("BJ A A A K Q Q J J J 10 8 8 7 6 5 5 4 4 3".split(' '))
        val call = frame("call_beach")
        val afterCall = frame("beach_scenery")
        val lead = frame("lead")
        // 两段真实顶栏框拼成残留重现。先让旧框占六帧，再读新底牌和 20 张手牌。
        val frames = listOf(call to (dealt + top.getValue(6060)), call to (dealt + top.getValue(6061))) +
            List(6) { afterCall to (full + top.getValue(6061)) } +
            listOf(
                afterCall to (dealt + top.getValue(50788)),
                afterCall to (full + top.getValue(50789)),
                lead to (full + top.getValue(50790)),
            )
        var reads = 0
        val game = object : Game(JjDdzScreen.PACKAGE, call) {
            override suspend fun rawFrame(rows: List<Int>) = frames.getOrElse(reads) { frames.last() }.first
        }
        JjDdzTurn.detect = { _, _ -> frames.getOrNull(reads++)?.second }
        val sent = mutableListOf<String>()
        PhoneDdzTurn.advise = { _, request ->
            sent += Json.parseToJsonElement(request).jsonObject["bottom"].toString()
            """{"play":["3","4","5","6","7"]}"""
        }

        run(game, start)

        assertEquals(listOf("""["8","5","4"]"""), sent)
    }

    @Test fun rejectsHandsAboveThirty() = runTest {
        val game = Game(JjDdzScreen.PACKAGE, frame("beach_scenery"))
        val error = runCatching {
            run(game, """{"action":"start","mode":"human","advisor":"http://mac:3426","auto":true,"hands":31}""")
        }.exceptionOrNull()
        assertTrue(error is ArgError)
        assertEquals("hands: must be between 1 and 30", error?.message)
    }

    @Test fun cancelsAutoPlayRightAway() = runTest {
        now = 60_000
        replies(hand(listOf("2", "2", "A")))
        val game = Game(JjDdzScreen.PACKAGE, frame("auto_play"))
        run(game, start)
        assertEquals(JjDdzScreen.read(game.frame).buttons.single().x to JjDdzScreen.AUTO_TAP_Y, game.taps.first())
    }

    @Test fun waitsOutALongBreakBetweenTournamentRounds() = runTest {
        // 真机 11:32:轮间「比赛进度」画面超过 90 秒没有手牌,工具停了。现在等满 5 分钟才停
        JjDdzTurn.detect = { _, _ -> now += 10_000; emptyList() }
        val result = run(Game(JjDdzScreen.PACKAGE, frame("beach_scenery")), start)
        assertEquals(DdzSessionReason.UNKNOWN_SCENE, result.text("reason"))
        assertTrue("paused after ${now}ms", now > 300_000)
    }

    @Test fun neverTapsTheLobbyPool() = runTest {
        // 斗地主大厅泳池的池水在「取消托管」那里也是蓝的;没有手牌就不能当托管去点
        now = 60_000
        replies(emptyList(), emptyList(), emptyList())
        val game = Game(JjDdzScreen.PACKAGE, frame("lobby_pool"))
        run(game, start)
        assertTrue(game.taps.isEmpty())
    }

    @Test fun lowersTheExtraCardsTheGameLiftedByItself() = runTest {
        // 点了两张 7,游戏把四张 7 都抬了起来(读稳两次),要把多起来的两张放下
        val ranks = listOf("7", "7", "7", "7", "5", "4")
        val allSevens = hand(ranks, setOf(0, 1, 2, 3))
        val pair = hand(ranks, setOf(0, 1))
        replies(hand(ranks), hand(ranks), allSevens, allSevens, pair, pair)
        val game = Game(JjDdzScreen.PACKAGE, frame("follow"))
        val x = JjDdzTurn.select(toolDispatcher(game).ctx, JjDdzTurn.Session("http://mac:3426", 1), setOf(0, 1), JjCards.table(hand(ranks), 2408))
        assertEquals(JjDdzScreen.read(game.frame).buttons[2].x, x)
        val xs = game.taps.map { it.first }
        assertEquals(listOf(0, 1, 2, 3).map { 500 + it * 96 + 22 }, xs)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun anEightCardBatchLeavesTimeForEachLiftAfterRelease() = runTest {
        val ranks = listOf("SJ", "Q", "8", "8", "7", "7", "4", "4", "4", "4", "3")
        val wanted = (2..9).toSet()
        // 没有联动时，第一张 4 只抬自己，下一批要先补齐其余 4。
        val oneFour = hand(ranks, setOf(6))
        replies(hand(ranks), hand(ranks), oneFour, oneFour, hand(ranks, wanted), hand(ranks, wanted))
        val presses = mutableListOf<Pair<Long, Long>>()
        val game = object : Game(JjDdzScreen.PACKAGE, frame("lead")) {
            override suspend fun pressAt(x: Int, y: Int, holdMs: Long): Boolean {
                val start = currentTime
                delay(holdMs)
                presses += start to currentTime
                return super.pressAt(x, y, holdMs)
            }
        }

        val x = JjDdzTurn.select(toolDispatcher(game).ctx, JjDdzTurn.Session("", 1), wanted, JjCards.table(hand(ranks), 2408))

        assertEquals(JjDdzScreen.read(game.frame).buttons[2].x, x)
        assertEquals(listOf(6, 7, 8, 9, 2, 3, 4, 5), handTappedIndices(game))
        assertEquals(List(8) { 150L }, presses.map { (down, up) -> up - down })
        for ((previous, next) in presses.zipWithNext()) {
            assertTrue("press started at ${next.first}, previous ended at ${previous.second}", next.first - previous.second >= 200)
        }
        assertTrue("eight-card selection took ${currentTime}ms", currentTime <= 4_000)
    }

    @Test fun finishesFourKingsWithTwoJacksInTwoRounds() = replayQuad(
        ranks = "K K K K J J", centers = listOf(897, 994, 1090, 1187, 1282, 1379),
        play = "J J K K K K", quad = 0..3, scene = "lead",
        // 13:24 的每两帧依次读稳这五组抬牌。
        oldRounds = listOf(
            (0..5).toList() to setOf(0, 4, 5), listOf(1, 2, 3) to setOf(0, 1),
            listOf(2, 3, 4, 5) to setOf(0, 1, 2, 4, 5), listOf(3) to (0..3).toSet(),
            listOf(4, 5) to (0..5).toSet(),
        ),
        expectedTaps = listOf(0, 4, 5), expectedReads = 6,
    )

    @Test fun selectsFourSevensOverBigJokerInOneRound() = replayQuad(
        ranks = "2 A A A 7 7 7 7 6 6", centers = listOf(706, 802, 899, 995, 1090, 1186, 1283, 1379, 1475, 1572),
        play = "7 7 7 7", quad = 4..7, scene = "follow",
        // 13:40 第 7–10 帧先剩一张、再剩两张，第 12 帧只剩三张 7，第 13 帧已托管。
        oldRounds = listOf((4..7).toList() to setOf(4), listOf(5, 6, 7) to setOf(4, 5), listOf(6, 7) to setOf(4, 5, 6)),
        expectedTaps = listOf(4), expectedReads = 4,
    )

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun replayQuad(
        ranks: String, centers: List<Int>, play: String, quad: IntRange, scene: String,
        oldRounds: List<Pair<List<Int>, Set<Int>>>, expectedTaps: List<Int>, expectedReads: Int,
    ) = runTest {
        val hand = ranks.split(' ')
        var lifted = emptySet<Int>()
        // 两组 dump 都只有批后的截图。用能逐批重现读数的联动模拟触摸，复用同一模型检验新批次。
        fun touch(i: Int) {
            lifted = when (i) {
                in lifted -> lifted - i
                in quad -> quad.toSet()
                else -> lifted + i
            }
        }
        for ((batch, recorded) in oldRounds) {
            batch.forEach(::touch)
            assertEquals(recorded, lifted)
        }
        lifted = emptySet()
        fun boxes() = hand.mapIndexed { i, rank ->
            val top = if (i in lifted) 735.0 else 770.0
            JjCard(rank, centers[i] - 22.0, top, centers[i] + 22.0, top + 78, 0.99)
        }
        val game = object : Game(JjDdzScreen.PACKAGE, frame(scene)) {
            override suspend fun pressAt(x: Int, y: Int, holdMs: Long): Boolean {
                assertEquals(JjCards.HAND_TAP_Y, y)
                val index = centers.indexOf(x)
                assertTrue("tap outside hand at $x", index >= 0)
                delay(holdMs)
                touch(index)
                return super.pressAt(x, y, holdMs)
            }
        }
        var reads = 0
        JjDdzTurn.detect = { _, _ -> reads++; delay(300); boxes() }
        val want = PhoneDdzTurn.pick(hand, play.split(' '))!!
        val playX = JjDdzTurn.select(toolDispatcher(game).ctx, JjDdzTurn.Session("", 1), want, JjCards.table(boxes(), 2412))

        assertEquals(JjDdzScreen.read(game.frame).buttons[2].x, playX)
        assertEquals(want, lifted)
        assertEquals(expectedTaps.map(centers::get), game.taps.map { it.first })
        assertEquals(expectedReads, reads)
        assertTrue("selection took ${currentTime}ms", currentTime <= 4_000)
    }

    @Test fun anyTwoOfThreeAcesArePairOfAces() = runTest {
        // 真机 11:13:要出对 A(序号 0、1),游戏抬起的是 1、2:点数对就算选好了,不再来回点
        val ranks = listOf("A", "A", "A", "J", "9")
        replies(hand(ranks), hand(ranks), hand(ranks, setOf(1, 2)), hand(ranks, setOf(1, 2)))
        val game = Game(JjDdzScreen.PACKAGE, frame("follow"))
        val x = JjDdzTurn.select(toolDispatcher(game).ctx, JjDdzTurn.Session("http://mac:3426", 1), setOf(0, 1), JjCards.table(hand(ranks), 2408))
        assertEquals(JjDdzScreen.read(game.frame).buttons[2].x, x)
        assertEquals(listOf(0, 1).map { 500 + it * 96 + 22 }, game.taps.map { it.first })
    }

    @Test fun putsTheGamesHintDownBeforeLiftingTheWantedCard() = runTest {
        // 真机 20:04:轮到我时游戏已经提示抬起一张 6;要出的是 2。先放下 6、读稳,再抬 2
        val ranks = listOf("SJ", "2", "A", "6", "5")
        val hint = hand(ranks, setOf(3))
        replies(hint, hint, hand(ranks), hand(ranks), hand(ranks, setOf(1)), hand(ranks, setOf(1)))
        val game = Game(JjDdzScreen.PACKAGE, frame("follow"))
        val x = JjDdzTurn.select(toolDispatcher(game).ctx, JjDdzTurn.Session("http://mac:3426", 1), setOf(1), JjCards.table(hint, 2408))
        assertEquals(JjDdzScreen.read(game.frame).buttons[2].x, x)
        assertEquals(listOf(3, 1).map { 500 + it * 96 + 22 }, game.taps.map { it.first })
    }

    @Test fun playsABombWhenOnlyOneCardLiftsPerRound() = runTest {
        val game = Game(JjDdzScreen.PACKAGE, frame("left_turn"))
        val result = followWithBomb(game, 1, 1, 1, 1)

        assertEquals(null, result.text("douzeroOff"))
        val play = JjDdzScreen.read(game.frame).buttons[2]
        assertEquals(listOf(0, 1, 2, 16, 9, 10, 11, 12, 11, 12, 12), handTappedIndices(game))
        assertEquals(play.x to JjDdzScreen.TAP_Y, game.taps.last())
    }

    @Test fun progressResetsTheStalledRoundCount() = runTest {
        val game = Game(JjDdzScreen.PACKAGE, frame("left_turn"))
        val result = followWithBomb(game, 0, 1, 0, 1, 1, 1)

        assertEquals(null, result.text("douzeroOff"))
        val play = JjDdzScreen.read(game.frame).buttons[2]
        assertEquals(play.x to JjDdzScreen.TAP_Y, game.taps.last())
    }

    @Test fun rejectsTheBombAfterTwoRoundsWithoutProgress() = runTest {
        val game = Game(JjDdzScreen.PACKAGE, frame("left_turn"))
        val log = captureLog {
            // 没点成只是这一手不出,记牌没断,下一手接着问 DouZero
            assertEquals(null, followWithBomb(game, 0, 0).text("douzeroOff"))
        }

        assertTrue(log, "select_failed" in log)
        val pass = JjDdzScreen.read(game.frame).buttons[0]
        assertEquals(listOf(0, 1, 2, 16, 9, 9, 10, 11, 12), handTappedIndices(game))
        assertEquals(pass.x to JjDdzScreen.TAP_Y, game.taps.last())
    }

    /** 真机 2026-12-28 第三局的画面;[badges] 为假时抹掉两个立牌。 */
    private fun pairFrame(name: String, badges: Boolean = true, autoPlay: Boolean = true): RawFrame {
        fun load(n: String) = ImageIO.read(javaClass.getResourceAsStream("/ddz-jj/$n.jpg")!!)
        val image = load(name)
        // 点掉「取消托管」之后的样子:按钮那几行换成没有按钮的画面
        if (!autoPlay) image.setRGB(0, 880, 2412, 140, load("pair_follow").getRGB(0, 880, 2412, 140, null, 0, 2412), 0, 2412)
        if (!badges) for (x in listOf(220, 2030)) image.setRGB(x, 380, 190, 140, IntArray(190 * 140) { 0x808080 }, 0, 190)
        return RawFrame(image.width, image.height, JjDdzScreen.ROWS.associateWith { image.getRGB(0, it, image.width, 1, null, 0, image.width) })
    }

    private val pairHand = "2 A K K Q J 10 10 8 8 7 7 5 5 4 4 4".split(' ')
    private fun right(vararg ranks: String) = ranks.mapIndexed { i, r -> card(r, 1590.0 + i * 56, 272.0) }
    private fun left(vararg ranks: String) = ranks.mapIndexed { i, r -> card(r, 650.0 + i * 56, 272.0) }
    private fun mine(vararg ranks: String) = ranks.mapIndexed { i, r -> card(r, 1100.0 + i * 56, 560.0) }
    private val rightPass = listOf(card("PASS", 1700.0, 200.0))
    private val leftPass = listOf(card("PASS", 650.0, 200.0))

    /**
     * 3 3 / 10 10 / 我不出 / Q Q / 不出,DouZero 要出 K K,一张都点不起来,工具点了「不出」。
     * [size] 为 1 时每家出的都是一张。之后每次认牌给 [after] 的画面。返回停用 DouZero 的原因和每次问它的历史。
     */
    private suspend fun afterRejectedPair(size: Int = 2, after: (Int) -> Pair<RawFrame, List<JjCard>>?): Pair<String?, List<String>> {
        val leftTurn = pairFrame("left_turn", badges = false)
        val rightTurn = pairFrame("pair_autoplayed", badges = false, autoPlay = false)
        val follow = pairFrame("pair_follow", badges = false)
        val game = Game(JjDdzScreen.PACKAGE, leftTurn)
        val threes = right(*Array(size) { "3" })
        val tens = left(*Array(size) { "10" })
        val queens = right(*Array(size) { "Q" })
        var step = 0
        var taps = 0
        JjDdzTurn.detect = { _, _ ->
            val tapped = game.taps.count { it.second == JjDdzScreen.TAP_Y }
            if (tapped != taps && taps < 2) { taps = tapped; step = 0 }
            val i = step++
            val next = when (taps) {
                0 -> if (i < 3) leftTurn to hand(pairHand) + threes else follow to hand(pairHand) + threes + tens
                1 -> when {
                    i < 3 -> rightTurn to hand(pairHand) + tens + card("PASS", 1100.0, 560.0)
                    i < 6 -> leftTurn to hand(pairHand) + queens + card("PASS", 1100.0, 560.0)
                    i < 60 -> follow to hand(pairHand) + queens + leftPass
                    else -> null
                }
                else -> after(i)
            }
            next?.also { game.frame = it.first }?.second
        }
        val asked = mutableListOf<String>()
        PhoneDdzTurn.advise = { _, body ->
            asked += Json.parseToJsonElement(body).jsonObject["history"].toString()
            if (asked.size == 1) """{"play":[]}""" else """{"play":[${List(size) { "\"K\"" }.joinToString(",")}]}"""
        }
        return run(game, start).text("douzeroOff") to asked
    }

    private val beforePair = """["3","3"],["10","10"],[],["Q","Q"],[]"""

    @Test fun theModelKeepsPlayingAfterTheGamePlaysForMe() = runTest {
        // 真机 14:18:28:K K 只点起来一张,超时后托管替我出了 K K。以前记牌就此断掉,剩下 4 手按简单规则打输了
        val left = pairHand - "K" - "K"
        val auto = pairFrame("pair_autoplayed")
        val rightTurn = pairFrame("pair_autoplayed", autoPlay = false)
        val leftTurn = pairFrame("left_turn", badges = false)
        val lead = pairFrame("lead", badges = false)
        assertEquals(mapOf(DdzSide.Left to 15, DdzSide.Right to 16), JjDdzScreen.counts(rightTurn))
        val (off, asked) = afterRejectedPair { i ->
            when {
                i < 2 -> auto to hand(left) + mine("K", "K")
                i < 5 -> rightTurn to hand(left) + mine("K", "K") + leftPass
                i < 8 -> leftTurn to hand(left) + mine("K", "K") + rightPass
                i < 14 -> lead to hand(left) + mine("K", "K") + rightPass + leftPass
                else -> null
            }
        }
        assertEquals(null, off)
        assertEquals("[$beforePair]", asked[1])
        assertEquals("""[$beforePair,["K","K"],[],[]]""", asked[2])
    }

    @Test fun aRoundMissedAfterARejectedPlayStopsTheModel() = runTest {
        // 我不出、右家 6 6、左家 9 9 都在两次截图之间:再轮到我时手牌没变,旧历史看着像对的
        val follow = pairFrame("pair_follow", badges = false)
        val (off, asked) = afterRejectedPair { i -> (follow to hand(pairHand) + right("6", "6") + left("9", "9")).takeIf { i < 20 } }
        assertEquals(DdzSessionReason.REJECTED_ACTION, off)
        assertEquals(2, asked.size)
    }

    @Test fun aRoundHiddenByAutoPlayStopsTheModel() = runTest {
        val auto = pairFrame("pair_autoplayed")
        val follow = pairFrame("pair_follow", badges = false)
        val (off, asked) = afterRejectedPair { i ->
            ((if (i < 4) auto else follow) to hand(pairHand) + right("6", "6") + left("9", "9")).takeIf { i < 20 }
        }
        assertEquals(DdzSessionReason.REJECTED_ACTION, off)
        assertEquals(2, asked.size)
    }

    @Test fun severalAutoPlayedTurnsAreNotRecordedAsOne() = runTest {
        // 要压一张 Q 没点成。托管先替我不出,别家又出过牌,托管再出 2:立牌比已记的历史少,不能把 2 当成压 Q 的那一手
        val left = pairHand - "2"
        val auto = pairFrame("pair_autoplayed")
        val rightTurn = pairFrame("pair_autoplayed", autoPlay = false)
        val lead = pairFrame("lead", badges = false)
        PhoneDdzTurn.clock = { testScheduler.currentTime }
        val (off, asked) = afterRejectedPair(size = 1) { i ->
            when {
                i < 3 -> auto to hand(left) + mine("2")
                i < 6 -> rightTurn to hand(left) + mine("2") + leftPass
                i < 60 -> lead to hand(left) + mine("2") + rightPass + leftPass
                else -> null
            }
        }
        assertEquals("history_not_ready", off)
        assertEquals(2, asked.size)
    }

    @Test fun anAutoPlayedPassAfterAHiddenRoundIsNotMyAnswer() = runTest {
        // 托管替我不出,右家 6、左家不出、托管又不出,都藏在托管画面里。桌上的「不出」是第二次的,不能当成第一次的记
        val auto = pairFrame("pair_autoplayed")
        val follow = pairFrame("pair_follow", badges = false)
        for ((size, badges) in listOf(1 to true, 2 to false)) {
            val rightTurn = pairFrame("pair_autoplayed", badges = badges, autoPlay = false)
            val leftTurn = pairFrame("left_turn", badges = false)
            val pass = card("PASS", 1100.0, 560.0)
            val nines = right(*Array(size) { "9" })
            val (off, asked) = afterRejectedPair(size) { i ->
                when {
                    i < 3 -> auto to hand(pairHand) + pass
                    i < 6 -> rightTurn to hand(pairHand) + pass + leftPass
                    i < 9 -> leftTurn to hand(pairHand) + pass + nines
                    i < 20 -> follow to hand(pairHand) + nines + leftPass
                    else -> null
                }
            }
            assertEquals(DdzSessionReason.REJECTED_ACTION, off)
            assertEquals(2, asked.size)
        }
    }

    @Test fun cardsHiddenFromTheHandAreNotRecordedAsPlayed() = runTest {
        // 我点了「不出」,有几帧手里少认了 K K:桌上是「不出」,不能记成出了 K K。读全之后照常记不出,接着问 DouZero
        val rightTurn = pairFrame("pair_autoplayed", autoPlay = false)
        val leftTurn = pairFrame("left_turn", badges = false)
        val follow = pairFrame("pair_follow", badges = false)
        val pass = card("PASS", 1100.0, 560.0)
        val (_, asked) = afterRejectedPair { i ->
            when {
                i < 3 -> rightTurn to hand(pairHand - "K" - "K") + pass + leftPass
                i < 6 -> rightTurn to hand(pairHand) + pass + leftPass
                i < 9 -> leftTurn to hand(pairHand) + pass + right("9", "9")
                i < 20 -> follow to hand(pairHand) + right("9", "9") + leftPass
                else -> null
            }
        }
        assertEquals("""[$beforePair,[],["9","9"],[]]""", asked[2])
    }

    private fun handTappedIndices(game: Game) = game.taps.filter { it.second == JjCards.HAND_TAP_Y }
        .map { (x, _) -> (x - 522) / 96 }

    private suspend fun followWithBomb(game: Game, vararg liftsPerRound: Int): ToolExecution {
        val ranks = "SJ 2 A A Q Q J J J 10 10 10 10 8 5 5 3".split(' ')
        val right = listOf("K", "K", "K", "Q").mapIndexed { i, rank -> card(rank, 1470.0 + i * 56, 272.0) }
        val leftPass = card("PASS", 650.0, 200.0)
        val follow = frame("follow")
        val lifts = ArrayDeque(liftsPerRound.toList())
        var lifted = setOf(0, 1, 2, 16)
        var reads = 0
        var processedTaps = 0
        JjDdzTurn.detect = { _, _ ->
            if (game.taps.lastOrNull()?.second == JjDdzScreen.TAP_Y || ++reads > 30) null
            else {
                if (reads == 2) game.frame = follow
                val tapped = handTappedIndices(game).drop(processedTaps)
                processedTaps += tapped.size
                val dropped = tapped.filter { it in lifted }
                if (tapped.isNotEmpty()) {
                    lifted = if (dropped.isNotEmpty()) lifted - dropped.toSet() else lifted + tapped.take(lifts.removeFirstOrNull() ?: 0)
                }
                hand(ranks, lifted) + right + leftPass
            }
        }
        PhoneDdzTurn.advise = { _, _ -> """{"play":["10","10","10","10"]}""" }
        return run(game, start)
    }

    @Test fun waitsForTheWholeDealBeforeTracking() = runTest {
        // 发牌动画:先看到 10 张,等到 17 张才从头记;不能当成中途进来
        replies(hand(seventeen.take(10)), hand(seventeen), hand(seventeen))
        val result = run(Game(JjDdzScreen.PACKAGE, frame("left_turn")), start)
        assertEquals(null, result.text("douzeroOff"))
        assertEquals("17", result.text("handCount"))
    }

    @Test fun joinedMidHandFollowsByPassing() = runTest {
        // 中途进来(9 张、在跟牌):不问 DouZero,规则是不出
        replies(hand(List(9) { "5" }))
        val game = Game(JjDdzScreen.PACKAGE, frame("follow"))
        val result = run(game, start)
        assertEquals(JjDdzScreen.read(game.frame).buttons[0].x to JjDdzScreen.TAP_Y, game.taps.single())
        assertEquals(DdzSessionReason.JOINED_MID_GAME, result.text("douzeroOff"))
    }

    @Test fun joinedMidHandLeadsTheSmallestCard() = runTest {
        val ranks = listOf("A", "9", "3")
        replies(hand(ranks), hand(ranks), hand(ranks), hand(ranks, setOf(2)), hand(ranks, setOf(2)))
        val game = Game(JjDdzScreen.PACKAGE, frame("lead"))
        run(game, start)
        val play = JjDdzScreen.read(game.frame).buttons[2]
        assertEquals(listOf((500 + 2 * 96 + 22) to JjCards.HAND_TAP_Y, play.x to JjDdzScreen.TAP_Y), game.taps)
    }

    @Test fun joinedMidHandLeadsTheSmallestPairBeforeASingle() = runTest {
        // 真机 15:13:记牌断了按规则先出,出了单张 3,地主只剩一张。有对子先出最小的对子
        val ranks = listOf("A", "9", "9", "3")
        replies(hand(ranks), hand(ranks), hand(ranks), hand(ranks, setOf(1, 2)), hand(ranks, setOf(1, 2)))
        val game = Game(JjDdzScreen.PACKAGE, frame("lead"))
        run(game, start)
        assertEquals(listOf(1, 2).map { 500 + it * 96 + 22 }, game.taps.take(2).map { it.first })
        assertEquals(JjDdzScreen.read(game.frame).buttons[2].x, game.taps.last().first)
    }

    @Test fun aFallbackLeadIsNotReportedAsAnAutomaticPlay() = runTest {
        val ranks = listOf("A", "9", "9", "3")
        val pair = hand(ranks, setOf(1, 2))
        replies(hand(ranks), hand(ranks), hand(ranks), pair, pair, hand(listOf("A", "3")))
        val game = Game(JjDdzScreen.PACKAGE, frame("lead"))
        val log = captureLog { assertEquals("2", run(game, start).text("handCount")) }
        assertEquals(JjDdzScreen.read(game.frame).buttons[2].x, game.taps.last().first)
        assertTrue(log, "played_without_me" !in log)
    }

    @Test fun doesNotPlayAnUnmatchedSelectionInThe2156Replay() = runTest {
        val ranks = "BJ 2 2 2 2 A A K K Q J 10 9 8 7 6 5 4 3 3".split(' ')
        // 21:56:24–34, 按 /cards 原始框还原抬牌。每组状态连续出现两帧。
        val observed = listOf(emptySet(), setOf(1, 15, 18), setOf(1, 2), setOf(1, 2, 3, 15, 18), setOf(1, 2, 3, 4))
        val reads = ArrayDeque(listOf(hand(ranks.take(17)), hand(ranks)) + observed.flatMap { listOf(hand(ranks, it), hand(ranks, it)) })
        val game = Game(JjDdzScreen.PACKAGE, frame("beach_scenery"))
        val lead = frame("lead")
        JjDdzTurn.detect = { _, _ -> reads.removeFirstOrNull().also { game.frame = lead } }
        PhoneDdzTurn.advise = { _, _ -> """{"play":["3","6","2","2","2","2"]}""" }

        val log = captureLog { run(game, start) }
        assertTrue(log, "select_failed" in log)
        assertTrue(game.taps.isNotEmpty())
        assertTrue(game.taps.none { it.second == JjDdzScreen.TAP_Y })
    }

    @Test fun aRuleLeadDoesNotPlayAfterOnlyOneFrameWithTheRightCards() = runTest {
        val ranks = listOf("A", "9", "3")
        val extra = hand(ranks, setOf(0, 2))
        val target = hand(ranks, setOf(2))
        replies(hand(ranks), hand(ranks), hand(ranks), extra, target, extra, target)
        val game = Game(JjDdzScreen.PACKAGE, frame("lead"))

        run(game, start)
        assertTrue(game.taps.isNotEmpty())
        assertTrue(game.taps.none { it.second == JjDdzScreen.TAP_Y })
    }

    @Test fun aRuleLeadConfirmsCardsThatLookAlreadySelected() = runTest {
        val ranks = listOf("A", "9", "3")
        val extra = hand(ranks, setOf(0, 2))
        replies(hand(ranks, setOf(2)), extra, extra)
        val game = Game(JjDdzScreen.PACKAGE, frame("lead"))

        run(game, start)
        assertTrue(game.taps.none { it.second == JjDdzScreen.TAP_Y })
    }

    @Test fun rechecksTheSelectionWhenThePlayButtonAppearsLater() = runTest {
        val ranks = listOf("A", "9", "3")
        val lead = frame("lead")
        val hiddenButton = frame("left_turn")
        var reads = 0
        var buttonWasHidden = false
        val game = object : Game(JjDdzScreen.PACKAGE, lead) {
            override suspend fun rawFrame(rows: List<Int>): RawFrame {
                if (reads == 5 && !buttonWasHidden) {
                    buttonWasHidden = true
                    return hiddenButton
                }
                return lead
            }
        }
        JjDdzTurn.detect = { _, _ ->
            when (++reads) {
                in 1..3 -> hand(ranks)
                4, 5 -> hand(ranks, setOf(2))
                6, 7 -> hand(ranks, setOf(0, 2))
                else -> null
            }
        }

        run(game, start)
        assertTrue(buttonWasHidden)
        assertTrue(game.taps.none { it.second == JjDdzScreen.TAP_Y })
    }

    @Test fun aFallbackPlaysTheLowestOvercallWithoutHint() = runTest {
        val game = fallbackFollow(listOf("BJ", "2", "K", "Q"), listOf("J"), lifted = setOf(3))
        val buttons = JjDdzScreen.read(game.frame).buttons
        assertEquals(listOf((500 + 3 * 96 + 22) to JjCards.HAND_TAP_Y, buttons[2].x to JjDdzScreen.TAP_Y), game.taps)
    }

    @Test fun aFallbackBeatsTheSmallJokerWithTheBigJoker() = runTest {
        val game = fallbackFollow(listOf("BJ", "2", "9", "3"), listOf("SJ"), lifted = setOf(0), landlord = DdzSeat.Me)
        val play = JjDdzScreen.read(game.frame).buttons[2]
        assertEquals(listOf(522 to JjCards.HAND_TAP_Y, play.x to JjDdzScreen.TAP_Y), game.taps)
    }

    @Test fun aFallbackBombsAnOpponentWhenNoMatchingPlayCanBeatIt() = runTest {
        val hand = listOf("SJ", "Q", "8", "8", "7", "7", "4", "4", "4", "4")
        val bomb = listOf(6, 7, 8, 9)
        for (lead in listOf(
            listOf("10", "10"), listOf("2", "2"), listOf("9", "8", "7", "6", "5"),
            listOf("J", "J", "J", "6"), listOf("A", "A", "A", "5"), List(4) { "3" },
        )) {
            val game = fallbackFollow(hand, lead, lifted = bomb.toSet())
            assertEquals(lead.toString(), listOf(bomb.first()), handTappedIndices(game))
            assertEquals(JjDdzScreen.read(game.frame).buttons[2].x to JjDdzScreen.TAP_Y, game.taps.last())
        }
    }

    @Test fun aFallbackPrefersTheQueenToBombingASingleEight() = runTest {
        val hand = listOf("SJ", "Q", "8", "8", "7", "7", "4", "4", "4", "4")
        val game = fallbackFollow(hand, listOf("8"), lifted = setOf(1))
        assertEquals(listOf(1), handTappedIndices(game))
        assertEquals(JjDdzScreen.read(game.frame).buttons[2].x to JjDdzScreen.TAP_Y, game.taps.last())
    }

    @Test fun aFallbackPassesOnTheOpponentsRocket() = runTest {
        assertFallbackPass(fallbackFollow(List(4) { "4" }, listOf("BJ", "SJ")))
    }

    @Test fun aFallbackStillPassesOnATeammatesPlay() = runTest {
        assertFallbackPass(fallbackFollow(List(4) { "4" }, listOf("2", "2"), owner = DdzSeat.Left))
    }

    private fun assertFallbackPass(game: Game) {
        assertEquals(listOf(JjDdzScreen.read(game.frame).buttons[0].x to JjDdzScreen.TAP_Y), game.taps)
    }

    private suspend fun fallbackFollow(
        ranks: List<String>, play: List<String>, lifted: Set<Int> = emptySet(), owner: DdzSeat = DdzSeat.Right,
        landlord: DdzSeat = DdzSeat.Right,
    ): Game {
        val game = Game(JjDdzScreen.PACKAGE, frame("follow"))
        val left = if (owner == DdzSeat.Right) listOf(card("PASS", 650.0, 200.0)) else emptyList()
        val boxes = left + play.mapIndexed { i, rank ->
            card(rank, (if (owner == DdzSeat.Right) 1600.0 else 650.0) + 56 * i, 272.0)
        }
        val selected = hand(ranks, lifted) + boxes
        replies(hand(ranks) + boxes, hand(ranks) + boxes, selected, selected)
        val session = JjDdzTurn.Session("", 1).apply { lordSeen = landlord; lordFrames = 12 }
        JjDdzTurn.byRules(toolDispatcher(game).ctx, session, JjDdzScreen.read(game.frame), JjCards.table(hand(ranks) + boxes, game.frame.width))
        return game
    }

    @Test fun aTrackingFailureDumpsTheLastSixSentJpegsAndPrunesOldFiles() = runTest {
        val dir = temp.newFolder("jjdump")
        repeat(301) { index ->
            File(dir, "old-$index.jpg").apply { writeText("old"); setLastModified(1_000L + 1_000 * index) }
        }
        val game = Game(JjDdzScreen.PACKAGE, frame("beach_scenery"), dir)
        val lead = frame("lead")
        var reads = 0
        JjDdzTurn.detect = { _, _ ->
            when (++reads) {
                in 1..6 -> emptyList()
                7 -> emptyList<JjCard>().also { game.frame = lead }
                8 -> hand(listOf("3"))
                else -> null
            }
        }
        assertEquals(DdzSessionReason.JOINED_MID_GAME, run(game, start).text("douzeroOff"))
        val dumped = withContext(Dispatchers.IO) {
            withTimeout(3_000) {
                var files: List<File>
                do {
                    files = dir.listFiles().orEmpty().filter { "_${DdzSessionReason.JOINED_MID_GAME}_" in it.name }.sortedBy { it.name }
                    if (files.size < 6 || files.any { it.length() != 1L }) delay(10)
                } while (files.size < 6 || files.any { it.length() != 1L })
                files
            }
        }
        assertEquals((3..8).toList(), dumped.map { it.readBytes().single().toInt() })
        assertTrue(dumped.all { it.name.matches(Regex("[0-9]{6}\\.[0-9]{3}_joined_mid_game_[0-5]\\.jpg")) })
        assertEquals(300, dir.listFiles()!!.size)
        assertTrue(!File(dir, "old-6.jpg").exists())
        assertTrue(File(dir, "old-7.jpg").exists())
    }

    @Test fun aTrackingFailureKeepsSixRecentFramesAndSamplesTwentySeconds() = runTest {
        val dir = temp.newFolder("window")
        val session = JjDdzTurn.Session("", 1) { dir }
        repeat(151) { i ->
            now = i * 200L
            session.rememberShot(byteArrayOf(i.toByte()))
        }
        DdzTracker(onBroken = session::dump).fail("window")
        // 后台写入串行。等后续的一张写完，断档的文件就全部可读。
        val marker = temp.newFolder("marker")
        JjDdzTurn.Session("", 1) { marker }.apply {
            rememberShot(byteArrayOf(1))
            dump("marker")
        }
        withContext(Dispatchers.IO) {
            withTimeout(3_000) {
                while (marker.listFiles().orEmpty().none { it.length() == 1L }) delay(10)
            }
        }
        val shots = dir.listFiles()!!.map { it.readBytes().single().toUByte().toInt() }.sorted()
        assertTrue(shots.toString(), shots.size <= 26)
        assertEquals((145..150).toList(), shots.takeLast(6))
        val sampled = shots.dropLast(6)
        assertEquals((10..28).toList(), sampled.map { it / 5 })
        assertTrue(sampled.first() in 50..54)
    }

    @Test fun aDouZeroErrorDumpsAtTheDecisionThatBrokeTracking() = runTest {
        val dir = temp.newFolder("jjdump")
        val game = Game(JjDdzScreen.PACKAGE, frame("beach_scenery"), dir)
        val follow = frame("follow")
        assertEquals(DdzSeat.Right, JjDdzScreen.read(follow).redLord)
        val cards = hand(seventeen.map { if (it == "4") "3" else it })
        val table = cards + listOf(card("PASS", 650.0, 200.0), card("3", 1600.0, 272.0), card("3", 1656.0, 272.0))
        var reads = 0
        JjDdzTurn.detect = { _, _ ->
            now += 1_000
            when (++reads) {
                1 -> cards.also { game.frame = follow }
                in 2..12 -> table
                else -> null
            }
        }
        var lastAtAdvice = 0
        PhoneDdzTurn.advise = { _, request ->
            assertEquals("""[["3","?"],[]]""", Json.parseToJsonElement(request).jsonObject["history"].toString())
            lastAtAdvice = reads
            """{"error":"ambiguous_card"}"""
        }
        assertEquals("douzero_ambiguous_card", run(game, start).text("douzeroOff"))
        val dumped = withContext(Dispatchers.IO) {
            withTimeout(3_000) {
                while (dir.listFiles().orEmpty().count { it.length() == 1L } < lastAtAdvice) delay(10)
                dir.listFiles()!!.toList()
            }
        }
        assertEquals((1..lastAtAdvice).toList(), dumped.map { it.readBytes().single().toInt() }.sorted())
        assertTrue(dumped.all { "_douzero_ambiguous_card_" in it.name })
    }

    @Test fun aFallbackIsNotReportedAsAnAutomaticPlay() = runTest {
        val game = Game(JjDdzScreen.PACKAGE, frame("left_turn"))
        val follow = frame("follow")
        var reads = 0
        JjDdzTurn.detect = { _, _ ->
            when (++reads) {
                in 1..4 -> hand(seventeen)
                5 -> hand(seventeen).also { game.frame = follow }
                6 -> hand(seventeen).also { now = 1_000 }
                7 -> (hand(seventeen) + card("PASS", 650.0, 200.0) + card("Q", 1600.0, 272.0)).also { now = 6_000 }
                8, 9 -> hand(seventeen)
                10, 11 -> hand(seventeen, setOf(4))
                12 -> hand(seventeen.filter { it != "K" })
                else -> null
            }
        }
        val log = captureLog { assertEquals("16", run(game, start).text("handCount")) }
        assertEquals(listOf((500 + 4 * 96 + 22) to JjCards.HAND_TAP_Y, JjDdzScreen.read(follow).buttons[2].x to JjDdzScreen.TAP_Y), game.taps)
        assertTrue(log, "played_without_me" !in log)
    }

    @Test fun waitsAgainAfterTheGamePassesForMe() = runTest {
        val dealt = hand("SJ 2 A A K K Q J J J 8 6 5 5 4 3 3".split(' '))
        val right = listOf("2", "2", "2", "9").mapIndexed { i, rank -> card(rank, 1470.0 + i * 56, 272.0) }
        val bomb = List(4) { card("10", 650.0 + it * 56, 272.0) }
        val fullHouse = listOf("6", "6", "6", "3", "3").mapIndexed { i, rank -> card(rank, 650.0 + i * 56, 272.0) }
        val myPass = card("PASS", 454.0, 656.0)
        val rightPass = card("PASS", 1595.0, 217.0)

        assertSettleDeadline(10_000L,
            Triple(1_000L, "left_turn", dealt + right),
            Triple(1_500L, "left_turn", dealt + right),
            Triple(2_000L, "follow", dealt + right + bomb),
            Triple(2_500L, "right_turn", dealt + bomb + myPass),
            Triple(3_000L, "right_turn", dealt + bomb + myPass),
            Triple(5_000L, "left_turn", dealt + rightPass),
            Triple(5_200L, "left_turn", dealt + rightPass),
            Triple(5_800L, "beach_scenery", dealt + fullHouse.dropLast(1)),
            Triple(6_000L, "follow", dealt + fullHouse),
            Triple(8_000L, "follow", dealt),
            Triple(9_999L, "follow", dealt),
            Triple(10_000L, "follow", dealt),
        )
    }

    @Test fun keepsWaitingThroughAFrameWithoutButtonsOrOpponentClock() = runTest {
        val dealt = hand(seventeen)
        val flicker = JjDdzScreen.read(frame("beach_scenery"))
        assertEquals(DdzPhase.Other, flicker.phase)
        assertEquals(null, flicker.turn)

        assertSettleDeadline(5_000L,
            Triple(1_000L, "follow", dealt),
            Triple(3_000L, "beach_scenery", dealt),
            Triple(4_999L, "follow", dealt),
            Triple(5_000L, "follow", dealt),
        )
    }

    private suspend fun assertSettleDeadline(deadline: Long, vararg reads: Triple<Long, String, List<JjCard>>) {
        val frames = reads.map { (_, name, _) -> name }.distinct().associateWith(::frame)
        val game = Game(JjDdzScreen.PACKAGE, frames.getValue(reads.first().second))
        val decisions = mutableListOf<Long>()
        JjDdzTurn.think = { decisions += now }
        var index = 0
        JjDdzTurn.detect = { _, _ ->
            reads.getOrNull(index++)?.let { (at, _, cards) ->
                now = at
                reads.getOrNull(index)?.let { (_, next, _) -> game.frame = frames.getValue(next) }
                cards
            }
        }

        val result = run(game, start)
        assertEquals(listOf(deadline), decisions)
        assertEquals("history_not_ready", result.text("douzeroOff"))
        assertFallbackPass(game)
    }

    private suspend fun captureLog(block: suspend () -> Unit): String {
        val log = ByteArrayOutputStream()
        val original = System.out
        PrintStream(log).use { output ->
            System.setOut(output)
            try {
                block()
            } finally {
                System.setOut(original)
            }
        }
        return log.toString()
    }

    @Test fun aBombIsNotTheFallbackLead() = runTest {
        val ranks = listOf("A", "7", "7", "7", "7", "3")
        assertEquals(null, JjDdzTurn.smallestGroup(JjCards.table(hand(ranks), 2408)))
        assertEquals(setOf(1, 2, 3), JjDdzTurn.smallestGroup(JjCards.table(hand(listOf("K", "8", "8", "8", "4")), 2408)))
    }

    @Test fun aRocketAnimationHidingTheHandDoesNotEndTheHand() = runTest {
        // 真机 15:04:王炸特效挡了手牌几帧,工具当成一手打完,手牌回来又当成中途进来,按规则先出了单张 9
        val sixteen = seventeen.drop(1)
        replies(hand(seventeen), hand(sixteen), *Array(6) { emptyList<JjCard>() }, hand(sixteen))
        val game = Game(JjDdzScreen.PACKAGE, frame("beach_scenery"))
        val result = run(game, """{"action":"start","mode":"human","advisor":"http://mac:3426","auto":true,"hands":3}""")
        assertEquals("0", result.text("handsPlayed"))
        assertEquals(null, result.text("douzeroOff"))
    }

    @Test fun aSteadyLowScoreReadCountsAfterAWhile() {
        // 真机 15:30:地主出小王,分数一直 0.73–0.80(门槛 0.8),原来等 4 秒就断了记牌。连着 1.5 秒一样就算认准
        val s = JjDdzTurn.Session("http://mac:3426", 1)
        val joker = JjCards.table(listOf(JjCard("SJ", 1600.0, 272.0, 1640.0, 325.0, 0.74)), 2408)
        now = 0
        assertEquals(DdzSeen.Unsure, JjDdzTurn.steady(s, joker, DdzSide.Right))
        now = 1_000
        assertEquals(DdzSeen.Unsure, JjDdzTurn.steady(s, joker, DdzSide.Right))
        now = 1_600
        assertEquals(DdzSeen.Cards(listOf("SJ")), JjDdzTurn.steady(s, joker, DdzSide.Right))
    }

    @Test fun aChangingOrVeryLowReadNeverCounts() {
        val s = JjDdzTurn.Session("http://mac:3426", 1)
        val sj = JjCards.table(listOf(JjCard("SJ", 1600.0, 272.0, 1640.0, 325.0, 0.74)), 2408)
        val bj = JjCards.table(listOf(JjCard("BJ", 1600.0, 272.0, 1640.0, 325.0, 0.74)), 2408)
        val faint = JjCards.table(listOf(JjCard("SJ", 1600.0, 272.0, 1640.0, 325.0, 0.4)), 2408)
        now = 0; JjDdzTurn.steady(s, sj, DdzSide.Right)
        now = 1_000; JjDdzTurn.steady(s, bj, DdzSide.Right)
        now = 2_000
        assertEquals(DdzSeen.Unsure, JjDdzTurn.steady(s, bj, DdzSide.Right))
        now = 0; JjDdzTurn.steady(s, faint, DdzSide.Right)
        now = 5_000
        assertEquals(DdzSeen.Unsure, JjDdzTurn.steady(s, faint, DdzSide.Right))
    }

    @Test fun theFallbackBeatsOnlyTheLandlord() {
        val s = JjDdzTurn.Session("http://mac:3426", 1)
        val rightPlayed = JjCards.table(listOf(card("PASS", 650.0, 200.0), card("SJ", 1600.0, 272.0)), 2408)
        val leftPlayed = JjCards.table(listOf(card("9", 650.0, 272.0)), 2408)
        // 地主还没认出来:不压
        assertEquals(null, JjDdzTurn.opposingPlay(s, rightPlayed))
        s.lordSeen = DdzSeat.Right; s.lordFrames = 10
        assertEquals(listOf("SJ"), JjDdzTurn.opposingPlay(s, rightPlayed))
        // 左家是队友:他的牌不压
        assertEquals(null, JjDdzTurn.opposingPlay(s, leftPlayed))
        s.lordSeen = DdzSeat.Me; s.lordFrames = 20
        assertEquals(listOf("9"), JjDdzTurn.opposingPlay(s, leftPlayed))
    }

    private fun card(rank: String, x: Double, y: Double) = JjCard(rank, x, y, x + 40, y + 53, 0.99)

    @Test fun cardsLeavingTheHandWithoutTheToolAreReported() {
        val s = JjDdzTurn.Session("http://mac:3426", 1)
        s.lastRanks = listOf("A", "A", "A", "Q", "J", "J", "J", "9", "3")
        // 游戏替我出了 A A A Q
        assertEquals(listOf("A", "A", "A", "Q"), JjDdzTurn.playedWithoutMe(s, listOf("J", "J", "J", "9", "3")))
        // 工具自己出的那手不算
        s.expectedHand = listOf("J", "J", "J", "9", "3")
        assertEquals(null, JjDdzTurn.playedWithoutMe(s, listOf("J", "J", "J", "9", "3")))
        // 认错成别的牌(不是少了几张)不算
        s.expectedHand = null
        assertEquals(null, JjDdzTurn.playedWithoutMe(s, listOf("K", "J", "J", "9")))
    }

    @Test fun theResultOverlayDoesNotLookLikeAnAutomaticPlay() {
        val s = JjDdzTurn.Session("", 1)
        // 16:50:12 结算浮层盖住手牌，只有小王还读得到。
        s.lastRanks = listOf("SJ", "2", "A", "A", "Q", "10", "10", "9", "9", "8", "8", "7", "6", "5", "5", "4", "4")
        assertEquals(null, JjDdzTurn.playedWithoutMe(s, listOf("SJ")))
    }

    @Test fun switchingAwayPausesWithoutTapping() = runTest {
        replies(hand(seventeen))
        val game = Game(JjDdzScreen.PACKAGE, frame("left_turn"))
        val ctx = toolDispatcher(game).ctx
        run(game, start, ctx)
        game.app = "com.tencent.mm"
        val result = run(game, """{"action":"wait"}""", ctx)
        assertEquals(DdzSessionReason.APP_SWITCH, result.text("reason"))
        assertTrue(game.taps.isEmpty())
    }

    @Test fun stopEndsTheSession() = runTest {
        replies()
        val game = Game(JjDdzScreen.PACKAGE, frame("left_turn"))
        val ctx = toolDispatcher(game).ctx
        run(game, start, ctx)
        assertEquals("stopped", run(game, """{"action":"stop"}""", ctx).text("state"))
        assertEquals("stopped", run(game, """{"action":"wait"}""", ctx).text("state"))
    }
}
