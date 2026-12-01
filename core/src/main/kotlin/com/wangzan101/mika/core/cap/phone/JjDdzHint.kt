package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.run.waitOrSteer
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
        try {
            if (!main.beginVideo()) return fail("screen_unavailable", "Screen capture permission is unavailable.")
            var tracker = DdzTracker()
            var bidHand: List<String>? = null
            var lastHand: List<String>? = null
            var myTurnHand: List<String>? = null
            var flashed = false
            var unreadableFlashed = false
            var bidFlashed = false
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
                    if (waitOrSteer { delay(500) } == null) { reason = "new_message"; break }
                    continue
                }
                seen = true
                lastSeen = now
                val frame = main.rawFrame(JjDdzScreen.ROWS)
                val shot = main.quickShot()
                if (frame == null || shot == null) {
                    if (++noFrame >= 50) { reason = "screen_unavailable"; break }
                    if (waitOrSteer { delay(200) } == null) { reason = "new_message"; break }
                    continue
                }
                noFrame = 0
                if (main.foreground() != JjDdzScreen.PACKAGE) continue
                val view = JjDdzScreen.read(frame)
                val cards = detect(advisor, shot)
                if (cards == null) {
                    if (view.turn == DdzSeat.Me && !flashed && !unreadableFlashed) unreadableFlashed = hud.flash("认不出")
                    if (++cardFailures >= 10) { reason = "service_down"; break }
                    if (waitOrSteer { delay(200) } == null) { reason = "new_message"; break }
                    continue
                }
                cardFailures = 0
                val table = JjCards.table(cards, frame.width)
                val hand = table.handRanks
                if (view.phase == DdzPhase.Call && hand.size == 17 && !table.handUnsure && bidHand != null && hand.sorted() != bidHand) {
                    tracker = DdzTracker()
                    bidFlashed = false
                    flashed = false
                    myTurnHand = null
                    bidHand = null
                }
                if (view.phase != DdzPhase.Call) {
                    val old = myTurnHand
                    if (old != null && view.turn == DdzSeat.Me && !table.handUnsure && validHand(hand) && old.sorted() != hand.sorted()) {
                        tracker.fail("hand_drift")
                        flashed = false
                        myTurnHand = null
                    }
                    if (old != null && view.turn != DdzSeat.Me && hand.isNotEmpty() && !table.handUnsure) {
                        val rest = hand.toMutableList()
                        val played = old.filter { if (it in rest) { rest.remove(it); false } else true }
                        if (rest.isNotEmpty()) tracker.fail("hand_drift")
                        else if (tracker.ready()) tracker.mine(played, hand)
                        myTurnHand = null
                    }
                    tracker.observe(view.turn, { table.seen(it) }, { table.bottom },
                        leadingWith20 = view.phase == DdzPhase.Lead && hand.size == 20,
                        leading = view.phase == DdzPhase.Lead, hand = { hand.takeUnless { table.handUnsure } })
                }
                if (view.turn == DdzSeat.Left || view.turn == DdzSeat.Right) { flashed = false; unreadableFlashed = false }
                if (view.turn == DdzSeat.Me) {
                    if (table.handUnsure || !validHand(hand) || (view.phase == DdzPhase.Call && hand.size != 17)) {
                        if (!flashed && !unreadableFlashed) unreadableFlashed = hud.flash("认不出")
                    } else if (view.phase == DdzPhase.Call && !bidFlashed) {
                        val advice = bid(advisor, hand)
                        if (advice == null) {
                            if (++adviceFailures >= 10) { reason = "service_down"; break }
                        } else {
                            adviceFailures = 0
                            val level = advice.level.takeIf { v -> v > 0 && view.buttons.any { JjDdzScreen.callLevel(it, frame.width) == v && it.color == JjColor.Yellow } } ?: 0
                            if (hud.flash(if (level == 0) "不叫" else "叫 $level 分")) { bidFlashed = true; bidHand = hand.sorted(); hints++ }
                        }
                    } else if (view.phase in listOf(DdzPhase.Lead, DdzPhase.Follow) && !flashed) {
                        if (lastHand != null && hand.size > lastHand!!.size && hand.size != 20) tracker.fail("hand_drift")
                        if (tracker.ready()) tracker.checkJjDecision(hand, leading = view.phase == DdzPhase.Lead)
                        val approximate = tracker.broken != null || !tracker.ready()
                        val play = if (view.onlyPass) emptyList() else if (tracker.landlord != null) {
                            val body = buildJsonObject {
                                put("seat", tracker.seat())
                                put("hand", JsonArray(hand.map(::JsonPrimitive)))
                                put("bottom", JsonArray(tracker.jjAdvisoryBottom(hand).map(::JsonPrimitive)))
                                put("history", JsonArray(tracker.history.map { JsonArray(it.map(::JsonPrimitive)) }))
                            }.toString()
                            val reply = advise(advisor, body)
                            val root = reply?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
                            val result = (root?.get("play") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                            if (reply == null) adviceFailures++ else adviceFailures = 0
                            result ?: if (approximate) fallback(view, table) else null
                        } else fallback(view, table)
                        if (adviceFailures >= 10) { reason = "service_down"; break }
                        if (play == null || (view.phase == DdzPhase.Lead && play.isEmpty()) || !validPlay(hand, play)) {
                            if (!unreadableFlashed) unreadableFlashed = hud.flash("认不出")
                        } else {
                            val text = if (play.isEmpty()) "不出" else "出 ${play.joinToString("") { when (it) { "SJ" -> "小王"; "BJ" -> "大王"; else -> it } }}"
                            if (hud.flash((if (approximate) "≈" else "") + text)) {
                                hints++
                                flashed = true
                                myTurnHand = hand.toList()
                            }
                        }
                    }
                }
                if (hand.isNotEmpty() && !table.handUnsure) lastHand = hand.toList()
                if (waitOrSteer { delay(200) } == null) { reason = "new_message"; break }
            }
            return ToolExecution(okObj { put("hinted", hints); put("stopped", reason); put("seen", seen) })
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } finally {
            withContext(NonCancellable) {
                if (cancelled) runCatching { hud.flash("斗地主提示已停止") }
                try { main.endVideo() } finally { main.endWatch() }
            }
        }
    }

    private fun validHand(hand: List<String>): Boolean = hand.isNotEmpty() && hand.size <= 20 &&
        hand.all { it in DdzCards.RANKS } && hand.groupingBy { it }.eachCount().all { (rank, count) -> count <= DdzCards.copies(rank) }

    private fun validPlay(hand: List<String>, play: List<String>): Boolean =
        (play.isEmpty() || DdzSnapshotRecovery.classify(play) != null) &&
            play.groupingBy { it }.eachCount().all { (rank, count) -> hand.count { it == rank } >= count }

    private fun fallback(view: JjView, table: JjTable): List<String>? {
        if (view.phase == DdzPhase.Lead) {
            val groups = table.handRanks.groupingBy { it }.eachCount()
            val rank = DdzCards.RANKS.firstOrNull { (groups[it] ?: 0) in 2..3 }
                ?: DdzCards.RANKS.firstOrNull { (groups[it] ?: 0) > 0 } ?: return null
            return List(groups.getValue(rank)) { rank }
        }
        val visible = (table.left as? DdzSeen.Cards) ?: (table.right as? DdzSeen.Cards)
        return visible?.ranks?.let { JjCards.smallestOvercall(table, it) ?: emptyList() }
    }
}
