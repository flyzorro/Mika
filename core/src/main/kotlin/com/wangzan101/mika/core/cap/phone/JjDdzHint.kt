package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.run.waitOrSteer
import com.wangzan101.mika.core.screen.user.MainScreenPort
import com.wangzan101.mika.core.tool.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** 看用户主屏的 JJ 斗地主；只显示建议，不操作画面。 */
internal object JjDdzHint : PhoneTool {
    override val verb = Verb.PhoneGame
    override val risk = Risk.Read
    override val entry = Entry.Alone
    override val def = ToolDef("phone_ddz_hint", Prompts.tool("phone_ddz_hint"), mapOf(
        "advisor" to buildJsonObject { put("type", "string"); put("description", "DouZero service URL on the Mac.") },
    ))
    internal var detect: suspend (String, ByteArray) -> List<JjCard>? = JjCards::detect
    internal var bid: suspend (String, List<String>) -> PhoneDdzTurn.BidAdvice? = { url, hand -> PhoneDdzTurn.adviseBid(url, hand) }
    internal var advise: suspend (String, String) -> String? = { url, body -> PhoneDdzTurn.advise(url, body) }
    internal var clock: () -> Long = System::currentTimeMillis
    override fun available(ctx: ToolContext) = ctx.config.mainScreen != null && ctx.config.hintHud != null

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val advisor = a.str("advisor")?.takeIf { it.isNotBlank() } ?: throw ArgError("advisor", "required")
        val main = ctx.config.mainScreen ?: return fail("screen_unavailable", "Main screen is unavailable.")
        val hud = ctx.config.hintHud ?: return fail("screen_unavailable", "Hint capsule is unavailable.")
        if (!main.beginWatch()) return ToolExecution(okObj { put("stopped", "busy") })
        var cancelled = false
        var hintVisible = false
        suspend fun clearHint() { if (hintVisible) { hud.clear(); hintVisible = false } }
        val session = JjDdzTurn.Session(advisor, Int.MAX_VALUE, dumpDirectory = main::jjDumpDirectory)
        try {
            val replay = runCatching { main.jjReplayDirectory() }.getOrNull()?.let { directory -> JjHintReplay { directory } }
            var myTurn: OwnTurn? = null
            var lastTrackedHand: List<String>? = null
            var pendingMove: DdzTracker.ObservedMove? = null
            var flashed = false
            var unreadableFlashed = false
            var bidFlashed = false
            var sawCall = false
            var incompleteFlashed = false
            var closedSawCall = false
            var closedIncompleteFlashed = false
            var hints = 0
            var cardFailures = 0
            var adviceFailures = 0
            var noFrame = 0
            var seen = false
            var lastSeen = clock()
            val started = clock()
            var reason = "timeout"
            while (true) {
                val now = clock()
                if (now - started >= 3_600_000L) break
                if (now - lastSeen >= 60_000L) { reason = "app_left"; break }
                if (main.foreground() != JjDdzScreen.PACKAGE) {
                    clearHint()
                    if (main.capture(JjDdzScreen.PACKAGE, JjDdzScreen.ROWS) == MainScreenPort.Capture.Unavailable) {
                        reason = "screen_unavailable"; break
                    }
                    flashed = false
                    unreadableFlashed = false
                    if (waitOrSteer { delay(500) } == null) { reason = "new_message"; break }
                    continue
                }
                seen = true
                lastSeen = now
                val shot = when (val capture = main.capture(JjDdzScreen.PACKAGE, JjDdzScreen.ROWS)) {
                    is MainScreenPort.Capture.Ok -> capture
                    MainScreenPort.Capture.Unavailable -> { reason = "screen_unavailable"; break }
                    MainScreenPort.Capture.Portrait -> {
                        clearHint()
                        noFrame = 0
                        flashed = false
                        unreadableFlashed = false
                        if (waitOrSteer { delay((300L - (clock() - now)).coerceAtLeast(0)) } == null) { reason = "new_message"; break }
                        continue
                    }
                    MainScreenPort.Capture.Skip -> {
                        if (++noFrame >= 50) { reason = "screen_unavailable"; break }
                        if (waitOrSteer { delay(300) } == null) { reason = "new_message"; break }
                        continue
                    }
                }
                val frame = shot.frame
                if (frame == null) { reason = "screen_unavailable"; break }
                if (main.foreground() != JjDdzScreen.PACKAGE) continue
                val view = JjDdzScreen.read(frame)
                if (view.turn == DdzSeat.Left || view.turn == DdzSeat.Right || view.phase == DdzPhase.Result ||
                    (hintVisible && session.lastPhase == DdzPhase.Call && view.phase != DdzPhase.Call)) clearHint()
                val previousPhase = session.lastPhase
                session.lastPhase = view.phase
                session.rememberShot(shot.jpeg)
                var cardsJson: String? = null
                val cards = if (replay == null) detect(advisor, shot.jpeg)
                    else withContext(JjCardsResponse { cardsJson = it }) { detect(advisor, shot.jpeg) }
                val replayHand = session.handLog?.index
                if (replay != null) withContext(kotlinx.coroutines.Dispatchers.IO) {
                    replay.record(replayHand, now, frame, cards, cardsJson)
                }
                if (cards == null) {
                    session.handLog?.failure("cards_error")
                    if (view.turn == DdzSeat.Me && !flashed && !unreadableFlashed) unreadableFlashed = hud.flash("认不出")
                    if (++cardFailures >= 10) { reason = "service_down"; break }
                    if (waitOrSteer { delay((300L - (clock() - now)).coerceAtLeast(0)) } == null) { reason = "new_message"; break }
                    continue
                }
                cardFailures = 0
                noFrame = 0
                val current = JjCards.table(cards, frame.width)
                val hand = current.handRanks
                if (view.turn != DdzSeat.Me) { flashed = false; unreadableFlashed = false }
                if (view.phase != DdzPhase.Call && view.phase != DdzPhase.Lead && view.phase != DdzPhase.Follow) session.acted = false
                if (view.turn == DdzSeat.Left || view.turn == DdzSeat.Right) session.settleSince = 0
                if (hand.isEmpty() || view.phase == DdzPhase.Result) {
                    if (view.turn == DdzSeat.Me && !hintVisible && !unreadableFlashed) unreadableFlashed = hud.flash("认不出")
                    JjDdzTurn.observeClearedTable(session, current, view, JjDdzScreen.counts(frame, includeZero = false), JjDdzScreen.explosion(frame))
                    if (++session.noHand == 6 && session.tracker != null) {
                        clearHint()
                        session.closed = session.tracker
                        session.closedHand = session.lastRanks
                        closedSawCall = sawCall
                        closedIncompleteFlashed = incompleteFlashed
                        sawCall = false
                        incompleteFlashed = false
                        session.tracker = null
                        session.finishLog("hand_gap")
                    }
                    if (waitOrSteer { delay((300L - (clock() - now)).coerceAtLeast(0)) } == null) { reason = "new_message"; break }
                    continue
                }
                // 结算摊牌也可能被认成牌框。没有操作按钮时，先看底部有没有可打的手牌。
                val handVisible = view.phase != DdzPhase.Other || JjDdzScreen.handAtBottom(frame)
                val opponentHasCards = DdzSide.entries.any { current.seen(it) is DdzSeen.Cards }
                if (session.tracker == null) {
                    // 对手出完时，我的手牌和他的末张可能还留在桌面上。
                    val liveTable = handVisible &&
                        (view.phase != DdzPhase.Other || JjDdzScreen.counts(frame)?.containsValue(0) != true)
                    val completeDeal = hand.size == 17 && !current.handUnsure && validHand(hand)
                    // 见过上一局结束，随后完整发出不同的 17 张且桌上尚无出牌，即使本人没有叫分按钮也是新局。
                    val observedDeal = session.closed != null && completeDeal &&
                        session.closedHand?.sorted() != hand.sorted() &&
                        !opponentHasCards
                    val back = session.closed?.takeIf {
                        liveTable && hand.size != 17 && !current.handUnsure && hand.sorted() == session.closedHand?.sorted()
                    }
                    if (back != null) {
                        session.tracker = back
                        sawCall = closedSawCall
                        incompleteFlashed = closedIncompleteFlashed
                    }
                    else if (liveTable && (completeDeal || view.phase == DdzPhase.Lead || view.phase == DdzPhase.Follow || opponentHasCards)) {
                        JjDdzTurn.newHand(session, current)
                        myTurn = null
                        lastTrackedHand = null
                        pendingMove = null
                        if (observedDeal) sawCall = true
                    }
                    else {
                        if (waitOrSteer { delay((300L - (clock() - now)).coerceAtLeast(0)) } == null) { reason = "new_message"; break }
                        continue
                    }
                    session.closed = null
                    session.closedHand = null
                    session.bid = false
                    bidFlashed = false
                }
                session.noHand = 0
                if (view.phase == DdzPhase.Call &&
                    ((!sawCall && (session.tracker?.broken != null || session.lastRanks != null)) ||
                        (previousPhase != DdzPhase.Call && session.tracker?.broken != null))) {
                    JjDdzTurn.newHand(session, current)
                    session.lastRanks = null
                    myTurn = null
                    lastTrackedHand = null
                    pendingMove = null
                    bidFlashed = false
                    incompleteFlashed = false
                }
                if (view.phase == DdzPhase.Call) sawCall = true
                if (view.phase == DdzPhase.Call && bidFlashed && hand.size == 17 && !current.handUnsure && session.bidHand != null && hand.sorted() != session.bidHand) {
                    JjDdzTurn.newHand(session, current)
                    bidFlashed = false
                    incompleteFlashed = false
                    myTurn = null
                    lastTrackedHand = null
                    pendingMove = null
                }
                if (replay != null && session.handLog?.index != replayHand) {
                    withContext(kotlinx.coroutines.Dispatchers.IO) { replay.record(session.handLog?.index, now, frame, cards, cardsJson) }
                }
                val activeTracker = session.tracker!!
                val historyBeforeFrame = activeTracker.history.size
                if (view.phase != DdzPhase.Call) {
                    val playing = view.phase == DdzPhase.Lead || view.phase == DdzPhase.Follow ||
                        handVisible && opponentHasCards
                    if (!sawCall && playing) activeTracker.fail(DdzSessionReason.JOINED_MID_GAME)
                    val stableHand = !current.handUnsure && validHand(hand)
                    val turn = myTurn
                    val previous = turn?.hand ?: lastTrackedHand
                    if (pendingMove == null && previous != null && stableHand) {
                        val remaining = hand.toMutableList()
                        val played = previous.filter { if (it in remaining) { remaining.remove(it); false } else true }
                        val shown = (current.mine as? DdzSeen.Cards)?.ranks
                        // 截图可能完全错过我的按钮。此时需要桌上的自出牌与手牌差额相符。
                        val confirmedPlay = played.isNotEmpty() &&
                            (turn != null || remaining.isEmpty() && played.sorted() == shown?.sorted())
                        val confirmedPass = view.turn != DdzSeat.Me && current.mine == DdzSeen.Pass && turn?.phase == DdzPhase.Follow
                        if (confirmedPlay || confirmedPass) {
                            if (remaining.isNotEmpty()) activeTracker.fail(DdzSessionReason.HAND_DRIFT)
                            else {
                                // tracker 可能先按牌规记下自动过牌，气泡晚到仍属于看到按钮时的回合。
                                val passHistory = if (played.isEmpty()) turn?.historySize else null
                                pendingMove = DdzTracker.ObservedMove(played, hand, passHistory ?: activeTracker.history.size)
                            }
                            myTurn = null
                            clearHint()
                            flashed = false
                        }
                    }
                    // 人已经出牌，但前一家还在读稳：保留证据，等 tracker 轮到我再记，不能判手牌漂移。
                    fun recordPending() {
                        val move = pendingMove ?: return
                        val recorded = (move.since until activeTracker.history.size)
                            .firstOrNull { activeTracker.confirmedSeats.getOrNull(it) == DdzSeat.Me }
                        if (recorded != null) {
                            if (activeTracker.history[recorded].sorted() != move.cards.sorted()) activeTracker.fail(DdzSessionReason.HAND_DRIFT)
                        } else {
                            if (!activeTracker.ready()) return
                            activeTracker.mine(move.cards, move.hand)
                        }
                        session.expectedHand = move.hand
                        session.acted = true
                        pendingMove = null
                    }
                    recordPending()
                    if (!current.handUnsure) session.lastRanks = hand.toList()
                    if (view.phase != DdzPhase.Result) session.handLog?.tableShot = shot.jpeg
                    JjDdzTurn.observeFrame(session, current, view, clock(), JjDdzScreen.counts(frame, includeZero = false), pendingMove)
                    recordPending()
                    // 缩牌动画可早于自出牌框；保留和已记历史张数相符的上一副手牌。
                    if (stableHand && activeTracker.landlord != null && hand.size == activeTracker.remainingBeforePlay(DdzSeat.Me)) {
                        lastTrackedHand = hand
                    }
                }
                if (activeTracker.broken != null && !incompleteFlashed) {
                    clearHint()
                    incompleteFlashed = hud.flash(if (activeTracker.broken == DdzSessionReason.JOINED_MID_GAME) "下一局开始提示" else "本局记牌出错，下局再提示")
                }
                if (view.turn == DdzSeat.Me && (view.phase == DdzPhase.Call || activeTracker.broken == null)) {
                    if (current.handUnsure || !validHand(hand) || (view.phase == DdzPhase.Call && hand.size != 17)) {
                        if (!flashed && !unreadableFlashed) unreadableFlashed = hud.flash("认不出")
                    } else if (view.phase == DdzPhase.Call && !bidFlashed) {
                        val advice = bid(advisor, hand)
                        if (advice == null) {
                            if (++adviceFailures >= 10) { reason = "service_down"; break }
                        } else {
                            adviceFailures = 0
                            val level = advice.level.takeIf { v -> v > 0 && view.buttons.any { JjDdzScreen.callLevel(it, frame.width) == v && it.color == JjColor.Yellow } } ?: 0
                            if (hud.show(if (level == 0) "不叫" else "叫 $level 分")) {
                                hintVisible = true
                                bidFlashed = true; session.bid = true; session.bidHand = hand.sorted(); hints++
                            }
                        }
                    } else if (view.phase in listOf(DdzPhase.Lead, DdzPhase.Follow) && !flashed && activeTracker.broken == null) {
                        if (myTurn == null) myTurn = OwnTurn(hand, view.phase, historyBeforeFrame)
                        val lord = JjDdzTurn.stableLord(session)
                        if (lord != null && activeTracker.landlord != null && lord != activeTracker.landlord) activeTracker.fail("landlord_mismatch")
                        if (activeTracker.ready()) activeTracker.checkJjDecision(hand, leading = view.phase == DdzPhase.Lead)
                        if (activeTracker.broken != null) {
                            if (!incompleteFlashed) incompleteFlashed = hud.flash(if (activeTracker.broken == DdzSessionReason.JOINED_MID_GAME) "下一局开始提示" else "本局记牌出错，下局再提示")
                        } else if (!activeTracker.ready()) {
                            if (session.settleSince == 0L) session.settleSince = clock()
                            if (clock() - session.settleSince >= 4_000L) {
                                activeTracker.fail("history_not_ready")
                                if (!incompleteFlashed) incompleteFlashed = hud.flash(if (activeTracker.broken == DdzSessionReason.JOINED_MID_GAME) "下一局开始提示" else "本局记牌出错，下局再提示")
                            }
                        } else if (view.onlyPass) {
                            session.settleSince = 0
                            if (hud.show("不出")) {
                                hintVisible = true
                                session.opponentPlaysAtAction = DdzSide.entries.associateWith { side ->
                                    current.opponentBoxes(side).map { it.rank }.filter { it != "PASS" }.sorted()
                                }
                                flashed = true; hints++
                            }
                        } else {
                            session.settleSince = 0
                            val body = JjDdzTurn.adviceBody(activeTracker, hand)
                            println("JJTRACE hint seat=${activeTracker.seat()} history=${activeTracker.history} hand=$hand")
                            val reply = advise(advisor, body)
                            session.handLog?.advisorReply(reply != null)
                            if (reply == null) adviceFailures++ else adviceFailures = 0
                            if (adviceFailures >= 10) { reason = "service_down"; break }
                            val root = reply?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
                            val error = (root?.get("error") as? JsonPrimitive)?.contentOrNull
                            if (error != null) {
                                activeTracker.fail("douzero_$error")
                                if (!incompleteFlashed) incompleteFlashed = hud.flash(if (activeTracker.broken == DdzSessionReason.JOINED_MID_GAME) "下一局开始提示" else "本局记牌出错，下局再提示")
                            }
                            val play = (root?.get("play") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                            if (error != null) Unit
                            else if (play == null || view.phase == DdzPhase.Lead && play.isEmpty() || !validPlay(hand, play)) {
                                if (!hintVisible && !unreadableFlashed) unreadableFlashed = hud.flash("认不出")
                            } else {
                                val text = if (play.isEmpty()) "不出" else "出 ${play.joinToString("") { when (it) { "SJ" -> "小王"; "BJ" -> "大王"; else -> it } }}"
                                if (hud.show(text)) {
                                    hintVisible = true
                                    session.opponentPlaysAtAction = DdzSide.entries.associateWith { side ->
                                        current.opponentBoxes(side).map { it.rank }.filter { it != "PASS" }.sorted()
                                    }
                                    hints++; flashed = true
                                }
                            }
                        }
                    }
                }
                if (waitOrSteer { delay((300L - (clock() - now)).coerceAtLeast(0)) } == null) { reason = "new_message"; break }
            }
            return ToolExecution(okObj {
                put("hinted", hints); put("stopped", reason); put("seen", seen)
                if (reason == "screen_unavailable") put("detail", "请先在 Mika 里完成手机操作（无线调试）设置，并启用无障碍服务。")
            })
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } finally {
            withContext(NonCancellable) {
                runCatching { clearHint() }
                if (cancelled) runCatching { hud.flash("斗地主提示已停止") }
                session.finishLog("hint_stopped")
                main.endWatch()
            }
        }
    }

    private data class OwnTurn(val hand: List<String>, val phase: DdzPhase, val historySize: Int)

    private fun validHand(hand: List<String>): Boolean = hand.isNotEmpty() && hand.size <= 20 &&
        hand.all { it in DdzCards.RANKS } && hand.groupingBy { it }.eachCount().all { (rank, count) -> count <= DdzCards.copies(rank) }

    private fun validPlay(hand: List<String>, play: List<String>): Boolean =
        (play.isEmpty() || DdzSnapshotRecovery.classify(play) != null) &&
            play.groupingBy { it }.eachCount().all { (rank, count) -> hand.count { it == rank } >= count }

}
