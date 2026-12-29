package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.capability.CapabilityKey
import com.wangzan101.mika.core.run.waitOrSteer
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.screen.uistate.RawFrame
import com.wangzan101.mika.core.screen.uistate.screen
import com.wangzan101.mika.core.screen.uistate.VisibleTextLine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.net.URI
import java.util.UUID
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * JJ 斗地主(cn.jj)真人场的全自动打法:只做 human 模式的 start / wait / stop。
 * 按钮和闹钟在手机上看像素([JjDdzScreen]);牌每一轮截一张 JPEG 交给电脑认([JjCards]),喂给 [DdzTracker] 记牌,
 * 轮到自己就问 DouZero。和经典版([PhoneDdzTurn])共用记牌、问 DouZero、叫分建议,别的流程各写各的:
 * 经典版每 150ms 在手机上同步读牌,这里一轮要等电脑回话。
 *
 * 认不出的画面一下都不点;连不上电脑、切走了 App、很久没有手牌(没见过的弹窗)、到了终局页都停下交还模型。
 */
internal object JjDdzTurn {
    private val STATE = CapabilityKey<Session>("jj_ddz_turn")
    private const val POLL_MS = 150L
    /** 电脑连着这么多轮认不了牌就停。 */
    private const val DETECT_FAILURES = 4
    /** 连着这么多轮没有手牌,上一手就打完了;再看到手牌是新的一手。 */
    private const val NEW_HAND_GAP = 6
        /**
     * 没有手牌这么久:多半是没见过的弹窗,停下交还模型。锦标赛轮与轮之间的「比赛进度」画面
     * 要等别桌打完,真机 11:32 超过 90 秒,工具停了、模型又没认出来,这一轮差点没人打;放宽到 5 分钟。
     */
    private const val IDLE_MS = 300_000L
    /** 轮到自己时别家的牌还没读稳,最多再等这么久(倒计时 15 秒)。 */
    private const val SETTLE_MS = 4_000L
    /** 松手后留出约 200ms 给抬牌动画，再点下一张或截屏核对。 */
    private const val LIFT_MS = 200L
    private const val SETTLE_READS = 4
    private const val SELECT_STALLED_ROUNDS = 2
    private const val SELECT_EXTRA_ROUNDS = 3
    /** 等「出牌」变绿最多约 1 秒。 */
    private const val PLAYABLE_READS = 7
    private const val THOUGHT_MS = 1_500L
    private const val HOLD_MS = 150L
    /** 一轮截屏 + 认牌超过这么久就打日志。 */
    private const val SLOW_FRAME_MS = 3_000L
    /** 别家出的牌分数不到 SURE、但连着这么久点数都一样,就算认准。 */
    private const val STEADY_MS = 1_500L
    /** 单凭重复读数可接受的最低分；更低的重叠框还要用副牌张数排除所有其他点数。 */
    private const val STEADY_MIN_SCORE = 0.6
    private const val TRICK_PLAY_FRAMES = 2
    /** 18:00:43 的左槽「2」最低约 0.56，右槽 6/9 的分差约 0.16。 */
    private const val BOTTOM_MIN_SCORE = 0.55
    private const val BOTTOM_SCORE_GAP = 0.10
    // 22:36:43 首次决策前只有两帧同时读到 20 张手牌和 8 5 4，要求每槽领先两票。
    private const val BOTTOM_VOTE_GAP = 2
    /** 炸弹、火箭的特效会挡住人物一两帧。 */
    private const val LORD_FRAMES = 5
    private const val ME_LORD_FRAMES = 12
    private const val AGAIN_GAP_MS = 5_000L
    private const val MAX_HANDS = 30
    private const val HAND_SIZE = 17
    private const val DUMP_FRAMES = 6
    private const val DUMP_HISTORY_SECONDS = 20
    private const val SECOND_MS = 1_000L
    private const val DUMP_FILES = 300
    private val dumpWriter = Executors.newSingleThreadExecutor { job -> Thread(job, "jjdump").apply { isDaemon = true } }

    internal class OpponentTrick(val seat: DdzSeat, val historySize: Int, val cards: List<String>) {
        var cardFrames = 0
        var clearedAt: Long? = null
        var sawOtherBeforePass = false
        var sawMeBeforePass = false
        var otherPassed = false
        var mePassed = false
        var clockSteps = 0
    }

    internal data class BottomRow(val centers: List<Double>, val ranks: List<String>)

    internal data class RocketGap(val seat: DdzSeat, val historySize: Int, val counts: Map<DdzSide, Int>?, val explosion: Boolean)

    internal class CountedPlay(val seat: DdzSeat, val historySize: Int, val cards: List<String>, val hand: List<String>) {
        var sawPasses = false
        var sawOtherPass = false
    }

    internal class Session(
        val advisor: String, var handsLeft: Int,
        private val readShotText: suspend (ByteArray) -> List<VisibleTextLine>? = { null },
        private val dumpDirectory: () -> File? = { null },
    ) {
        private val sessionId = UUID.randomUUID().toString()
        private val advisorHost = runCatching { URI(advisor).host }.getOrNull()
        private var handIndex = 0
        var handLog: JjHandLog? = null
            private set

        fun startLog() { handLog = JjHandLog(++handIndex) }

        @Synchronized fun finishLog(end: String) {
            val log = handLog ?: return
            handLog = null
            runCatching {
                val reason = if (log.ending.sawResult) "settlement" else end
                val samples = log.ending.samples().ifEmpty {
                    recentShots.filter { it.hand == log.index }.map { it.jpeg }.ifEmpty { listOfNotNull(log.tableShot) }
                }
                JjHandLog.write(log.snapshot(sessionId, advisorHost, reason, tracker ?: closed),
                    log.ending.candidates(), log.tableShot, readShotText, dumpDirectory) {
                    dumpFrames(samples, "unknown", "hand_${log.index}_${sessionId}_")
                }
            }.onFailure { println("JJTRACE hand_log_error ${it.message}") }
        }

        private class Shot(val at: Long, val jpeg: ByteArray, val hand: Int?)
        private val recentShots = ArrayDeque<Shot>(DUMP_FRAMES)
        private val sampledShots = ArrayDeque<Shot>(DUMP_HISTORY_SECONDS + 1)
        var tracker: DdzTracker? = null
        val bottomVotes = List(3) { mutableMapOf<String, Int>() }
        var bottomCenters = emptyList<Double>()
        var staleBottom: BottomRow? = null
        var emptyBottomInCall = 0
        var opponentTrick: OpponentTrick? = null
        var rocketGap: RocketGap? = null
        var countedPlay: CountedPlay? = null
        var recoveredLeader: DdzSeat? = null
        var previousPlayBoxes = emptyMap<DdzSide, List<JjCard>>()
        /** 上一帧某家只露出一个牌角时的点数，不论把握高低。 */
        var previousCorners = emptyMap<DdzSide, String?>()
        var previousRawTurn: DdzSeat? = null
        var state = DdzSessionState.Idle
        var reason: String? = null
        var stopped = false
        var handsPlayed = 0
        /** 工具出完这一手后手里该剩的牌;下一手认到的不一样就是有张牌认错、点错了。 */
        var expectedHand: List<String>? = null
        /** 要出的牌没点成时的手牌和已记手数:这一手最后出了什么,要看手牌少了哪几张(见 [playedForMe])。 */
        var unplayed: Pair<List<String>, Int>? = null
        var bid = false
        /** 叫分时的手牌:都不叫游戏会重新发牌,再轮到叫分时手牌不一样就是新发的,要重新叫。 */
        var bidHand: List<String>? = null
        /** 这一个决定已经点过了。按钮残留、桌面未变时不再点。 */
        var acted = false
        var opponentPlaysAtAction = emptyMap<DdzSide, List<String>>()
        var noHand = 0
        /** 最近一次读稳的手牌;一手被当成打完时连同记牌一起留着,特效挡住手牌后原样回来就接着记(见 drive)。 */
        var lastRanks: List<String>? = null
        var closed: DdzTracker? = null
        /** 左右两家认不准的那手:点数和第一次看到的时刻;连着 [STEADY_MS] 一样就算认准(见 steady)。 */
        val unsure = mutableMapOf<DdzSide, Pair<List<String>, Long>>()
        var closedHand: List<String>? = null
        var lastHandAt = 0L
        var settleSince = 0L
        var detectFailures = 0
        /** 出牌时从人物衣服看出的地主,和连着几帧都是它;读稳了才拿来核对记牌认的地主。 */
        var lordSeen: DdzSeat? = null
        var lordFrames = 0
        /** 这一手记牌断掉的原因已经打过日志了。 */
        var brokenLogged = false
        /** 上次点「再来一局」的时刻:点完页面要一两秒才走,别连着点。 */
        var againAt = 0L
        var lastPhase = DdzPhase.Other
        var handCount = 0

        fun rememberShot(jpeg: ByteArray) {
            val shot = Shot(PhoneDdzTurn.clock(), jpeg, handLog?.index)
            if (recentShots.size == DUMP_FRAMES) recentShots.removeFirst()
            recentShots.addLast(shot)
            if (sampledShots.lastOrNull()?.at?.div(SECOND_MS) == shot.at / SECOND_MS) sampledShots.removeLast()
            sampledShots.addLast(shot)
            val cutoff = shot.at - DUMP_HISTORY_SECONDS * SECOND_MS
            while (sampledShots.size > DUMP_HISTORY_SECONDS + 1 || sampledShots.first().at < cutoff) sampledShots.removeFirst()
        }

        fun dump(reason: String) {
            val cutoff = PhoneDdzTurn.clock() - DUMP_HISTORY_SECONDS * SECOND_MS
            val sampled = sampledShots.filter { it.at >= cutoff && it !in recentShots }.takeLast(DUMP_HISTORY_SECONDS)
            val frames = (sampled + recentShots).map { it.jpeg }
            dumpFrames(frames, reason)
        }

        private fun dumpFrames(frames: List<ByteArray>, reason: String, prefix: String = "") {
            if (frames.isEmpty()) return
            val at = System.currentTimeMillis()
            dumpWriter.execute {
                runCatching {
                    val dir = checkNotNull(dumpDirectory()) { "external files unavailable" }
                    check(dir.isDirectory || dir.mkdirs()) { "mkdir $dir" }
                    val files = checkNotNull(dir.listFiles()) { "list $dir" }.filter { it.isFile && it.extension == "jpg" }
                    files.sortedWith(compareBy({ it.lastModified() }, { it.name }))
                        .take((files.size + frames.size - DUMP_FILES).coerceAtLeast(0))
                        .forEach { check(it.delete()) { "delete $it" } }
                    val format = SimpleDateFormat("HHmmss.SSS", Locale.ROOT)
                    val safeReason = reason.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(120)
                    var timestamp = at
                    var basename: String
                    do {
                        basename = "$prefix${format.format(Date(timestamp++))}_$safeReason"
                    } while ((0 until DUMP_FRAMES + DUMP_HISTORY_SECONDS).any { File(dir, "${basename}_$it.jpg").exists() })
                    frames.forEachIndexed { i, jpeg -> File(dir, "${basename}_$i.jpg").writeBytes(jpeg) }
                    println("JJTRACE dump $basename frames=${frames.size}")
                }.onFailure { println("JJTRACE dump_error $reason ${it.message}") }
            }
        }
    }

    /**
     * 出牌前想一会儿(0.8–2 秒):每次都秒点太像机器。叫分不另外想:问 /bid 本身就要 3 秒,
     * 2026-11-21 真机上工具接手晚,再加 1.5–4 秒就超时了,游戏替我不叫还进了托管。测试里换掉。
     */
    internal var think: suspend () -> Unit = { delay(Random.nextLong(800, 2_000)) }

    /** 诊断:每个决定和记牌断掉的原因打到 logcat(JJTRACE),真机上查为什么没压、没出。 */
    private fun trace(s: Session, msg: String) = println("JJTRACE ${s.tracker?.broken ?: "ok"} $msg")

    /** 把一帧交给电脑认牌;测试里换掉。 */
    internal var detect: suspend (url: String, jpeg: ByteArray) -> List<JjCard>? = JjCards::detect

    private suspend fun readCards(s: Session, jpeg: ByteArray): List<JjCard>? {
        s.rememberShot(jpeg)
        return detect(s.advisor, jpeg).also { if (it == null) s.handLog?.failure("cards_error") }
    }

    fun active(ctx: ToolContext): Boolean = ctx[STATE]?.let { !it.stopped } == true

    suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val action = a.str("action") ?: return refused("action_required")
        if (action == "stop") {
            val s = ctx[STATE] ?: return refused("not_started")
            s.stopped = true
            s.finishLog(if (s.closed != null) "hand_gap" else "stopped")
            s.state = DdzSessionState.Stopped
            s.reason = DdzSessionReason.USER_STOP
            return result(s)
        }
        if (action == "start") {
            if (a.str("mode") != DdzMode.Human.wire) return refused("jj_human_only")
            val advisor = a.str("advisor") ?: return refused("advisor_required")
            if (!a.bool("auto", false)) return refused("jj_auto_only")
            if (!PhoneDdzTurn.probeAdvisor(advisor)) return refused(DdzSessionReason.SERVICE_UNAVAILABLE)
            ctx[STATE]?.let { it.finishLog(if (it.closed != null) "hand_gap" else "replaced") }
            val s = Session(advisor, a.int("hands", 1, MAX_HANDS) ?: 1, ctx.screen::readShotText, ctx.screen::jjDumpDirectory)
            s.lastHandAt = PhoneDdzTurn.clock()
            ctx[STATE] = s
            return drive(ctx, s)
        }
        val s = ctx[STATE] ?: return refused("not_started")
        if (s.stopped) return result(s)
        return when (action) {
            // 停下的原因还在:模型处理完(关了弹窗、点了继续)再 wait 接着打
            "wait" -> {
                s.resetTurnReads()
                s.state = DdzSessionState.Playing
                s.reason = null
                s.detectFailures = 0
                s.lastHandAt = PhoneDdzTurn.clock()
                drive(ctx, s)
            }
            else -> refused("jj_unsupported_action")
        }
    }

    private suspend fun drive(ctx: ToolContext, s: Session): ToolExecution =
        withContext(JjTimeoutCounter { s.handLog?.failure("timeouts") }) { poll(ctx, s, this) }

    private suspend fun poll(ctx: ToolContext, s: Session, scope: CoroutineScope): ToolExecution {
        while (true) {
            if (s.stopped) return result(s)
            if (ctx.screen.peek().packageName != JjDdzScreen.PACKAGE) return pause(s, DdzSessionReason.APP_SWITCH)
            val t0 = PhoneDdzTurn.clock()
            val frame = ctx.screen.rawFrame(JjDdzScreen.ROWS)
            val t1 = PhoneDdzTurn.clock()
            val jpeg = frame?.let { ctx.screen.quickShot() }
            val t2 = PhoneDdzTurn.clock()
            val view = frame?.let(JjDdzScreen::read)
            val log = s.handLog
            val empty = s.noHand > 0 || s.expectedHand?.isEmpty() == true
            val checkBadges = log != null && view?.phase == DdzPhase.Other
            val seenCounts = if (frame != null && checkBadges) JjDdzScreen.counts(frame) else null
            if (frame != null && view != null && jpeg != null && !view.phase.mine()) {
                log?.ending?.observe(frame, view, seenCounts, t2, empty, jpeg)
            }
            // Sample while the ordinary opponent /cards call is in flight. Extra JPEGs never
            // go to /cards. A decision cancels the sampler without joining screenshot or OCR work.
            val sampler = if (jpeg != null && view?.phase == DdzPhase.Other && log != null && !log.ending.samplingFinished(t2)) {
                scope.launch { sampleDuringCardRead(ctx, s, log, empty) }
            } else null
            val cards = try { jpeg?.let { readCards(s, it) } } finally { sampler?.cancel() }
            val t3 = PhoneDdzTurn.clock()
            // 真机 15:13:23–37:14 秒没有一张截图到电脑,工具一步没动,超时进了托管;当时分不清卡在截屏、网络还是电脑。
            // 慢的一轮和失败的一轮都打出来,各步用了多久
            if (t3 - t0 > SLOW_FRAME_MS || frame == null || cards == null) {
                s.resetTurnReads()
                trace(s, "frame raw=${t1 - t0}ms${if (frame == null) "(null)" else ""} shot=${t2 - t1}ms${if (frame != null && jpeg == null) "(null)" else ""} " +
                    "cards=${t3 - t2}ms${if (jpeg != null && cards == null) "(null)" else ""} fails=${s.detectFailures + if (cards == null) 1 else 0}")
            }
            if (frame == null || view == null || cards == null) {
                if (++s.detectFailures >= DETECT_FAILURES) return pause(s, DdzSessionReason.SERVICE_UNAVAILABLE)
                waitOrSteer { delay(POLL_MS) } ?: return result(s)
                continue
            }
            s.detectFailures = 0
            val payout = !view.phase.mine() && JjDdzScreen.payoutVisible(frame)
            // Play/recovery keeps its original positive-only decoder, including its alternate layout.
            fun trackerCounts() = if (checkBadges && seenCounts != null && 0 !in seenCounts.values) seenCounts
                else JjDdzScreen.counts(frame, includeZero = false)
            val table = JjCards.table(cards, frame.width)
            s.handCount = table.hand.size
            if (!view.phase.mine()) s.acted = false
            // 游戏替我过牌也会换闹钟；按钮闪帧时保留本轮的读稳计时。
            if (view.turn == DdzSeat.Left || view.turn == DdzSeat.Right) s.settleSince = 0
            val previousPhase = s.lastPhase
            s.lastPhase = view.phase
            // 托管(超时后游戏替我打):先把它取消,不然按钮都不出来。「取消托管」盖在手牌上,看不到手牌就不点:
            // 斗地主大厅泳池的池水在同一处也是这种蓝
            if (view.phase == DdzPhase.AutoPlay && table.hand.isNotEmpty()) {
                if (s.handLog == null && s.tracker == null && s.closed == null) s.startLog()
                if (previousPhase != DdzPhase.AutoPlay) s.handLog?.failure("auto_play")
                s.resetTurnReads()
                if (PhoneDdzTurn.clock() - s.againAt > AGAIN_GAP_MS) {
                    s.handLog?.failure("cancel_auto")
                    trace(s, "cancel_auto")
                    tap(ctx, s, view.buttons[0].x, JjDdzScreen.AUTO_TAP_Y)
                    s.againAt = PhoneDdzTurn.clock()
                }
                waitOrSteer { delay(POLL_MS) } ?: return result(s)
                continue
            }
            if (table.hand.isEmpty()) {
                if (!view.phase.mine()) {
                    log?.ending?.observe(frame, view, seenCounts, t2, empty = true, jpeg)
                    val played = (table.mine as? DdzSeen.Cards)?.ranks
                    val allPlayed = played != null && seenCounts != null && 0 !in seenCounts.values && played.sorted() == s.lastRanks?.sorted()
                    if (s.expectedHand?.isEmpty() == true || allPlayed) log?.ending?.ownHandCleared()
                }
                observeClearedTable(s, table, view, trackerCounts(), JjDdzScreen.explosion(frame))
                if (++s.noHand == NEW_HAND_GAP && s.tracker != null) {
                    // 一手打完。记牌先留着:王炸、炸弹的特效会挡住手牌好几帧,手牌原样回来就不是新的一手
                    s.closed = s.tracker
                    s.closedHand = s.expectedHand ?: s.lastRanks
                    s.tracker = null
                    s.expectedHand = null
                    s.handsPlayed++
                    s.handLog?.endedAt = System.currentTimeMillis()
                    if (--s.handsLeft <= 0) {
                        s.finishLog("hand_gap")
                        s.state = DdzSessionState.Result
                        return result(s)
                    }
                }
                if (view.phase == DdzPhase.Result) {
                    if (JjDdzScreen.finalPage(view, frame.width)) {
                        // 整轮打完:再点「再来一局」是重新报名,会扣金币(2026-12-25 真机),停下交还,由用户决定
                        if (s.tracker == null) {
                            s.finishLog("hand_gap")
                            trace(s, "final_page hands=${s.handsPlayed}")
                            s.state = DdzSessionState.Result
                            return result(s)
                        }
                    } else if (PhoneDdzTurn.clock() - s.againAt > AGAIN_GAP_MS) {
                        // 牌桌上打完一手:还没打够就点「再来一局」(白名单里唯一会点的结算按钮)
                        think()
                        tap(ctx, s, view.buttons[0].x, JjDdzScreen.AGAIN_TAP_Y)
                        s.againAt = PhoneDdzTurn.clock()
                        s.lastHandAt = s.againAt
                    }
                }
                if (PhoneDdzTurn.clock() - s.lastHandAt > IDLE_MS) {
                    if (s.closed != null) s.finishLog("hand_gap")
                    return pause(s, DdzSessionReason.UNKNOWN_SCENE)
                }
                waitOrSteer { delay(POLL_MS) } ?: return result(s)
                continue
            }
            s.lastHandAt = PhoneDdzTurn.clock()
            if (s.noHand >= NEW_HAND_GAP || s.tracker == null) {
                val back = s.closed?.takeIf {
                    table.hand.size != HAND_SIZE && !table.handUnsure && table.handRanks.sorted() == s.closedHand?.sorted()
                }
                // 牌是一张张发下来的:没到 17 张、也还没轮到我出牌,就是还在发牌,等发完再从头记
                if (back == null && table.hand.size != HAND_SIZE && view.phase != DdzPhase.Lead && view.phase != DdzPhase.Follow) {
                    waitOrSteer { delay(POLL_MS) } ?: return result(s)
                    continue
                }
                if (back != null) {
                    // 真机 15:04:王炸特效挡了手牌 3 秒,当成一手打完、又当成中途进来,按规则先出了单张 9 输掉
                    trace(s, "resume_after_gap hand=${table.handRanks.joinToString(" ")}")
                    s.tracker = back
                    s.handLog?.endedAt = null
                    s.handsPlayed--
                    s.handsLeft++
                } else {
                    newHand(s, table)
                }
                s.closed = null
                s.closedHand = null
            }
            s.noHand = 0
            if (log != null && log === s.handLog && log.ending.captured > 0 && !payout &&
                view.phase != DdzPhase.Result && view.phase != DdzPhase.Call && seenCounts?.containsValue(0) != true &&
                !table.handUnsure && JjDdzScreen.handAtBottom(frame) &&
                (table.handRanks == s.lastRanks || table.handRanks == s.expectedHand)
            ) log.ending.resumed(t2)
            if (!payout && view.phase != DdzPhase.Result && view.phase != DdzPhase.Call) s.handLog?.tableShot = jpeg
            if (!table.handUnsure) {
                playedWithoutMe(s, table.handRanks)?.let { trace(s, "played_without_me cards=${it.joinToString(" ")} left=${table.hand.size}") }
                s.lastRanks = table.handRanks
            }
            val tracker = s.tracker!!
            val decisionAt = PhoneDdzTurn.clock()
            val counts = if (tracker.landlord != null && tracker.broken == null) trackerCounts() else null
            val forMe = playedForMe(s, table, view, counts)
            val recorded = recordForMe(s, forMe)
            observeFrame(s, table, view, decisionAt, counts, forMe.takeUnless { recorded })
            if (!recorded) recordForMe(s, forMe)
            if (view.phase.mine() && !s.acted) {
                s.state = if (view.phase == DdzPhase.Call) DdzSessionState.Calling else DdzSessionState.Playing
                if (decide(ctx, s, view, table, frame.width, decisionAt)) {
                    s.acted = true
                    s.opponentPlaysAtAction = DdzSide.entries.associateWith { side ->
                        table.opponentBoxes(side).map { it.rank }.filter { it != "PASS" }.sorted()
                    }
                }
            }
            waitOrSteer { delay(POLL_MS) } ?: return result(s)
        }
    }

    private suspend fun sampleDuringCardRead(ctx: ToolContext, s: Session, log: JjHandLog, empty: Boolean) {
        try {
            while (true) {
                delay(JjEndFrames.INTERVAL_MS)
                if (s.handLog !== log) return
                val probe = ctx.screen.rawFrame(JjDdzScreen.ROWS) ?: return
                log.ending.probes++
                val view = JjDdzScreen.read(probe)
                if (view.phase.mine() || view.phase == DdzPhase.AutoPlay) return
                val counts = JjDdzScreen.counts(probe)
                val now = PhoneDdzTurn.clock()
                if (log.ending.observe(probe, view, counts, now, empty, null)) {
                    if (ctx.screen.peek().packageName != JjDdzScreen.PACKAGE) return
                    ctx.screen.quickShot()?.let { log.ending.observe(probe, view, counts, now, empty, it) }
                }
                if (log.ending.samplingFinished(now)) return
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            println("JJTRACE end_sample_error hand=${log.index} ${e.message}")
        }
    }

    private fun DdzPhase.mine() = this == DdzPhase.Call || this == DdzPhase.Lead || this == DdzPhase.Follow

    /** 逐帧记牌、底牌与地主校验，供自动打法和主屏提示共用。 */
    internal fun observeFrame(
        s: Session, table: JjTable, view: JjView, decisionAt: Long, counts: Map<DdzSide, Int>?,
        observedMove: DdzTracker.ObservedMove? = null,
    ) {
        val tracker = s.tracker ?: return
        val settleExpired = view.phase.mine() && !s.acted && s.settleSince != 0L && decisionAt - s.settleSince >= SETTLE_MS
        val before = tracker.history.size
        observe(s, table, view, settleExpired, counts, observedMove)
        if (settleExpired && !tracker.ready() && tracker.history.asSequence().drop(before).any { DdzCards.UNKNOWN in it }) {
            s.settleSince = decisionAt
        }
        if (view.phase == DdzPhase.Lead || view.phase == DdzPhase.Follow || view.turn == DdzSeat.Left || view.turn == DdzSeat.Right) {
            val lord = view.redLord ?: DdzSeat.Me
            s.lordFrames = if (lord == s.lordSeen) s.lordFrames + 1 else 1
            s.lordSeen = lord
            val playing = tracker.landlord != null || view.phase == DdzPhase.Lead || view.phase == DdzPhase.Follow
            val stableFrames = if (lord == DdzSeat.Me) ME_LORD_FRAMES else LORD_FRAMES
            if (playing && s.lordFrames >= stableFrames) s.handLog?.stableLandlord = lord
        }
        if (tracker.broken != null && !s.brokenLogged) {
            s.brokenLogged = true
            trace(s, "broken trace=${tracker.trace.joinToString(" | ")}")
        }
    }

    internal fun stableLord(s: Session): DdzSeat? =
        s.lordSeen?.takeIf { s.lordFrames >= if (it == DdzSeat.Me) ME_LORD_FRAMES else LORD_FRAMES }

    private fun Session.resetTurnReads() {
        opponentTrick = null
        rocketGap = null
        countedPlay = null
        previousPlayBoxes = emptyMap()
        previousCorners = emptyMap()
        previousRawTurn = null
    }

    /** 王炸过场连手牌、底牌都收起。只留当时出牌者和两个立牌，等画面回来再核对。 */
    internal fun observeClearedTable(s: Session, table: JjTable, view: JjView, counts: Map<DdzSide, Int>?, explosion: Boolean) {
        val turn = s.previousRawTurn
        val gap = s.rocketGap
        s.resetTurnReads()
        val tracker = s.tracker ?: s.closed ?: return
        if (view.phase != DdzPhase.Other || table.topCards.isNotEmpty() || table.mine != DdzSeen.Empty ||
            DdzSide.entries.any { table.seen(it) != DdzSeen.Empty }) return
        val seat = gap?.seat ?: turn ?: tracker.nextOpponent() ?: return
        if (seat != DdzSeat.Me) s.rocketGap = RocketGap(seat, tracker.history.size, counts ?: gap?.counts, explosion || gap?.explosion == true)
    }

    internal fun observe(
        s: Session, table: JjTable, view: JjView, settleExpired: Boolean = false, counts: Map<DdzSide, Int>? = null,
        observedMove: DdzTracker.ObservedMove? = null,
    ) {
        val tracker = s.tracker!!
        if (tracker.awaitingRocketLead) {
            if (tracker.confirmRocketLead(table, view.phase)) s.acted = false
            return
        }
        val turn = view.turn
        // 左家后该轮到我。自己的旧「不出」可能还留着，右家闹钟要再亮一帧才认作跳过了我。
        val skipsMe = turn == DdzSeat.Right && tracker.nextOpponent() == DdzSeat.Left && table.mine !is DdzSeen.Cards
        val previousTurn = s.previousRawTurn
        val confirmedTurn = if (skipsMe && previousTurn != turn) null else turn
        s.previousRawTurn = turn
        val previousBoxes = s.previousPlayBoxes
        val playBoxes = DdzSide.entries.associateWith { side ->
            table.opponentBoxes(side).takeIf { boxes ->
                boxes.all { it.rank != "PASS" && it.score >= STEADY_MIN_SCORE }
            }.orEmpty()
        }
        fun repeated(side: DdzSide, ranks: List<String>): Boolean =
            listOf(previousBoxes[side].orEmpty(), playBoxes.getValue(side)).all { boxes ->
                boxes.size == ranks.size && boxes.indices.all { i ->
                    ranks[i] == boxes[i].rank || ranks[i] == boxes[i].alternateRank
                }
            }
        // 两家出得太快，可能连续看到我的按钮。只用读稳的新对手牌确认已经回到我。
        val opponentPlayedAfterMine = s.acted && view.phase == DdzPhase.Follow && DdzSide.entries.any { side ->
            val cards = table.seen(side) as? DdzSeen.Cards ?: return@any false
            val ranks = cards.ranks.sorted()
            val seat = if (side == DdzSide.Left) DdzSeat.Left else DdzSeat.Right
            ranks != s.opponentPlaysAtAction[side] && ranks != tracker.lastOpponentPlay(seat)?.sorted() &&
                repeated(side, cards.ranks) && DdzSnapshotRecovery.classify(cards.ranks) != null
        }
        if (opponentPlayedAfterMine) s.acted = false
        // 补齐旧一轮后，闹钟可能还停在上一家。等领出者的闹钟或新牌读稳，再接受后续的轮转。
        s.recoveredLeader?.let { leader ->
            val side = sideOf(leader)
            val seen = table.seen(side)
            if (turn == leader || seen is DdzSeen.Cards && seen.ranks != tracker.lastOpponentPlay(leader) && repeated(side, seen.ranks)) {
                s.recoveredLeader = null
            }
        }
        val clockTurn = confirmedTurn.takeUnless { s.recoveredLeader != null || turn == DdzSeat.Me && previousTurn != turn }
        recoverHiddenRocket(s, tracker, table, view.phase, clockTurn, counts, ::repeated)
        recoverCountedTrick(s, tracker, table, view, clockTurn == previousTurn && clockTurn != null, counts, ::repeated)
        s.previousPlayBoxes = playBoxes
        s.previousCorners = DdzSide.entries.associateWith { side -> table.opponentBoxes(side).singleOrNull()?.rank }
        recoverOpponentTrick(s, tracker, table, clockTurn, counts)
        val bottom = votedBottom(s, tracker, table, view)
        val before = tracker.history.size
        tracker.observe(
            rawTurn = confirmedTurn.takeUnless { s.recoveredLeader != null },
            read = { side -> steady(s, table, side) },
            bottom = { bottom },
            leadingWith20 = view.phase == DdzPhase.Lead && table.hand.size == 20,
            leading = view.phase == DdzPhase.Lead,
            hand = { table.handRanks.takeUnless { table.handUnsure } },
            checkOpponentDeck = true,
            repeatedOpponentPlay = ::repeated,
            opponentBoxes = { side ->
                val boxes = table.opponentBoxes(side)
                val reading = s.unsure[side]
                val steady = reading != null && reading.first == boxes.map { it.rank } &&
                    PhoneDdzTurn.clock() - reading.second >= STEADY_MS
                boxes.takeIf { (table.seen(side) is DdzSeen.Cards || steady) && repeated(side, boxes.map { it.rank }) }.orEmpty()
            },
            expireOpponentDeckRetries = settleExpired,
            opponentPlayedAfterMine = opponentPlayedAfterMine,
            jjCounts = counts.takeUnless { table.handUnsure },
            canRecordMyPass = { cards -> table.mine == DdzSeen.Pass || s.mustPass(table, cards) },
            observedMove = observedMove,
        )
        // 刚读定炸前那一家的不出，队头才轮到炸家。这一帧可能是新领出的最后一帧。
        if (s.rocketGap != null && tracker.history.size > before) {
            recoverHiddenRocket(s, tracker, table, view.phase, clockTurn, counts, ::repeated)
        }
    }

    /** 叫分时记录尚未翻掉的旧底牌，看到地主信号和新的一组后才投票。 */
    private fun votedBottom(s: Session, tracker: DdzTracker, table: JjTable, view: JjView): List<String>? {
        if (view.phase == DdzPhase.Call) {
            s.bottomVotes.forEach { it.clear() }
            s.bottomCenters = emptyList()
            if (table.topCards.isEmpty()) {
                // 连续空顶栏表示旧底牌已清。新牌允许恰好和上一手相同。
                if (++s.emptyBottomInCall >= 2) s.staleBottom = null
            } else {
                s.emptyBottomInCall = 0
                if (!s.bid) table.bottom?.let { s.staleBottom = BottomRow(table.bottomCenters, it) }
            }
            return null
        }
        s.emptyBottomInCall = 0
        if (tracker.landlord == null && view.redLord == null && table.hand.size != 20) return null
        if (tracker.bottom?.size == 3) return null

        s.staleBottom?.let { stale ->
            val slots = table.bottomSlots(stale.centers)
            // 残留可能只读到其中几张。位置和可靠点数都兼容旧牌时整行不计票。
            if (slots.sumOf { it.size } == table.topCards.size &&
                bottomReads(slots).withIndex().all { (i, rank) -> rank == null || rank == stale.ranks[i] }
            ) return null
        }
        if (table.bottomCenters.isNotEmpty()) s.bottomCenters = table.bottomCenters
        val reads = table.bottom ?: bottomReads(table.bottomSlots(s.bottomCenters))
        for ((slot, rank) in reads.withIndex()) {
            if (rank != null) s.bottomVotes[slot].merge(rank, 1, Int::plus)
        }
        return s.bottomVotes.map { votes ->
            val ranked = votes.entries.sortedByDescending { it.value }
            val winner = ranked.firstOrNull() ?: return null
            val runnerUp = ranked.getOrNull(1)?.value ?: 0
            if (winner.value - runnerUp < BOTTOM_VOTE_GAP) return null
            winner.key
        }
    }

    private fun bottomReads(slots: List<List<JjCard>>): List<String?> = slots.map { boxes ->
        val ranked = boxes.sortedByDescending { it.score }.distinctBy { it.rank }
        val best = ranked.firstOrNull() ?: return@map null
        val runnerUp = ranked.getOrNull(1)?.score ?: 0.0
        best.rank.takeIf { best.score >= BOTTOM_MIN_SCORE && best.score - runnerUp >= BOTTOM_SCORE_GAP }
    }

    /** 动画后同一家重新领出。两次立牌之间只少了读稳的新牌，另外两家的张数没动。 */
    private fun recoverHiddenRocket(
        s: Session, tracker: DdzTracker, table: JjTable, phase: DdzPhase, turn: DdzSeat?,
        counts: Map<DdzSide, Int>?, repeated: (DdzSide, List<String>) -> Boolean,
    ) {
        val gap = s.rocketGap ?: return
        val side = sideOf(gap.seat)
        val other = if (side == DdzSide.Left) DdzSide.Right else DdzSide.Left
        fun skipped(seen: DdzSeen) = seen == DdzSeen.Empty || seen == DdzSeen.Pass
        // 炸前那一家的不出可能刚读定。其余新增历史都意味着这条过场线索已过期。
        val added = tracker.history.size - gap.historySize
        val priorPass = added == 1 && tracker.confirmedSeats.last() == gap.seat.next.next && tracker.history.last().isEmpty()
        if (!gap.explosion || !skipped(table.mine) || !skipped(table.seen(other)) ||
            phase !in listOf(DdzPhase.Other, DdzPhase.Follow) || tracker.broken != null ||
            (added != 0 && !priorPass)) {
            s.rocketGap = null
            return
        }
        val lead = (table.seen(side) as? DdzSeen.Cards)?.ranks ?: return
        if (table.handUnsure || turn == null || turn == gap.seat || !repeated(side, lead) || counts == null) return
        val during = gap.counts
        if (during != null && (counts[other] != during[other] || counts[side] != during.getValue(side) - lead.size)) return
        if (tracker.recordHiddenRocket(gap.seat, counts, lead, table.handRanks)) {
            s.rocketGap = null
            s.opponentTrick = null
        }
    }

    /** 用立牌核对短暂亮出的牌。我的手牌确定要不起时，清桌后回到出牌者的闹钟也能确认这一轮。 */
    private fun recoverCountedTrick(
        s: Session, tracker: DdzTracker, table: JjTable, view: JjView, steadyClock: Boolean, counts: Map<DdzSide, Int>?,
        repeated: (DdzSide, List<String>) -> Boolean,
    ) {
        val previous = s.countedPlay
        s.countedPlay = null
        if (tracker.broken != null || table.handUnsure || view.phase !in listOf(DdzPhase.Other, DdzPhase.Follow)) return
        val hand = table.handRanks
        val saved = previous?.takeIf { it.historySize == tracker.history.size && it.hand == hand }
        val seat = saved?.seat ?: tracker.nextOpponent(includeWaiting = true) ?: return
        val side = sideOf(seat)
        val other = if (seat == DdzSeat.Left) DdzSeat.Right else DdzSeat.Left
        val shown = (table.seen(side) as? DdzSeen.Cards)?.ranks
        val otherSeen = table.seen(sideOf(other))
        if (otherSeen is DdzSeen.Cards && otherSeen.ranks != tracker.lastOpponentPlay(other)) return
        val play = saved ?: run {
            if (shown == null || counts == null || shown == tracker.lastOpponentPlay(seat) ||
                !tracker.countsMatchPlay(seat, shown.size, counts) || !tracker.jjOpponentPlayIsLegal(seat, shown)) return
            // 对子特效先露一个牌角(可能很糊)，下一帧才露全。两帧点数相同，本帧两张都看清，且两个立牌已核对。
            val pair = shown.size == 2 && shown[0] == shown[1] && s.previousCorners[side] == shown[0]
            if (!repeated(side, shown) && !pair && !(shown.size == 1 && tracker.onlyPossibleSingle(shown.single(), hand))) return
            CountedPlay(seat, tracker.history.size, shown, hand)
        }
        if (shown == play.cards && otherSeen == DdzSeen.Pass) play.sawOtherPass = true
        if (play.sawOtherPass && steadyClock && view.turn == seat && table.mine == DdzSeen.Empty &&
            table.seen(side) == DdzSeen.Empty && otherSeen in listOf(DdzSeen.Pass, DdzSeen.Empty) &&
            counts != null && tracker.countsMatchPlay(seat, play.cards.size, counts) && s.mustPass(table, play.cards) &&
            tracker.recordOpponentPlayAndPasses(seat, play.cards, hand, play.historySize)) {
            s.opponentTrick = null
            return
        }
        if (shown != null && shown != play.cards) {
            // 我要不起时,「不出」可能还没亮出来,新的一轮就领出了
            val passed = play.sawPasses || play.sawOtherPass && s.mustPass(table, play.cards)
            if (!passed || table.mine !in listOf(DdzSeen.Empty, DdzSeen.Pass) ||
                otherSeen !in listOf(DdzSeen.Empty, DdzSeen.Pass)) return
            if (counts != null && view.turn != null && view.turn != seat && repeated(side, shown) &&
                tracker.recordTrickAndNewLead(seat, play.cards, counts, shown, hand)) {
                s.opponentTrick = null
                return
            }
        } else if (table.mine == DdzSeen.Pass && otherSeen == DdzSeen.Pass) {
            play.sawPasses = true
        }
        s.countedPlay = play
    }

    /** 快速清桌时保留已经连续读到的出牌，等新出现的两个「不出」或完整走过一圈的闹钟确认。 */
    private fun recoverOpponentTrick(
        s: Session, tracker: DdzTracker, table: JjTable, turn: DdzSeat?, counts: Map<DdzSide, Int>?,
    ) {
        val previous = s.opponentTrick
        s.opponentTrick = null
        if (table.handUnsure || tracker.broken != null) return
        val seat = previous?.seat ?: tracker.nextOpponent() ?: return
        val side = sideOf(seat)
        val boxes = s.previousPlayBoxes.getValue(side)
        val ranks = boxes.takeIf { it.isNotEmpty() }?.let { opponentRanks(s, table, side, it) }
        val cleared = table.seen(side) == DdzSeen.Empty
        val now = PhoneDdzTurn.clock()
        val trick = when {
            previous != null && previous.cardFrames >= TRICK_PLAY_FRAMES &&
                (cleared || previous.clearedAt != null && previous.clockSteps == 2 && turn == seat) &&
                now - (previous.clearedAt ?: now) <= STEADY_MS -> previous
            previous != null && previous.clearedAt == null && ranks == previous.cards -> previous
            ranks != null && tracker.nextOpponent() == seat && ranks != tracker.lastOpponentPlay(seat) &&
                (turn == null || turn == seat || turn == seat.next) -> OpponentTrick(seat, tracker.history.size, ranks)
            else -> return
        }
        if (cleared) trick.clearedAt = trick.clearedAt ?: now
        if (ranks == trick.cards && trick.clearedAt == null) trick.cardFrames++

        val other = if (seat == DdzSeat.Left) DdzSeat.Right else DdzSeat.Left
        when (val otherSeen = table.seen(sideOf(other))) {
            DdzSeen.Unsure -> return
            DdzSeen.Pass -> if (trick.sawOtherBeforePass) trick.otherPassed = true
            else -> {
                // 只放过本轮仍摆着的旧牌。前轮出过同点数，本轮仍可能用另一张压上。
                if (otherSeen is DdzSeen.Cards) {
                    val otherRanks = (steady(s, table, sideOf(other)) as? DdzSeen.Cards)?.ranks ?: return
                    if (!tracker.samePlayAgain(other, otherRanks)) return
                }
                trick.sawOtherBeforePass = true
            }
        }
        if (table.mine == DdzSeen.Pass) {
            if (trick.sawMeBeforePass) trick.mePassed = true
        } else {
            trick.sawMeBeforePass = true
        }
        val clockReturned = turn == seat && trick.clockSteps == 2 && trick.clearedAt != null &&
            (trick.mePassed || s.mustPass(table, trick.cards))
        if (trick.clockSteps >= 0) {
            when (turn) {
                seat.next -> trick.clockSteps = if (trick.clockSteps <= 1) 1 else -1
                seat.next.next -> trick.clockSteps = if (trick.clockSteps >= 1) 2 else -1
                seat -> if (trick.clockSteps != 0) trick.clockSteps = -1
                else -> Unit
            }
        }
        // 缺闹钟时只认确定要不起的自动过牌，避免把能压牌的回合当成已经跳过。
        val bothPassed = trick.otherPassed && trick.mePassed && s.mustPass(table, trick.cards)
        // 下一家的牌可能还在飞，但立牌已少，闹钟回到原出牌者时不能补成过牌。
        val otherCount = counts?.get(sideOf(other))
        val otherPlayed = otherCount != null && otherCount < tracker.remainingBeforePlay(other)
        if (trick.cardFrames >= TRICK_PLAY_FRAMES && (clockReturned || bothPassed) && !otherPlayed &&
            tracker.recordOpponentPlayAndPasses(seat, trick.cards, table.handRanks, trick.historySize)
        ) {
            if (turn != seat) s.recoveredLeader = seat
            return
        }
        s.opponentTrick = trick
    }

    private fun Session.mustPass(table: JjTable, cards: List<String>): Boolean {
        if (table.handUnsure || table.hand.isEmpty() || table.hand.size != tracker?.remainingBeforePlay(DdzSeat.Me)) return false
        if (expectedHand?.let { it.sorted() != table.handRanks.sorted() } == true) return false
        return DdzSnapshotRecovery.classify(cards) != null && JjCards.smallestOvercall(table, cards) == null
    }

    /** 看到新发的 17 张从头记;轮到我出牌时才第一次看到手牌(张数不对)是中途进来的,这一手只按规则打完。 */
    internal fun newHand(s: Session, table: JjTable) {
        val previousBottom = (s.tracker ?: s.closed)?.bottom
        if (previousBottom?.size == 3 && s.bottomCenters.size == 3) {
            s.staleBottom = BottomRow(s.bottomCenters, previousBottom)
        }
        if (s.closed != null || s.tracker != null) {
            val end = when {
                s.tracker != null && s.tracker?.landlord == null && s.bid && s.handLog?.stableLandlord == null -> "redeal"
                else -> "new_hand"
            }
            s.finishLog(end)
        }
        if (s.handLog == null) s.startLog()
        s.tracker = DdzTracker(DdzSettlingPolicy.HUMAN) { reason ->
            s.handLog?.breaks?.merge(reason.take(120), 1, Int::plus)
            s.dump(reason)
        }
        s.bottomVotes.forEach { it.clear() }
        s.bottomCenters = emptyList()
        s.emptyBottomInCall = 0
        s.recoveredLeader = null
        s.resetTurnReads()
        s.brokenLogged = false
        s.lordSeen = null
        s.lordFrames = 0
        s.expectedHand = null
        s.unplayed = null
        s.bid = false
        s.bidHand = null
        s.settleSince = 0
        if (table.hand.size != HAND_SIZE) s.tracker!!.fail(DdzSessionReason.JOINED_MID_GAME)
    }

    /** 这一个决定做完(点过了)为 true;还要再等几帧(别家的牌没读稳、手牌认不准)为 false。 */
    private suspend fun decide(ctx: ToolContext, s: Session, view: JjView, table: JjTable, width: Int, decisionAt: Long): Boolean {
        val tracker = s.tracker ?: return false
        if (view.phase == DdzPhase.Call) {
            // 都不叫重新发牌(真机 10:02):手一直没空,还当已经叫过,叫分超时进了托管
            if (s.bid && !table.handUnsure && table.hand.size == HAND_SIZE && table.handRanks.sorted() != s.bidHand) {
                trace(s, "redeal")
                newHand(s, table)
            }
            if (s.bid) return false
            val buttons = view.buttons.map { JjBidButton(JjDdzScreen.callLevel(it, width), it.color != JjColor.Gray) }
            s.handLog?.bid = JjBid(null, null, null, buttons)
            if (table.handUnsure || table.hand.size != HAND_SIZE) return false
            val advice = PhoneDdzTurn.adviseBid(s.advisor, table.handRanks)
            s.handLog?.advisorReply(advice != null)
            val level = advice?.level ?: ConservativeDdzPolicy.callLevel(table.handRanks)
            // 按位置认几分(漏认一个按钮时按序号会错位:2026-11-21 想叫 3 分点成了不叫);想叫的分不能叫(灰的)就不叫
            val button = view.buttons.firstOrNull { level > 0 && JjDdzScreen.callLevel(it, width) == level && it.color == JjColor.Yellow }
                ?: view.buttons[0]
            trace(s, "call level=$level x=${button.x} buttons=${view.buttons.map { "${JjDdzScreen.callLevel(it, width)}${it.color.name.first()}" }}")
            val tapped = tap(ctx, s, button.x, JjDdzScreen.TAP_Y)
            s.handLog?.bid = JjBid(JjDdzScreen.callLevel(button, width).takeIf { tapped }, level,
                if (advice == null) "fallback" else "advisor", buttons)
            s.bid = true
            s.bidHand = table.handRanks.sorted()
            return true
        }
        // 没点成的那一手还没弄清出了什么,又轮到我跟牌:中间可能漏了整整一轮
        s.unplayed?.let { (_, since) ->
            if (DdzSeat.Me in tracker.confirmedSeats.drop(since)) s.unplayed = null
            else if (view.phase == DdzPhase.Follow) tracker.fail(DdzSessionReason.REJECTED_ACTION)
        }
        if (view.onlyPass) {
            // 别家的牌还没读稳就记「我不出」,记牌会以为还没轮到我而断掉(真机第二手:not_my_turn);先等一会儿
            if (tracker.broken == null && !tracker.ready() && !settling(s, decisionAt)) return false
            s.settleSince = 0
            trace(s, "only_pass ready=${tracker.ready()}")
            think()
            tap(ctx, s, view.buttons[0].x, JjDdzScreen.TAP_Y)
            if (tracker.ready()) tracker.mine(emptyList())
            return true
        }
        if (tracker.broken == null && (!tracker.ready() || table.handUnsure)) {
            if (!settling(s, decisionAt)) return false
            tracker.fail(if (table.handUnsure) DdzSessionReason.UNREADABLE_HAND else "history_not_ready")
        }
        s.settleSince = 0
        val hand = table.handRanks
        if (tracker.broken == null && s.expectedHand?.sorted()?.let { it != hand.sorted() } == true) tracker.fail(DdzSessionReason.HAND_DRIFT)
        // 记牌认的地主和衣服对不上(真机 19:02:两家几乎同时亮出长顺子,认成了先出的是左家,一直在压队友):不能再问 DouZero
        // 「我是地主」是推出来的(左右都没红衣):特效挡住人物时也会这样,要看得更久
        val lord = stableLord(s)
        if (tracker.broken == null && lord != null && tracker.landlord != null && tracker.landlord != lord) {
            trace(s, "landlord_mismatch tracker=${tracker.landlord} costume=$lord")
            tracker.fail("landlord_mismatch")
        }
        if (tracker.broken == null) tracker.checkJjDecision(hand, leading = view.phase == DdzPhase.Lead)
        val asked = PhoneDdzTurn.clock()
        val play = if (tracker.broken == null) askDouZero(s, tracker, hand) else null
        trace(s, "${view.phase} hand=${hand.joinToString(" ")} history=${tracker.history.joinToString("/") { it.joinToString(" ") }} seat=${runCatching { tracker.seat() }.getOrNull()} play=$play")
        if (play == null) return byRules(ctx, s, view, table)
        // DouZero 自己想了够久(现场模拟最多 2.5 秒)就不再另外等,倒计时只有 15 秒
        if (PhoneDdzTurn.clock() - asked < THOUGHT_MS) think()
        if (play.isEmpty()) {
            if (view.phase != DdzPhase.Follow) {
                tracker.fail(DdzSessionReason.INVALID_ADVISOR_PLAY)
                return byRules(ctx, s, view, table)
            }
            tap(ctx, s, view.buttons[0].x, JjDdzScreen.TAP_Y)
            tracker.mine(emptyList())
            return true
        }
        val want = PhoneDdzTurn.pick(hand, play)
        val playX = want?.let { select(ctx, s, it, table) }
        if (playX == null) {
            s.handLog?.failure("select_failed")
            trace(s, "select_failed want=$want")
            s.unplayed = hand to tracker.history.size
            s.expectedHand = hand
            return byRules(ctx, s, view, table, rejectedPlay = play)
        }
        if (!tap(ctx, s, playX, JjDdzScreen.TAP_Y)) {
            tracker.fail(DdzSessionReason.REJECTED_ACTION)
            return false
        }
        val remaining = hand.toMutableList().apply { play.forEach { remove(it) } }
        tracker.mine(play, jjHandAfterPlay = remaining)
        s.expectedHand = remaining
        return true
    }

    /** 轮到我时别家的牌还没读稳:最多等 [SETTLE_MS];等够了为 true。 */
    private fun settling(s: Session, now: Long): Boolean {
        if (s.settleSince == 0L) s.settleSince = now
        return now - s.settleSince >= SETTLE_MS
    }

    internal suspend fun byRules(
        ctx: ToolContext, s: Session, view: JjView, table: JjTable, rejectedPlay: List<String>? = null,
    ): Boolean {
        think()
        if (view.phase == DdzPhase.Follow) {
            val play = opposingPlay(s, table)?.let { JjCards.smallestOvercall(table, it) }
                // 同一回合刚选失败的牌，别再花一轮时间重试。
                ?.takeUnless { it.sorted() == rejectedPlay?.sorted() }
            val want = play?.let { target(table, it) }
            val x = want?.let { select(ctx, s, it, table) }
            if (want != null && x == null) s.handLog?.failure("select_failed")
            trace(s, "rules_follow play=$play playable=${x != null}")
            if (x != null) {
                if (tap(ctx, s, x, JjDdzScreen.TAP_Y)) {
                    s.handLog?.failure("rules_fallback")
                    s.expectedHand = table.handRanks.filterIndexed { i, _ -> i !in want }
                }
                return true
            }
            if (tap(ctx, s, view.buttons[0].x, JjDdzScreen.TAP_Y)) s.handLog?.failure("rules_fallback")
            return true
        }
        // 先出:有对子或三张先出最小的那组,没有才出最小的单张。记牌断了不知道别家剩几张,
        // 单张最容易被只剩一张的人接走(真机 15:13 地主剩一张,先出了单张 3)。炸弹不拆
        val want = smallestGroup(table) ?: setOf(table.hand.lastIndex)
        val x = select(ctx, s, want, table)
        trace(s, "rules_lead want=${want.map { table.hand[it].rank }} playable=${x != null}")
        if (x == null) {
            s.handLog?.failure("select_failed")
            return false
        }
        if (tap(ctx, s, x, JjDdzScreen.TAP_Y)) {
            s.handLog?.failure("rules_fallback")
            s.expectedHand = table.handRanks.filterIndexed { i, _ -> i !in want }
        }
        return true
    }

    /**
     * 别家出的牌认不准([JjCards.SURE] 以下)时,连着 [STEADY_MS] 点数都一样就当认准。
     * 真机 15:30:地主出小王,认牌一直只有 0.73–0.80,等了 4 秒记牌断掉,手里有大王也一路不出。
     */
    internal fun steady(s: Session, table: JjTable, side: DdzSide): DdzSeen {
        val seen = table.seen(side)
        val found = table.opponentBoxes(side)
        if (found.isEmpty() || found.any { it.rank == "PASS" }) {
            s.unsure.remove(side)
            return seen
        }
        val ranks = if (found.any { it.score < STEADY_MIN_SCORE }) {
            uniqueWeakRank(s, table, side, found) ?: run {
                s.unsure.remove(side)
                return seen
            }
        } else opponentRanks(s, table, side, found)
        if (seen != DdzSeen.Unsure) {
            s.unsure.remove(side)
            return ranks?.let { DdzSeen.Cards(it) } ?: DdzSeen.Unsure
        }
        // 超张读数还不能交给 tracker。即使找不到备选，也先记下它是否持续读稳。
        val observedRanks = ranks ?: found.map { it.rank }
        val now = PhoneDdzTurn.clock()
        val first = s.unsure[side]
        if (first == null || first.first != observedRanks) {
            s.unsure[side] = observedRanks to now
            return seen
        }
        if (ranks == null || now - first.second < STEADY_MS) return seen
        trace(s, "steady $side ${ranks.joinToString(" ")} scores=${found.map { "%.2f".format(it.score) }}")
        return DdzSeen.Cards(ranks)
    }

    /** 只有一个低分牌角，且用整副牌排除后只剩一个实测点数。仍需经过 steady 计时。 */
    private fun uniqueWeakRank(s: Session, table: JjTable, side: DdzSide, boxes: List<JjCard>): List<String>? {
        val tracker = s.tracker ?: return null
        if (table.handUnsure || table.hand.isEmpty()) return null
        val at = boxes.indices.singleOrNull { boxes[it].score < JjCards.SURE } ?: return null
        val weak = boxes[at]
        if (weak.alternateRanks.isEmpty()) return null
        val fixed = boxes.filterIndexed { i, _ -> i != at }.map { it.rank }
        val left = DdzCards.copiesLeft(tracker.history.flatten() + table.handRanks)
        val counts = fixed.groupingBy { it }.eachCount()
        if (counts.any { (rank, n) -> n > left.getOrDefault(rank, 0) }) return null
        val rank = (weak.alternateRanks + weak.rank).singleOrNull {
            left.getOrDefault(it, 0) > counts.getOrDefault(it, 0)
        } ?: return null
        val seat = if (side == DdzSide.Left) DdzSeat.Left else DdzSeat.Right
        return boxes.mapIndexed { i, box -> if (i == at) rank else box.rank }
            .takeIf { tracker.jjOpponentPlayIsLegal(seat, it) }
    }

    /** 首选点数不合牌规或超张时，只试同一位置实际读到的备选点数。 */
    private fun opponentRanks(s: Session, table: JjTable, side: DdzSide, found: List<JjCard>): List<String>? {
        val primary = found.map { it.rank }
        val seat = if (side == DdzSide.Left) DdzSeat.Left else DdzSeat.Right
        val tracker = s.tracker
        tracker?.maskedOpponentPlay(seat, primary)?.let { return it }
        val previous = tracker?.lastOpponentPlay(seat)
        if (primary == previous) return primary
        val hand = if (table.handUnsure) emptyList() else table.handRanks
        val left = DdzCards.copiesLeft(tracker?.history.orEmpty().flatten() + hand)
        fun fits(ranks: List<String>) =
            ranks.groupingBy { it }.eachCount().all { (rank, n) -> n <= left.getOrDefault(rank, 0) }
        fun legal(ranks: List<String>) = tracker?.jjOpponentPlayIsLegal(seat, ranks) ?: true

        val primaryFits = fits(primary)
        val alternatives = found.indices.filter { found[it].alternateRank != null }.sortedBy { found[it].score }
        if (primaryFits && (alternatives.isEmpty() || legal(primary))) return primary
        if (previous?.size == found.size && found.indices.all { previous[it] == found[it].rank || previous[it] == found[it].alternateRank }) {
            return previous
        }

        val ranks = primary.toMutableList()
        fun replace(from: Int): List<String>? {
            for (i in from until alternatives.size) {
                val index = alternatives[i]
                ranks[index] = checkNotNull(found[index].alternateRank)
                if (fits(ranks) && legal(ranks)) return ranks.toList()
                replace(i + 1)?.let { return it }
                ranks[index] = primary[index]
            }
            return null
        }
        return replace(0) ?: primary.takeIf { primaryFits }
    }

    /**
     * 记牌断了、轮到我跟牌:只考虑对手的牌。
     * 最后出牌的是左家(他之后就轮到我);左家不出才看右家。地主按人物的红衣服认(不靠记牌),认不出就不压。
     */
    internal fun opposingPlay(s: Session, table: JjTable): List<String>? {
        val lord = s.lordSeen?.takeIf { s.lordFrames >= if (it == DdzSeat.Me) ME_LORD_FRAMES else LORD_FRAMES } ?: return null
        val owner = when {
            table.left is DdzSeen.Cards -> DdzSeat.Left
            table.left == DdzSeen.Pass && table.right is DdzSeen.Cards -> DdzSeat.Right
            else -> return null
        }
        if (lord != DdzSeat.Me && owner != lord) return null
        return (table.seen(sideOf(owner)) as DdzSeen.Cards).ranks
    }

    /**
     * 手牌少了几张、却不是工具刚出的那手(和 [Session.expectedHand] 对不上):是游戏替我出的(托管、终局自动出完)。
     * 只给能组成一手合法牌的差额打日志。16:50:12 结算浮层盖住了 16 张手牌,被误当成代打。
     */
    internal fun playedWithoutMe(s: Session, hand: List<String>): List<String>? {
        val before = s.lastRanks ?: return null
        if (hand.size >= before.size || hand.sorted() == s.expectedHand?.sorted()) return null
        val removed = before.toMutableList()
        for (r in hand) if (!removed.remove(r)) return null
        if (removed.groupingBy { it }.eachCount().any { (rank, n) -> n > DdzCards.copies(rank) }) return null
        return removed.takeIf { DdzSnapshotRecovery.classify(it) != null }
    }

    /**
     * 要出的牌没点成之后,这一手实际出了什么:按规则出的、点的「不出」,或者超时后游戏替我出的。
     * 真机 2026-12-28 14:18:28:K K 只点起来一张,托管替我出了 K K;以前记牌就此断掉,剩下的都按简单规则打。
     * 托管时不记牌,可能一连替我出了几手。所以只认刚过了我这一手的画面:闹钟在别家,两个立牌都和已记的历史对得上,
     * 桌上我出的牌就是手里少掉的。别的情况为 null,宁可这一局按规则打完,也不拿缺了几手的历史去问。
     */
    private fun playedForMe(s: Session, table: JjTable, view: JjView, counts: Map<DdzSide, Int>?): DdzTracker.ObservedMove? {
        val (before, since) = s.unplayed ?: return null
        val tracker = s.tracker ?: return null
        if (table.handUnsure || view.turn != DdzSeat.Left && view.turn != DdzSeat.Right) return null
        if (listOf(DdzSeat.Left, DdzSeat.Right).any { counts?.get(sideOf(it)) != tracker.remainingBeforePlay(it) }) return null
        val left = table.handRanks.toMutableList()
        val cards = before.filterNot { left.remove(it) }
        if (left.isNotEmpty()) return null
        val seen = when (val mine = table.mine) {
            DdzSeen.Pass -> cards.isEmpty()
            is DdzSeen.Cards -> cards.isNotEmpty() && mine.ranks.sorted() == cards.sorted()
            else -> false
        }
        return DdzTracker.ObservedMove(cards, table.handRanks, since).takeIf { seen }
    }

    /** 记下 [move] 为 true;没有要记的,或者前一家还没读稳,为 false。 */
    private fun recordForMe(s: Session, move: DdzTracker.ObservedMove?): Boolean {
        if (move == null || s.tracker?.recordMine(move) != true) return false
        trace(s, "recorded_for_me cards=${move.cards.joinToString(" ")} left=${move.hand.size}")
        s.unplayed = null
        s.expectedHand = move.hand
        return true
    }

    /** 手里最小的一组对子或三张(序号);没有为 null。手牌从大到小排,从右往左找。 */
    internal fun smallestGroup(table: JjTable): Set<Int>? {
        val count = table.handRanks.groupingBy { it }.eachCount()
        val rank = table.handRanks.asReversed().firstOrNull { (count[it] ?: 0) in 2..3 } ?: return null
        return table.hand.indices.filterTo(LinkedHashSet()) { table.hand[it].rank == rank }
    }

    /**
     * 把要出的几张点起来、别的放下。等抬牌动画停了再认一遍核对，连续两轮没进展就停。
     * 只有两帧都读到正好选中目标牌，且「出牌」是绿的，才返回按钮位置。
     * 2026-11-21 真机:点完 120ms 就认,牌还在半空,当成没抬又点一下,把抬起的按了回去(「来回一下」);
     * 游戏还会把同点数的几张一起抬起来(点一张 7,四张 7 都起来),多起来的要放下。
     */
    internal suspend fun select(ctx: ToolContext, s: Session, wanted: Set<Int>, table: JjTable): Int? {
        val ranks = wanted.map { table.hand[it].rank }
        val hand = table.handRanks
        var confirmed = settled(ctx, s, hand) ?: return null
        var current = confirmed.table
        var want = target(current, ranks) ?: return null
        val quad = ranks.groupingBy { it }.eachCount().entries.singleOrNull { it.value == 4 }?.key
        var triedQuad = false
        var stalledRounds = 0
        // 读不到自己的剩余秒数，用轮数兜底：按每轮抬一张计，另留一轮放提示牌和两轮重试。
        var roundsLeft = wanted.size + SELECT_EXTRA_ROUNDS
        while (current.lifted != want) {
            if (roundsLeft-- == 0) return null
            // 先把多抬的(游戏自己提示抬起的牌)放下、读稳了再抬要的:一边放一边抬,游戏会退回只剩提示牌(真机 20:04、20:07)
            val drop = current.lifted - want
            val missing = want - current.lifted
            // JJ 点一张可能直接选中炸弹，并放下带牌。先点一次核对；若只抬了一张，补齐四张再点带牌。
            val batch = if (drop.isNotEmpty()) drop.sorted() else {
                val (bomb, wings) = missing.partition { hand[it] == quad }
                if (bomb.isNotEmpty() && !triedQuad) {
                    triedQuad = true
                    bomb.take(1)
                } else bomb + wings
            }
            for ((offset, i) in batch.withIndex()) {
                // pressAt 等松手。最后一张由 settled 在首次截屏前等动画。
                if (offset > 0) delay(LIFT_MS)
                tap(ctx, s, JjCards.tapX(current, i), JjCards.HAND_TAP_Y)
            }
            val before = current.lifted
            confirmed = settled(ctx, s, hand) ?: return null
            current = confirmed.table
            println("JJTRACE select ${if (drop.isEmpty()) "lift" else "drop"} $batch lifted $before -> ${current.lifted} want $want")
            // 同点数的牌可以互换。每次读稳后重新匹配，优先保留点数对的抬牌。
            want = target(current, ranks) ?: return null
            val fewerWrong = current.lifted.count { it !in want } < drop.size
            val moreRight = want.count { it !in current.lifted } < missing.size
            if (fewerWrong || moreRight) stalledRounds = 0
            else if (++stalledRounds >= SELECT_STALLED_ROUNDS) return null
        }
        return confirmed.playX ?: playable(ctx, s, hand, ranks)
    }

    /** 要抬起哪几张才是 [ranks]:抬着的点数对的先留着,不够的从左往右补;手里凑不齐为 null。 */
    private fun target(table: JjTable, ranks: List<String>): Set<Int>? {
        val need = ranks.groupingBy { it }.eachCount().toMutableMap()
        val out = LinkedHashSet<Int>()
        fun take(i: Int) {
            val r = table.hand[i].rank
            if ((need[r] ?: 0) > 0) { need[r] = need.getValue(r) - 1; out += i }
        }
        table.lifted.sorted().forEach(::take)
        table.hand.indices.filter { it !in out }.forEach(::take)
        return out.takeIf { need.values.all { it == 0 } }
    }

    private data class ConfirmedSelection(val table: JjTable, val playX: Int?)

    /** 手牌对得上、连续两次抬起的牌一样才算读稳。 */
    private suspend fun settled(ctx: ToolContext, s: Session, hand: List<String>): ConfirmedSelection? {
        var lastLifted: Set<Int>? = null
        repeat(SETTLE_READS) {
            delay(LIFT_MS)
            val jpeg = ctx.screen.quickShot() ?: return null
            val cards = readCards(s, jpeg) ?: return null
            val frame = ctx.screen.rawFrame(JjDdzScreen.ROWS) ?: return null
            val now = JjCards.table(cards, frame.width)
            val lifted = now.lifted.takeIf { !now.handUnsure && now.handRanks == hand }
            if (lifted != null && lifted == lastLifted) return ConfirmedSelection(now, greenPlayX(frame))
            lastLifted = lifted
        }
        return null
    }

    private fun greenPlayX(frame: RawFrame): Int? = JjDdzScreen.read(frame).buttons
        .takeIf { it.size == 3 }?.get(2)?.takeIf { it.color == JjColor.Green }?.x

    /** 等「出牌」变绿。等待期间选牌可能变了，变绿后重新读稳再核对。 */
    private suspend fun playable(ctx: ToolContext, s: Session, hand: List<String>, ranks: List<String>): Int? {
        repeat(PLAYABLE_READS) {
            if (ctx.screen.rawFrame(JjDdzScreen.ROWS)?.let(::greenPlayX) != null) {
                val confirmed = settled(ctx, s, hand) ?: return null
                val table = confirmed.table
                return confirmed.playX.takeIf { table.lifted == target(table, ranks) }
            }
            delay(POLL_MS)
        }
        return null
    }

    internal fun adviceBody(tracker: DdzTracker, hand: List<String>): String = buildJsonObject {
        put("seat", tracker.seat())
        put("hand", JsonArray(hand.map(::JsonPrimitive)))
        put("bottom", JsonArray(tracker.jjAdvisoryBottom(hand).map(::JsonPrimitive)))
        put("history", JsonArray(tracker.history.map { m -> JsonArray(m.map(::JsonPrimitive)) }))
    }.toString()

    private suspend fun askDouZero(s: Session, tracker: DdzTracker, hand: List<String>): List<String>? {
        val reply = PhoneDdzTurn.advise(s.advisor, adviceBody(tracker, hand))
            .also { s.handLog?.advisorReply(it != null) }
            ?.let { runCatching { kotlinx.serialization.json.Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        if (reply == null) {
            tracker.fail(DdzSessionReason.SERVICE_UNAVAILABLE)
            return null
        }
        (reply["error"] as? JsonPrimitive)?.contentOrNull?.let { tracker.fail("douzero_$it"); return null }
        return (reply["play"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?: null.also { tracker.fail("douzero_bad_reply") }
    }

    /** JJ 的牌局是 Unity,在 Mika 的屏上帧率低:按住 [HOLD_MS] 再抬,50ms 的点按会漏(2026-11-21 19:13 点牌全没反应)。 */
    private suspend fun tap(ctx: ToolContext, s: Session, x: Int, y: Int): Boolean =
        ctx.screen.pressAt(x, y, HOLD_MS).also {
            if (!it) {
                s.handLog?.failure("tap_failed")
                println("JJTRACE tap_failed x=$x y=$y")
            }
        }

    private fun pause(s: Session, reason: String): ToolExecution {
        // 停下也打一行:电脑上看 logcat 的监视才知道工具交还了模型
        trace(s, "pause reason=$reason hands=${s.handsPlayed}")
        s.state = DdzSessionState.Paused
        s.reason = reason
        return result(s)
    }

    private fun result(s: Session) = ToolExecution(buildJsonObject {
        put("ok", s.state != DdzSessionState.Paused)
        put("game", "jj")
        put("mode", DdzMode.Human.wire)
        put("state", s.state.wire)
        s.reason?.let { put("reason", it) }
        put("phase", s.lastPhase.name.lowercase())
        put("handCount", s.handCount)
        put("handsPlayed", s.handsPlayed)
        s.tracker?.broken?.let { put("douzeroOff", it) }
    })

    private fun refused(error: String) = ToolExecution(buildJsonObject {
        put("ok", false)
        put("game", "jj")
        put("error", error)
    })
}
