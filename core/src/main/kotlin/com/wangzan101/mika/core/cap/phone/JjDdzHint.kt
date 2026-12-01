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
        try {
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
            var lastKey: Triple<DdzPhase, DdzSeat?, Boolean>? = null
            var table: JjTable? = null
            var handPixels: Int? = null
            var seen = false
            var lastSeen = clock()
            val started = clock()
            var reason = "timeout"
            while (true) {
                val now = clock()
                if (now - started >= 3_600_000L) break
                if (now - lastSeen >= 60_000L) { reason = "app_left"; break }
                if (main.foreground() != JjDdzScreen.PACKAGE) {
                    if (main.capture(JjDdzScreen.PACKAGE, JjDdzScreen.ROWS) == MainScreenPort.Capture.Unavailable) {
                        reason = "screen_unavailable"; break
                    }
                    lastKey = null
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
                        noFrame = 0
                        lastKey = null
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
                if (view.turn != DdzSeat.Me) { flashed = false; unreadableFlashed = false }
                val key = Triple(view.phase, view.turn, view.onlyPass)
                val pixels = handPixels(frame)
                val needsHint = if (view.phase == DdzPhase.Call) !bidFlashed else !flashed
                // 手牌底缘变化可能是两家瞬间过牌后又轮到我；静止画面不送 /cards。
                val handChanged = view.turn == DdzSeat.Me && (flashed || view.phase == DdzPhase.Call && bidFlashed) &&
                    handPixels != null && pixels != handPixels
                if (table == null || key != lastKey || view.turn == DdzSeat.Me && needsHint || handChanged) {
                    val cards = detect(advisor, shot.jpeg)
                    if (cards == null) {
                        if (view.turn == DdzSeat.Me && !flashed && !unreadableFlashed) unreadableFlashed = hud.flash("认不出")
                        if (++cardFailures >= 10) { reason = "service_down"; break }
                        if (waitOrSteer { delay((300L - (clock() - now)).coerceAtLeast(0)) } == null) { reason = "new_message"; break }
                        continue
                    }
                    cardFailures = 0
                    table = JjCards.table(cards, frame.width)
                    lastKey = key
                    handPixels = pixels
                }
                noFrame = 0
                val current = table ?: continue
                val hand = current.handRanks
                if (view.phase == DdzPhase.Call && hand.size == 17 && !current.handUnsure && bidHand != null && hand.sorted() != bidHand) {
                    tracker = DdzTracker()
                    bidFlashed = false
                    flashed = false
                    myTurnHand = null
                    bidHand = null
                }
                if (view.phase != DdzPhase.Call) {
                    val old = myTurnHand
                    if (old != null && view.turn == DdzSeat.Me && !current.handUnsure && validHand(hand) && hand.size < old.size) {
                        tracker.fail("hand_drift")
                        flashed = false
                        myTurnHand = null
                    }
                    if (old != null && view.turn != DdzSeat.Me && hand.isNotEmpty() && !current.handUnsure) {
                        val rest = hand.toMutableList()
                        val played = old.filter { if (it in rest) { rest.remove(it); false } else true }
                        if (rest.isNotEmpty()) tracker.fail("hand_drift")
                        else if (tracker.ready()) tracker.mine(played, hand)
                        myTurnHand = null
                    }
                    tracker.observe(view.turn, { current.seen(it) }, { current.bottom },
                        leadingWith20 = view.phase == DdzPhase.Lead && hand.size == 20,
                        leading = view.phase == DdzPhase.Lead, hand = { hand.takeUnless { current.handUnsure } })
                }
                if (view.turn == DdzSeat.Me) {
                    if (current.handUnsure || !validHand(hand) || (view.phase == DdzPhase.Call && hand.size != 17)) {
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
                            result ?: if (approximate) fallback(view, current) else null
                        } else fallback(view, current)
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
                if (hand.isNotEmpty() && !current.handUnsure) lastHand = hand.toList()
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
                if (cancelled) runCatching { hud.flash("斗地主提示已停止") }
                main.endWatch()
            }
        }
    }

    /** 手牌底缘的明暗指纹，变化时才重新认牌核对张数。 */
    private fun handPixels(frame: com.wangzan101.mika.core.screen.uistate.RawFrame): Int? {
        val row = frame.row(1050) ?: return null
        var hash = 1
        for (x in row.indices step 8) {
            val p = row[x]
            val r = p shr 16 and 255
            val g = p shr 8 and 255
            val b = p and 255
            hash = 31 * hash + if (r in 155..220 && r - g in -5..16 && r - b in -5..22) 1 else 0
        }
        return hash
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
