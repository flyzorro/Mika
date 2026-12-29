package com.wangzan101.mika.core.cap.phone

/** 牌桌上的三家,按出牌顺序:我 → 右 → 左 → 我(逆时针;下家在右边,上家在左边)。 */
internal enum class DdzSeat { Me, Right, Left;
    fun myRole(): String = when (this) {
        Me -> "landlord"
        Left -> "landlord_down"
        Right -> "landlord_up"
    }

    val next: DdzSeat get() = entries[(ordinal + 1) % 3]
}

/** 座位对应的出牌区:左家在左边,我和右家都在右边(我没有出牌区,用到的地方只有别家)。 */
internal fun sideOf(seat: DdzSeat): DdzSide = if (seat == DdzSeat.Left) DdzSide.Left else DdzSide.Right

/**
 * 记这一局的出牌历史,给 DouZero 用。谁在出牌看闹钟在谁桌前(轮到自己时看按钮);闹钟一离开某家,
 * 他这一手就出完了,读他的出牌区。闹钟跳过了谁(两家出得太快,两次轮询之间就过去了),跳过的也算出完。
 * 地主的第一手一定是出牌:底牌翻开后头一回在谁的出牌区看到牌,谁就是地主,这手就是第一手;
 * 轮到自己先出、手里 20 张,地主就是自己。在那之前的闹钟是加倍时的,不算。读不出、对不上就记下原因,这一局不再给 DouZero 算。
 */
internal class DdzTracker(
    private val settling: DdzSettlingPolicy = DdzSettlingPolicy.SINGLE,
    private val onBroken: ((String) -> Unit)? = null,
) {
    /** 用户在上一家尚未读稳时已经完成的动作。 */
    internal data class ObservedMove(val cards: List<String>, val hand: List<String>, val since: Int)

    var landlord: DdzSeat? = null
        private set
    var bottom: List<String>? = null
        private set
    val history = mutableListOf<List<String>>()
    /** Only moves that survived visibility and settling checks are exposed here. */
    val confirmedSeats = mutableListOf<DdzSeat>()
    /** 这一局记不下去的原因;为 null 时历史可用。 */
    var broken: String? = null
        private set

    private var active: DdzSeat? = null
    /** 核对过底牌时的历史长度:别家每多出一手,就再拿底牌和已知的牌对一遍。 */
    private var bottomChecked = -1
    /** 底牌记下之后对不上、丢掉了:底牌早翻过去了,这一局不再重读。 */
    private var bottomGaveUp = false
    private var firstUnsure = 0
    /** 地主的第一手连着几帧不合牌规:和「认不准」一样,读稳之前先等。 */
    private var firstIllegal = 0
    /** 自己出完以后见过不是自己的回合了没有:刚按下出牌,按钮还会在画面上留几帧,那不是又轮到自己。 */
    private var leftMe = true
    private var handAfterRocket: List<String>? = null
    internal val awaitingRocketLead: Boolean get() = handAfterRocket != null
    /** 第几帧;同一帧里 resolve 会调两次,「不出」要按帧数。 */
    private var frameNo = 0L
    /** 每个读数各自数连着几帧:同一帧里 resolve 和补记会各读一个 key,不能互相清零。 */
    private val steadyFrames = mutableMapOf<Any, Int>()
    private val steadyFrameNo = mutableMapOf<Any, Long>()
    /** 最近几件事(闹钟换到谁、给谁记了什么),记不下去时随原因交出去,查是哪一步错的。 */
    val trace = ArrayDeque<String>()
    private var lastTurn: DdzSeat? = null
    private var meFrames = 0
    /** 出完了、还没读到他出了什么的几家,按出牌顺序。 */
    private val waiting = ArrayDeque<Pair<DdzSeat, Int>>()
    /** 还在等的几家最近一次读到的「不出」或牌:真人桌上有时只亮一帧,之后出牌区就读不出了。 */
    private val lastSeen = mutableMapOf<DdzSeat, DdzSeen>()
    /** 排队中这家读到「不出」的帧号,和最近一次 [advance] 的帧号:闹钟走过之后才亮出的牌是下一轮的。 */
    private val passFrame = mutableMapOf<DdzSeat, Long>()
    /** 上面那个「不出」连着读了几帧:只闪一帧的多半是飞过来的牌缩在头像边上,不算读稳。 */
    private val passFrames = mutableMapOf<DdzSeat, Int>()
    private var lastAdvanceFrame = 0L
    /**
     * 这一轮(从这家轮到出牌起)读到过 Unsure 的座位:出牌区有东西(牌在飞、动画),不能当成没出。
     * 记下这一手或者读到真正的「不出」时清掉;下一轮重新算。
     */
    private val unsureThisTrick = mutableSetOf<DdzSeat>()
    /** 左右两家剩几张:上一帧的读数,和连着两帧一样的读数(一帧认错不算)。 */
    private val countSeen = mutableMapOf<DdzSeat, Int?>()
    private val count = mutableMapOf<DdzSeat, Int?>()
    /** 每家最近出的一手:管不了时游戏替他不出,桌上还摆着这一手。 */
    private val lastPlay = mutableMapOf<DdzSeat, List<String>>()
    /** JJ 核对缓存的出牌时用这一帧的手牌。null 表示没启用整副牌核对。 */
    private var opponentCheckHand: List<String>? = null
    private var jjBoxes: ((DdzSide) -> List<JjCard>)? = null
    private var jjRepeatedPlay: ((DdzSide, List<String>) -> Boolean)? = null
    private var jjRetriesExpired = false
    private var jjCanRecordMyPass: ((List<String>) -> Boolean)? = null
    private var jjObservedMove: ObservedMove? = null
    private val jjPendingBoxes = mutableMapOf<DdzSeat, List<JjCard>>()
    private val jjMaskedReads = mutableMapOf<DdzSeat, List<String>>()
    /**
     * 闹钟刚走到这一轮最后出牌的那家:先别推中间各家不出。三家时最后一个等着的人后面总是领出的人,
     * 「闹钟到了他那里」并不说明最后那个人是过了还是出了牌(牌可能还在飞)。等这家的下一步动作——闹钟走开、
     * 或者他出牌区亮出新的一手——再按那时的读数判。
     */
    private var awaitLeader: DdzSeat? = null
    /** 等领出的人下一步动作期间,中间各家读到过牌(哪怕认不准):那就不是三家都不出。 */
    private var awaitSawPlay = false
    /**
     * 刚把「右家不出 + 左家这一手」补记完:补记时闹钟还在右家桌上,接下来几帧可能还指着右家、再到左家。
     * 这两家这一轮都已经记过了,要等闹钟真的走到我这里,别把中间这两帧当成新的轮次。
     */
    private var awaitMeAfterInfer = false

    /**
     * 每一帧喂进来:[turn] 此刻轮到谁(没人或看不出为 null),[read] 读某家出牌区,[bottom] 读底牌,
     * [leadingWith20] 此刻轮到自己先出、手里 20 张,[leading] 此刻轮到自己先出,[hand] 读自己的手牌(核对底牌用)。
     * [opponentPlayedAfterMine] 表示我的按钮连续出现期间，已经读稳了对手的新出牌。
     */
    fun observe(
        rawTurn: DdzSeat?, read: (DdzSide) -> DdzSeen, bottom: () -> List<String>?, leadingWith20: Boolean = false, leading: Boolean = false,
        counts: () -> Map<DdzSide, Int?> = { emptyMap() }, hand: () -> List<String>? = { null }, checkOpponentDeck: Boolean = false,
        opponentBoxes: ((DdzSide) -> List<JjCard>)? = null, expireOpponentDeckRetries: Boolean = false,
        repeatedOpponentPlay: ((DdzSide, List<String>) -> Boolean)? = null,
        opponentPlayedAfterMine: Boolean = false,
        jjCounts: Map<DdzSide, Int>? = null,
        canRecordMyPass: ((List<String>) -> Boolean)? = null,
        observedMove: ObservedMove? = null,
    ) {
        if (broken != null) return
        val checkHand = if (checkOpponentDeck) hand() else null
        opponentCheckHand = if (checkOpponentDeck) checkHand.orEmpty() else null
        jjBoxes = opponentBoxes.takeIf { checkHand != null }
        jjRepeatedPlay = repeatedOpponentPlay
        jjRetriesExpired = expireOpponentDeckRetries
        jjCanRecordMyPass = canRecordMyPass
        jjObservedMove = observedMove?.takeIf { move ->
            move.hand.size + move.cards.size == remainingBeforePlay(DdzSeat.Me) &&
                confirmedSeats.drop(move.since).none { it == DdzSeat.Me }
        }
        if (jjBoxes == null) jjPendingBoxes.clear()
        frameNo++
        // 轮到我要连着两帧:炸弹的特效会让一帧像是我的按钮,当成轮到我又走开,就会给我记一手不出
        meFrames = if (rawTurn == DdzSeat.Me) meFrames + 1 else 0
        val turn = if (rawTurn == DdzSeat.Me && meFrames < settling.meFrames) null else rawTurn
        if (turn != lastTurn) { note("t=${turn?.name ?: "-"}"); lastTurn = turn }
        // 补记完右家不出、左家这一手以后,闹钟一路走过来,到我才算这一轮真的轮到我了
        if (awaitMeAfterInfer && (turn == DdzSeat.Me || jjObservedMove != null)) awaitMeAfterInfer = false
        val read2 = counts()
        for (side in DdzSide.entries) {
            val seat = seatOf(side)
            val now = read2[side]
            count[seat] = now.takeIf { it != null && it == countSeen[seat] }
            countSeen[seat] = now
        }
        // 底牌只是给 DouZero 的参考,认不出(比如里面有张王,竖着写的字太小)也照样记;叫分、加倍时出牌区只有字,不会当成牌。
        // 只在这一局地主定下来、底牌翻开以后才读:新牌桌刚出来时画面上还留着上一局的底牌,一记就是整局。
        // 已经记下的底牌等别家再出牌时再核对一遍。
        // JJ 手牌被动画挡住或张数还没跟上历史时，先保留旧底牌，等下一次完整读数核对。
        if (!checkOpponentDeck || checkHand != null && (landlord == null || checkHand.size == remainingBeforePlay(DdzSeat.Me))) {
            recheckBottom(hand)
            sampleBottom(bottom, hand)
        }
        // 轮到自己先出、手里 20 张,一定是地主、还没人出过牌:之前认成别家出的牌(比如翻底牌的动画)作废
        if (leadingWith20 && landlord != DdzSeat.Me) {
            landlord = null
            history.clear()
            confirmedSeats.clear()
            waiting.clear()
            lastSeen.clear()
            jjPendingBoxes.clear()
            jjMaskedReads.clear()
            unsureThisTrick.clear()
            awaitLeader = null
            awaitSawPlay = false
            awaitMeAfterInfer = false
        }
        if (landlord == null) {
            if (leadingWith20) {
                landlord = DdzSeat.Me
                active = DdzSeat.Me
                // JJ 这一帧可能就要问 DouZero。地主确认后，先核对已经投出的底牌。
                if (checkHand != null) sampleBottom(bottom) { checkHand }
                return
            }
            // 两家都摆着牌:地主先出、下一家压上。出牌顺序右 → 左,没轮到左家就先看右家,
            // 否则左家这一手先读稳,就把压牌的农民当成了地主(右家第一手还没读稳时左家就压上了)
            val order = if (turn == DdzSeat.Left) listOf(DdzSide.Left, DdzSide.Right) else listOf(DdzSide.Right, DdzSide.Left)
            for (side in order) {
                val seen = read(side)
                val seat = seatOf(side)
                // 地主的第一手认不准:可能还在飞,等几帧;一直认不准就停,不能跳过去等下一家,否则会把下一家当成地主。
                // 只数连着的:叫分、抢地主的特效零星几帧认不准,从发牌一路攒到上限就一手没出也停了
                if (seen == DdzSeen.Unsure) {
                    firstIllegal = 0
                    if (++firstUnsure >= settling.maxUnconfirmedFrames || jjRetriesExpired) {
                        val cards = recoverOvercount(seat, jjBoxes?.invoke(side))
                        if (cards != null) {
                            landlord = seat
                            record(seat, cards)
                            active = seat.next
                        } else if (firstUnsure >= settling.maxUnconfirmedFrames) {
                            fail("unsure_first_play")
                        }
                    }
                    return
                }
                if (seen !is DdzSeen.Cards) continue
                // 地主出第一手前是 20 张:剩的张数对不上出的张数(还叠成一摞,或者这家是 17 张的农民)就不算
                val left = count[seat]
                if (left != null && seen.ranks.size != FIRST - left) continue
                // 这一手不合牌规(比如把王炸认成了单张):多半还在落,和「认不准」一样先等;
                // 连着这么多帧都这样就是认错了,这一段历史不能再用
                if (illegal(seen.ranks)) {
                    if (++firstIllegal >= settling.maxUnconfirmedFrames) fail("illegal_${side.name.lowercase()}")
                    return
                }
                firstIllegal = 0
                // 读到了认得准的牌:连着的「认不准」重新数
                firstUnsure = 0
                // 张数对得上就不是叠着的一摞,两帧一样就够(别人出得快,等不起:接手时这手牌两三帧后就被收走了);
                // 一帧不够:牌还在落下的那一帧,带绶带的 3 会认成 J
                if (!steady(side to seen, if (left == null) settling.steadyFrames else settling.countedFrames)) return
                landlord = seat
                record(seat, seen.ranks)
                // 他出完了,闹钟已经到了下一家
                active = seat.next
                return
            }
            // 这一帧没有哪边认不准:连着的「认不准」「不合牌规」都重新数
            firstUnsure = 0
            firstIllegal = 0
            return
        }
        // 王炸/炸弹的特效会挡住闹钟:轮到我出牌的第一帧(meFrames 还没够,turn 被挡成 null)闹钟不显示,
        // 可刚压上牌的那家出牌区已经亮出这一轮的新一手。等这帧过去,他接着领出的下一手会把这手盖掉,
        // 一整手就永远读不到了(2026-11-18 17:14:56 精英场:地主的王炸被下一手 5558 盖掉,后面判 missed_play)。
        // 只在能确认是压这一轮的一手时先记下:这不是给我记「不出」,炸弹特效那几帧不会被当成真的回合。
        if (rawTurn == DdzSeat.Me && turn != DdzSeat.Me) recordPlayShownAsMyTurnBegins(read)
        // 轮到自己先出,说明上一轮最后出牌的是自己、后面两家都没要;闯关的牌桌一轮结束就清桌,连「不出」都不留
        val seen = if (leading) { side: DdzSide -> read(side).let { if (it == DdzSeen.Empty) DdzSeen.Pass else it } } else read
        if (turn != DdzSeat.Me || opponentPlayedAfterMine) leftMe = true
        // 我出的牌没人要得起:两家都被秒过(闹钟没在他们头上停过),又轮到我先出。两家都摆着「不出」,
        // 就不是我刚出完、按钮还留着的那几帧(那时桌上没有他们的「不出」)
        if (turn == DdzSeat.Me && !leftMe && leading && read(DdzSide.Left) == DdzSeen.Pass && read(DdzSide.Right) == DdzSeen.Pass) leftMe = true
        if (turn == DdzSeat.Me && !leftMe && jjObservedMove == null) {
            // 我刚出完、按钮还留着的那几帧桌上还没有两家的「不出」。但我出的这一轮两家都要不起、
            // 又轮到我领出时,只要有一家亮着「不出」、另一家也读不到牌,这一轮就已经转完了
            // (闹钟可能从右家直接跳回我,waiting 里一家都没有),放行给下面的 advance 按顺序补记。
            if (!(leading && lastNonEmptyWasMine() && othersPassedSinceMyLead(read))) return
        }
        // 真人可能在按钮只被截到一帧时就完成动作。按顺序排进我的回合，再接着处理实际闹钟。
        val sawMyMove = jjObservedMove != null
        if (sawMyMove && active != DdzSeat.Me && waiting.none { it.first == DdzSeat.Me }) advance(DdzSeat.Me)
        // 我方先出且上一手有效牌是我出的,轮到我前的每家都只能是不出;不等出牌区读稳
        inferOwnLeadPasses(turn, leading)
        // 还等着右家,左家却已经亮出压上来的新一手:右家这一下不出,只是「不出」没读到(见 [inferRightPassBeforeLeftPlay])
        if ((turn == null || turn == DdzSeat.Right) && inferRightPassBeforeLeftPlay(read)) return
        resolve(seen, jjCounts)
        if (sawMyMove && (awaitingRocketLead || turn == DdzSeat.Me && !leftMe)) return
        // 闹钟已经在这个最后出牌的人这里(没有走动的这一步):先记下,等他下一步动作再判中间各家
        if (turn != null && turn == active && advanceLeaderAwait(turn, read)) resolve(seen, jjCounts)
        // 张数少了的那家出过牌了:闹钟还没离开他(出得太快、清桌太快)也当他这一手出完,马上读
        for (seat in listOf(DdzSeat.Left, DdzSeat.Right)) {
            if (active != DdzSeat.Me && waiting.none { it.first == seat } && (unplayed(seat) ?: 0) > 0 && reaches(seat)) {
                note("n=${seat.name}${count[seat]}")
                advance(seat.next)
                resolve(seen, jjCounts)
            }
        }
        if (turn == null || turn == active) return
        // 补记时闹钟还在右家/左家桌上:这两家这一轮已经记过,等它走到我这里(见 [awaitMeAfterInfer])
        if (awaitMeAfterInfer) return
        advance(turn)
        inferOwnLeadPasses(turn, leading)
        resolve(seen, jjCounts)
        if (advanceLeaderAwait(turn, read)) resolve(seen, jjCounts)
    }

    /**
     * 闹钟刚走到这一轮最后出牌的那一家时先不推:三家坐一圈,最后一个等着的人后面总是他,「闹钟到了」并不能
     * 说明最后那家是过了还是出了牌(牌可能还在飞,出牌区一时还是空的)。
     * 等这家的下一步动作——闹钟走开、或者他出牌区亮出这一轮没记过的新牌——再按那时的读数判:
     * 中间各家都还空着/「不出」才按不出记下;中间读到过牌(哪怕认不准),就不是三家都不要,照常交给 [resolve] 记那一手。
     * 返回是否记了新的「不出」。
     */
    private fun advanceLeaderAwait(turn: DdzSeat?, read: (DdzSide) -> DdzSeen): Boolean {
        val leader = awaitLeader
        if (leader == null) {
            // 闹钟回到刚出过牌、还没记下的那一家:另外两家都不出,先补记这一手和两个「不出」
            if (recordReturnedLeader(turn, read)) return true
            // 这一轮最后出牌的那家已经亮出新的领出,中间几家还读不到:他们只能都不出
            if (recordNewLeadFromLastLeader(read)) return true
            // 闹钟停在这一轮最后出牌的那家、中间各家都还空着:先记下,等他下一步动作再判
            if (turn == null || turn != trickLeaderSeat()) return false
            // 领出的人也还在等:他手上可能有一手没记下的新牌
            if (waiting.isEmpty() || waiting.any { it.first == turn }) return false
            if (!pendingReads(turn, read).looksPassed) return false
            awaitLeader = turn
            awaitSawPlay = false
            return false
        }
        if (waiting.isEmpty()) { awaitLeader = null; awaitSawPlay = false; return false }
        // [leader] 前面等着的那几家这一帧的读数:「不出」和「读到过牌」只数一遍
        val pending = pendingReads(leader, read)
        // 等的时候中间各家读到过牌:不是三家都不要
        if (pending.sawPlay) awaitSawPlay = true
        // 这家的下一步动作:闹钟走开了,或者他亮出这一轮没记过的新牌(自己没出牌区,只看闹钟)
        val moved = turn != null && turn != leader
        val playedNew = leader != DdzSeat.Me && read(sideOf(leader)).let {
            it is DdzSeen.Cards && it.ranks != lastPlay[leader]
        }
        if (!moved && !playedNew) return false
        val shouldRecord = !awaitSawPlay && pending.looksPassed
        awaitLeader = null
        awaitSawPlay = false
        if (!shouldRecord) return false
        var recorded = false
        while (waiting.isNotEmpty()) {
            val seat = waiting.first().first
            if (seat == leader) break
            waiting.removeFirst()
            record(seat, emptyList())
            lastSeen -= seat
            recorded = true
        }
        return recorded
    }

    /**
     * 闹钟回到刚出过牌、还没记下的那一家(队头):另外两家都不出。先按这一轮读到过的读数补记他这一手,
     * 再给后面等着的那两家各补一个「不出」——等闹钟再走开才记,这两个「不出」就丢了。
     * 只补读到过完整、合规的一手,而且后面那两家这一帧确实像不出(见 [passedSince]);
     * 认不准、没读到过、这一帧还看得见(交给 [steady])、张数对不上、中间那家摆着牌都不补,仍按原路判漏。
     * 返回是否补记了。
     */
    private fun recordReturnedLeader(turn: DdzSeat?, read: (DdzSide) -> DdzSeen): Boolean {
        if (turn == null || turn == DdzSeat.Me) return false
        if (waiting.firstOrNull()?.first != turn) return false
        if (!sawUnrecordedPlay(turn)) return false
        val cards = (lastSeen[turn] as? DdzSeen.Cards)?.ranks ?: return false
        // 带 ? 的是没认准的那一张:[settle] 会照记、交给 DouZero 服务补;这里是推断出来的补记,再叠一层猜测就不补
        if (cards.isEmpty() || cards.any { it.startsWith(DdzCards.UNKNOWN) }) return false
        if (!usablePlay(turn, cards) || !fitsOpponentDeck(cards)) return false
        // 这一帧还看得见这一手:走 steady,不在这里抢着记
        if (read(sideOf(turn)) == lastSeen[turn]) return false
        // 后面那两家里有一家像是出了牌(还摆着、读到过、张数少了):不是两家都不出,别补
        if (!waiting.drop(1).all { (seat, _) -> if (seat == DdzSeat.Me) mayPass(cards) else passedSince(seat, read) }) return false
        record(turn, cards)
        waiting.removeFirst()
        lastSeen -= turn
        while (waiting.isNotEmpty()) {
            val seat = waiting.removeFirst().first
            record(seat, emptyList())
            lastSeen -= seat
        }
        return true
    }

    /**
     * 这一轮最后一手是 [trickLeaderSeat] 出的,闹钟已经转过中间几家、又回到我这里,中间那几家还没读到:
     * 如果他的出牌区这时亮出和上一手不同的新牌,那只能是中间几家都不出、他接着领出。
     * 只在逻辑上唯一时补:他排在等着的队尾(前面等着的那几家这一轮都该跟他的牌),这几家这一帧都读不到、
     * 也没读到过牌、张数没少(和 #65 的 [passedSince] 同一条);读到真牌、认不准、张数对不上就不补,照常交给 [resolve]。
     * 返回是否补记了。
     */
    private fun recordNewLeadFromLastLeader(read: (DdzSide) -> DdzSeen): Boolean {
        val leader = trickLeaderSeat() ?: return false
        if (leader == DdzSeat.Me) return false
        if (waiting.lastOrNull()?.first != leader) return false
        val seen = read(sideOf(leader))
        if (seen !is DdzSeen.Cards || seen.ranks == lastPlay[leader]) return false
        // 带 ? 的没认准,推断出来的补记不再叠一层猜测
        if (seen.ranks.any { it.startsWith(DdzCards.UNKNOWN) }) return false
        if (DdzSnapshotRecovery.classify(seen.ranks) == null) return false
        val played = unplayed(leader)
        if (played != null && played != seen.ranks.size) return false
        // 中间那几家这一帧都得像不出(见 [passedSince],和 #65 补记「不出」用的是同一条):
        // 摆着牌、读到过牌、张数少了都不补
        if (!waiting.takeWhile { it.first != leader }.all { (seat, _) -> if (seat == DdzSeat.Me) mayPass() else passedSince(seat, read) }) return false
        // 新的一手也要读稳:牌可能还在落,一帧认错不算
        if (!steady(leader to seen.ranks, if (played == null) settling.steadyFrames else settling.countedFrames)) return false
        while (waiting.isNotEmpty() && waiting.first().first != leader) {
            val seat = waiting.removeFirst().first
            record(seat, emptyList())
            lastSeen -= seat
        }
        // 队尾的领出这一手已经出完:先把他从等着的那一队里去掉,再记他的新牌
        waiting.removeFirst()
        record(leader, seen.ranks)
        lastSeen -= leader
        active = leader.next
        return true
    }

    /**
     * [seat] 这一轮像是没出牌:这一帧空着或写着「不出」,没读到过牌,剩的张数也没少。
     * 这一轮读到过 Unsure 的不算:出牌区有东西(牌在飞、动画),那一手可能还没落下;要等到读稳成真牌,
     * 或者真正读到「不出」(Pass)才补。
     */
    private fun passedSince(seat: DdzSeat, read: (DdzSide) -> DdzSeen): Boolean {
        val now = rememberUnsure(seat, read(sideOf(seat)))
        if (seat in unsureThisTrick && now != DdzSeen.Pass) return false
        val seen = lastSeen[seat]
        return (now == DdzSeen.Empty || now == DdzSeen.Pass) &&
            (seen == null || seen == DdzSeen.Empty || seen == DdzSeen.Pass) &&
            (unplayed(seat) ?: 0) == 0
    }

    /** 读一眼 [seat] 的出牌区,这一轮读到 Unsure 就记下来(见 [passedSince])。 */
    private fun rememberUnsure(seat: DdzSeat, seen: DdzSeen): DdzSeen {
        if (seen == DdzSeen.Unsure) unsureThisTrick += seat
        return seen
    }

    /** [seat] 读到的这一手能记:不是出牌区还摆着的他自己上一手、合牌规、张数对得上(对不上就是还没落稳)。 */
    private fun usablePlay(seat: DdzSeat, cards: List<String>): Boolean {
        val played = unplayed(seat)
        return cards != lastPlay[seat] && !illegal(cards) && (played == null || played == cards.size)
    }

    /** [leader] 前面等着的那几家这一帧的读数。 */
    private class PendingReads {
        /** 有几家等着。 */
        var any = false
        /** 读到过牌(认不准也算):就不是三家都不要。 */
        var sawPlay = false
        /** 都还空着或写着「不出」,而且没读到过牌。 */
        var looksPassed = true
    }

    /** 一趟数完 [leader] 前面等着的那几家的出牌区。 */
    private fun pendingReads(leader: DdzSeat, read: (DdzSide) -> DdzSeen): PendingReads {
        val reads = PendingReads()
        for ((seat, _) in waiting) {
            if (seat == leader) break
            if (seat == DdzSeat.Me) {
                if (!mayPass()) reads.looksPassed = false
                continue
            }
            reads.any = true
            val seen = rememberUnsure(seat, read(sideOf(seat)))
            if (seen != DdzSeen.Empty && seen != DdzSeen.Pass) {
                reads.sawPlay = true
                reads.looksPassed = false
            }
            if (lastSeen[seat] != null) reads.looksPassed = false
        }
        reads.looksPassed = reads.looksPassed && reads.any
        return reads
    }

    /** 这一轮的起点:history 里最近一次「一手非空、之后连着两个不出」的下一手;还没人出过牌时为 null。 */
    private fun trickStart(): Int? {
        var start = -1
        var passes = 0
        for ((index, move) in history.withIndex()) {
            if (move.isNotEmpty()) {
                if (start < 0) start = index
                passes = 0
            } else if (start >= 0 && ++passes == 2) {
                // 两家接着不出:这一轮结束,下一手是新的一轮
                start = index + 1
                passes = 0
            }
        }
        return start.takeIf { it >= 0 }
    }

    /** 最近的非空动作，后面已有两个不出则进入下一轮。点数未认清也能确定谁领出。 */
    private fun trickLeaderIndex(): Int? =
        history.indexOfLast { it.isNotEmpty() }.takeIf { it >= 0 && history.lastIndex - it < 2 }

    private fun trickLeaderSeat(): DdzSeat? = trickLeaderIndex()?.let { confirmedSeats[it] }

    /**
     * 闹钟从 [active] 走到了 [turn]:中间的几家都出完了。走过自己(包括从自己这里走开)而工具没出过牌([mine] 会把
     * [active] 挪到下家),就是游戏替我不出了:管不了王炸时根本不轮到我。
     */
    private fun advance(turn: DdzSeat) {
        val from = active ?: return
        active = turn
        lastAdvanceFrame = frameNo
        var seat: DdzSeat = from
        while (seat != turn) {
            // 这家上一手还没读到又轮过他一次:先看已经看到的是不是够记,不够才判漏,别拿他下一手顶上
            if (waiting.any { it.first == seat }) {
                settle()
                if (waiting.any { it.first == seat }) return fail(DdzSessionReason.MISSED_PLAY)
            }
            waiting.addLast(seat to settling.maxUnconfirmedFrames)
            seat = seat.next
        }
    }

    /** 队头卡着、闹钟却已经走过去了:拿已经看到的一手/不出把能记的按顺序记了;队头没有能用的读数就停,交给 [advance] 判漏。 */
    private fun settle() {
        while (waiting.isNotEmpty()) {
            val seat = waiting.first().first
            if (seat == DdzSeat.Me) {
                if (!recordWaitingMine()) return
                waiting.removeFirst()
                lastSeen -= seat
                continue
            }
            val seen = lastSeen[seat]
            val played = unplayed(seat)
            val cards = (seen as? DdzSeen.Cards)?.ranks
            val usable = when {
                cards != null -> usablePlay(seat, cards) && fitsOpponentDeck(cards)
                seen == DdzSeen.Pass -> played == null || played == 0
                else -> false
            }
            val settledCards = if (usable) cards.orEmpty() else recoverOvercount(seat, jjPendingBoxes[seat]) ?: return
            record(seat, settledCards)
            waiting.removeFirst()
            lastSeen -= seat
        }
    }

    /**
     * 画面上已经轮到我(按钮亮了、闹钟藏起来),tracker 还按上一帧以为轮到 [active] 那家,而他的出牌区
     * 已经亮出王炸/炸弹:这一手先记下,把 [active] 让给我,别等它被下一手盖掉。
     * 只补王炸和炸弹:它们挡闹钟、又只亮一帧,等不到 steady;普通牌仍旧交给 [resolve] 读稳,
     * 免得把「牌落下那一帧带绶带的 3 认成 J」这种误读直接写进历史。读不准、张数对不上、顺序不对都不补。
     * JJ 的缓存读数要求连续两帧确认。
     */
    private fun recordPlayShownAsMyTurnBegins(read: (DdzSide) -> DdzSeen) {
        val seat = active ?: return
        // 前面还有人等着记(他这一手可能还在飞):不能越过他先把后面这家的牌记下,顺序会乱
        if (waiting.isNotEmpty()) return
        if (seat == DdzSeat.Me) return
        val seen = read(sideOf(seat))
        if (seen !is DdzSeen.Cards) return
        val cards = seen.ranks
        if (cards.isEmpty()) return
        if (jjRepeatedPlay?.invoke(sideOf(seat), cards) == false) return
        val move = DdzSnapshotRecovery.classify(cards) ?: return
        if (move.kind != DdzSnapshotRecovery.Kind.Rocket && move.kind != DdzSnapshotRecovery.Kind.Bomb) return
        if (!usablePlay(seat, cards)) return
        record(seat, cards)
        active = seat.next
    }

    /** 从 [active] 往后数、不经过自己就到得了 [seat]。 */
    private fun reaches(seat: DdzSeat): Boolean {
        var at = active ?: return false
        while (at != seat) {
            at = at.next
            if (at == DdzSeat.Me) return false
        }
        return true
    }

    /** [seat] 出了、还没记下的张数:按记下的历史该剩几张,减去读到的剩几张。读不到、对不上为 null。 */
    private fun unplayed(seat: DdzSeat): Int? {
        val now = count[seat] ?: return null
        val lord = landlord ?: return null
        var at = lord
        var played = 0
        for (move in history) {
            if (at == seat) played += move.size
            at = at.next
        }
        return ((if (seat == lord) FIRST else FARMER) - played - now).takeIf { it >= 0 }
    }

    /** 自己这一手出了什么([] 是不出);工具按下去之后马上记。 */
    fun mine(cards: List<String>, jjHandAfterPlay: List<String>? = null) {
        if (broken != null) return
        if (active != DdzSeat.Me) return fail("not_my_turn")
        if (waiting.isNotEmpty()) return fail("unread_before_me")
        record(DdzSeat.Me, cards)
        leftMe = false
        // 补记后闹钟可能还停在右家/左家:我自己这一手已经按下了,不用再等它走到我这里
        awaitMeAfterInfer = false
        // 出完就轮到下家:两家出得太快、闹钟又回到我这里时,才看得出中间那两手
        active = DdzSeat.Me.next
        // JJ 的王炸无人能压，手里还有牌时两家必过。先记下，等新领出画面再给建议。
        if (broken == null && !jjHandAfterPlay.isNullOrEmpty() &&
            DdzSnapshotRecovery.classify(cards)?.kind == DdzSnapshotRecovery.Kind.Rocket) {
            record(DdzSeat.Right, emptyList())
            record(DdzSeat.Left, emptyList())
            handAfterRocket = jjHandAfterPlay.sorted()
            active = DdzSeat.Me
        }
    }

    /** 补记看到的我这一手。已经有记录就核对,对不上算手牌漂移;前一家还没读稳时返回 false,下一帧再来。 */
    internal fun recordMine(move: ObservedMove): Boolean {
        val recorded = (move.since until history.size).firstOrNull { confirmedSeats.getOrNull(it) == DdzSeat.Me }
        if (recorded != null) {
            if (history[recorded].sorted() != move.cards.sorted()) fail(DdzSessionReason.HAND_DRIFT)
            return true
        }
        if (!ready()) return false
        mine(move.cards, move.hand)
        return true
    }

    internal fun confirmRocketLead(table: JjTable, phase: DdzPhase): Boolean {
        if (phase != DdzPhase.Lead || table.handUnsure || table.handRanks.sorted() != handAfterRocket) return false
        handAfterRocket = null
        leftMe = true
        return true
    }

    /** 轮到自己时能不能交给 DouZero:别家的都读到了、历史没断。 */
    fun ready(): Boolean = broken == null && landlord != null && waiting.isEmpty() && active == DdzSeat.Me && !awaitingRocketLead

    /** 默认等队列清空；核对立牌时也可以确认队头已出完的一手。 */
    internal fun nextOpponent(includeWaiting: Boolean = false): DdzSeat? {
        if (broken != null || landlord == null || awaitMeAfterInfer || !includeWaiting && waiting.isNotEmpty()) return null
        return (waiting.firstOrNull()?.first ?: active)?.takeUnless { it == DdzSeat.Me }
    }

    internal fun lastOpponentPlay(seat: DdzSeat): List<String>? = lastPlay[seat]

    internal fun recordHiddenRocket(seat: DdzSeat, counts: Map<DdzSide, Int>, lead: List<String>, hand: List<String>): Boolean {
        if (trickLead() == null) return false
        return recordTrickAndNewLead(seat, listOf("SJ", "BJ"), counts, lead, hand)
    }

    /** 两个立牌必须都和已确认的历史吻合。张数本身不提供点数。 */
    internal fun countsMatchPlay(seat: DdzSeat, size: Int, counts: Map<DdzSide, Int>): Boolean {
        val other = if (seat == DdzSeat.Left) DdzSeat.Right else DdzSeat.Left
        return remainingBeforePlay(seat) - size == counts[sideOf(seat)] && remainingBeforePlay(other) == counts[sideOf(other)]
    }

    internal fun onlyPossibleSingle(rank: String, hand: List<String>): Boolean {
        val unseen = DdzCards.copiesLeft(history.flatten() + hand)
        return unseen.keys.singleOrNull { unseen.getValue(it) > 0 && !illegal(listOf(it)) } == rank
    }

    internal fun recordTrickAndNewLead(
        seat: DdzSeat, cards: List<String>, counts: Map<DdzSide, Int>, lead: List<String>, hand: List<String>,
    ): Boolean {
        if (DdzSnapshotRecovery.classify(lead) == null || !countsMatchPlay(seat, cards.size + lead.size, counts)) return false
        val left = DdzCards.copiesLeft(history.flatten() + hand + cards)
        if (lead.groupingBy { it }.eachCount().any { (rank, n) -> n > left.getOrDefault(rank, 0) }) return false
        if (!recordOpponentPlayAndPasses(seat, cards, hand, history.size)) return false
        record(seat, lead)
        active = seat.next
        return true
    }

    internal fun maskedOpponentPlay(seat: DdzSeat, ranks: List<String>): List<String>? =
        lastPlay[seat]?.takeIf { jjMaskedReads[seat] == ranks }

    /** 压牌只在前面各家都记完时核对，避免拿上一手去筛后面一家。 */
    internal fun jjOpponentPlayIsLegal(seat: DdzSeat, cards: List<String>): Boolean =
        if ((waiting.firstOrNull()?.first ?: active) == seat) !illegal(cards)
        else DdzSnapshotRecovery.classify(cards) != null

    /** 只在读数将被放弃时补超张。原读数仍须符合牌型和出牌顺序。 */
    private fun recoverOvercount(seat: DdzSeat, boxes: List<JjCard>?): List<String>? {
        if (jjBoxes == null || boxes.isNullOrEmpty()) return null
        val ranks = boxes.map { it.rank }
        if (!usablePlay(seat, ranks) || fitsOpponentDeck(ranks) || maskedOpponentPlay(seat, ranks) != null) return null
        val left = DdzCards.copiesLeft(history.flatten() + opponentCheckHand.orEmpty())
        val cards = JjCards.maskExcess(boxes, left)
        jjMaskedReads[seat] = ranks
        return cards
    }

    private fun rememberOpponentBoxes(seat: DdzSeat, seen: DdzSeen) {
        val read = jjBoxes ?: return
        if (seen == DdzSeen.Empty) return
        if (seen == DdzSeen.Pass || lastSeen[seat] == DdzSeen.Pass && (passFrames[seat] ?: 0) >= 2 &&
            (passFrame[seat] ?: -1) < lastAdvanceFrame) {
            jjPendingBoxes -= seat
            return
        }
        val boxes = read(sideOf(seat))
        val ranks = (seen as? DdzSeen.Cards)?.ranks
        if (boxes.isEmpty() || ranks != null && ranks.size != boxes.size ||
            jjRepeatedPlay?.invoke(sideOf(seat), ranks ?: boxes.map { it.rank }) == false) {
            jjPendingBoxes -= seat
            return
        }
        jjPendingBoxes[seat] = if (ranks == null) boxes else boxes.mapIndexed { i, box -> box.copy(rank = ranks[i]) }
    }

    /** 前一家可能在缓存读数之后才记下,补记前再按最新历史核对。 */
    private fun fitsOpponentDeck(cards: List<String>): Boolean {
        val hand = opponentCheckHand ?: return true
        val left = DdzCards.copiesLeft(history.flatten() + hand)
        return cards.groupingBy { it }.eachCount().all { (rank, n) -> n <= left.getOrDefault(rank, 0) }
    }

    /**
     * JJ 的闹钟可能漏掉整轮。调用方已读稳一手牌和两家的不出，这里核对历史、牌规和整副牌，再一起记下。
     * 正常跟踪可能已经记下前几步。只有历史和待确认的座位仍按这轮的顺序排列才补剩下的步骤。
     */
    internal fun recordOpponentPlayAndPasses(seat: DdzSeat, cards: List<String>, hand: List<String>, start: Int): Boolean {
        val seats = listOf(seat, seat.next, seat.next.next)
        val moves = listOf(cards, emptyList(), emptyList())
        val done = history.size - start
        if (landlord == null || broken != null || done !in moves.indices || awaitMeAfterInfer) return false
        if (seats.take(done) != confirmedSeats.drop(start) || moves.take(done) != history.drop(start)) return false
        val pending = seats.drop(done)
        if (waiting.map { it.first } != pending.take(waiting.size) || active != (pending.getOrNull(waiting.size) ?: seat)) return false
        if (done == 0 && (cards.isEmpty() || !usablePlay(seat, cards) || cards.size >= remainingBeforePlay(seat))) return false
        if (hand.size != remainingBeforePlay(DdzSeat.Me) || remainingBeforePlay(seat) <= 0) return false
        val added = if (done == 0) cards else emptyList()
        val used = (history.flatten() + hand + added).groupingBy { it }.eachCount()
        if (used.any { (rank, n) -> rank !in DdzCards.RANKS || n > DdzCards.copies(rank) }) return false
        for (i in done until moves.size) record(seats[i], moves[i])
        active = seat
        waiting.clear()
        lastSeen.clear()
        passFrame.clear()
        passFrames.clear()
        awaitLeader = null
        awaitSawPlay = false
        return true
    }

    internal fun remainingBeforePlay(seat: DdzSeat): Int {
        val dealt = if (seat == landlord) FIRST else FARMER
        return dealt - history.indices.sumOf { i -> if (confirmedSeats[i] == seat) history[i].size else 0 }
    }

    /** 这家最近两帧都一样的剩牌张数;读不到为 null。这一局记不下去了也可能还留着上一次的读数。 */
    internal fun seatCount(seat: DdzSeat): Int? = count[seat]

    /** [cards] 里有没有 [known] 这几张(同点数按张数算,底牌里有对子也一样)。 */
    private fun containsAll(cards: List<String>, known: List<String>): Boolean {
        val left = cards.toMutableList()
        for (card in known) if (!left.remove(card)) return false
        return true
    }

    /**
     * 底牌只在这一局地主定下来、翻开以后读(叫分、翻底牌时画面上还是上一局那三张)。读到的这份还要和
     * 手里的牌、别家已经出过的牌合得起来;合不起来的丢掉,这一局不再重读。
     * 翻开/动画的某一帧可能只认出两张:后面读到完整三张、而且包含先前那两张时换成三张,别整局锁成两张。
     */
    private fun sampleBottom(bottom: () -> List<String>?, hand: () -> List<String>?) {
        if (bottomGaveUp || landlord == null) return
        val cards = bottom() ?: return
        val known = this.bottom
        if (known != null && !(known.size < 3 && cards.size == 3 && containsAll(cards, known))) return
        if (!fitsDeck(cards, hand())) {
            note("bottom_stale=${cards.joinToString("")}")
            return
        }
        this.bottom = cards
        bottomChecked = history.size
        note("bottom=${cards.joinToString("")}")
    }

    /** 别家又出了牌:底牌和手牌、别家出过的牌再对一遍,同一个点数超过 4 张(王超过 1 张)就丢掉,这一局不再重读。 */
    private fun recheckBottom(hand: () -> List<String>?) {
        val cards = bottom ?: return
        if (history.size == bottomChecked) return
        bottomChecked = history.size
        if (fitsDeck(cards, hand())) return
        note("bottom_drop=${cards.joinToString("")}")
        bottom = null
        bottomGaveUp = true
    }

    /**
     * 底牌和已经知道的牌合不合得起来:底牌 + 自己手里的牌 + 别家已经出过的牌,一个点数最多 4 张,王只有 1 张。
     * 自己出过的牌不算:手里读的是此刻剩下的牌,出出去的已经不在里面了。
     * 自己是地主时,底牌本来就在这 20 张手牌里:只看底牌是不是这手牌(或者自己已经打出去的牌)里的,
     * 不再另算一遍——同一张牌数两次会把好底牌当成错的丢掉。[hand] 认不出时为 null,只按别家的出牌核对。
     */
    private fun fitsDeck(cards: List<String>, hand: List<String>?): Boolean {
        if (opponentCheckHand != null) return hand != null && fitsJjBottom(cards, hand)
        if (cards.isEmpty()) return false
        val mine = HashMap<String, Int>()
        hand?.forEach { mine.merge(it, 1, Int::plus) }
        val others = HashMap<String, Int>()
        history.forEachIndexed { index, move ->
            if (confirmedSeats.getOrNull(index) == DdzSeat.Me) {
                // 地主打出去的牌也在自己的 20 张里,底牌可能是其中一张
                if (landlord == DdzSeat.Me) move.forEach { rank -> if (!rank.startsWith(DdzCards.UNKNOWN)) mine.merge(rank, 1, Int::plus) }
                return@forEachIndexed
            }
            move.forEach { rank -> if (!rank.startsWith(DdzCards.UNKNOWN)) others.merge(rank, 1, Int::plus) }
        }
        if (landlord == DdzSeat.Me && hand != null) {
            for (rank in cards) {
                val left = mine[rank] ?: return false
                if (left == 0) return false
                mine[rank] = left - 1
            }
            return true
        }
        val used = HashMap(mine)
        cards.forEach { used.merge(it, 1, Int::plus) }
        others.forEach { (rank, n) -> used.merge(rank, n, Int::plus) }
        return used.all { (rank, n) -> n <= DdzCards.copies(rank) }
    }

    /** JJ 发送前用最新的历史再核一次，可能同一帧刚记下了新牌。 */
    internal fun jjAdvisoryBottom(hand: List<String>): List<String> =
        bottom?.takeIf { fitsJjBottom(it, hand) }.orEmpty()

    /** 动作逐手核过规则。发请求前，再和此刻的手牌及领出/跟牌按钮核对。 */
    internal fun checkJjDecision(hand: List<String>, leading: Boolean) {
        if (leading != (trickLeaderIndex() == null)) return fail("history_phase")
        if (hand.size != remainingBeforePlay(DdzSeat.Me)) return fail(DdzSessionReason.HAND_DRIFT)
        if (DdzSeat.entries.any { remainingBeforePlay(it) <= 0 }) return fail("hand_finished")
        val known = history.flatten().filterNot { it.startsWith(DdzCards.UNKNOWN) } + hand
        if (known.groupingBy { it }.eachCount().any { (rank, n) -> rank !in DdzCards.RANKS || n > DdzCards.copies(rank) }) {
            fail("card_count_mismatch")
        }
    }

    private fun fitsJjBottom(cards: List<String>, hand: List<String>): Boolean {
        val owner = landlord ?: return false
        if (cards.size != 3 || cards.any { it !in DdzCards.RANKS } || hand.size != remainingBeforePlay(DdzSeat.Me)) return false
        val used = (hand + history.flatten()).groupingBy { it }.eachCount()
        if (used.any { (rank, n) -> rank !in DdzCards.RANKS || n > DdzCards.copies(rank) }) return false
        val lordPlayed = history.indices.filter { confirmedSeats[it] == owner }.flatMap { history[it] }
        if (owner == DdzSeat.Me) return containsAll(hand + lordPlayed, cards)

        val spent = lordPlayed.groupingBy { it }.eachCount()
        val unseenBottom = cards.groupingBy { it }.eachCount().mapValues { (rank, n) -> (n - spent.getOrDefault(rank, 0)).coerceAtLeast(0) }
        return unseenBottom.values.sum() <= remainingBeforePlay(owner) &&
            unseenBottom.all { (rank, n) -> used.getOrDefault(rank, 0) + n <= DdzCards.copies(rank) }
    }

    /** Install a complete, already validated visible history without observing a new frame. */
    internal fun restore(landlord: DdzSeat, bottom: List<String>, moves: List<List<String>>, current: DdzSeat = landlord) {
        this.landlord = landlord
        this.bottom = bottom.toList()
        history.clear()
        confirmedSeats.clear()
        history += moves.map { it.toList() }
        active = landlord
        lastPlay.clear()
        jjPendingBoxes.clear()
        jjMaskedReads.clear()
        var actor = landlord
        var leader: DdzSeat? = null
        var passes = 0
        moves.forEach { move ->
            confirmedSeats += actor
            if (move.isEmpty()) {
                passes++
                actor = actor.next
                if (passes == 2) {
                    actor = leader ?: actor
                    leader = null
                    passes = 0
                    lastPlay.clear()
                }
            } else {
                lastPlay[actor] = move.toList()
                leader = actor
                actor = actor.next
                passes = 0
            }
        }
        active = current
        waiting.clear()
        lastSeen.clear()
        passFrame.clear()
        passFrames.clear()
        unsureThisTrick.clear()
        broken = null
        handAfterRocket = null
        leftMe = true
        awaitLeader = null
        awaitSawPlay = false
        awaitMeAfterInfer = false
        firstUnsure = 0
        // 恢复的底牌来自核对过的快照,不再和这里的出牌重对一遍
        bottomChecked = history.size
        bottomGaveUp = false
        steadyFrames.clear()
        steadyFrameNo.clear()
    }

    /** Compare the currently visible opponent play areas with the recovered current trick. */
    internal fun visibleHistoryMatches(read: (DdzSide) -> DdzSeen): Boolean {
        fun matches(seat: DdzSeat, seen: DdzSeen): Boolean {
            val expected = lastPlay[seat] ?: return seen !is DdzSeen.Cards
            return seen is DdzSeen.Cards && seen.ranks == expected
        }
        return matches(DdzSeat.Left, read(DdzSide.Left)) && matches(DdzSeat.Right, read(DdzSide.Right))
    }

    /** 自己在 DouZero 里的位置。 */
    fun seat(): String = landlord?.myRole() ?: "landlord_up"

    internal fun finishedSeat(): DdzSeat? {
        if (landlord == null || broken != null || history.size != confirmedSeats.size) return null
        val left = DdzSeat.entries.associateWith(::remainingBeforePlay)
        if (left.values.any { it < 0 }) return null
        return left.keys.singleOrNull { left[it] == 0 }
    }

    fun fail(reason: String) {
        if (broken != null) return
        broken = reason
        note("fail $reason")
        onBroken?.invoke(reason)
    }

    private fun record(seat: DdzSeat, cards: List<String>) {
        if (broken != null) return
        if (seat != (confirmedSeats.lastOrNull()?.next ?: landlord)) return fail("out_of_turn")
        if (cards.isEmpty() && trickLeaderIndex() == null) return fail("pass_on_lead")
        if (illegal(cards)) return fail("illegal_${seat.name.lowercase()}")
        unsureThisTrick -= seat
        history += cards.toList()
        confirmedSeats += seat
        if (seat == DdzSeat.Me) jjObservedMove = null
        jjPendingBoxes -= seat
        if (cards.isNotEmpty()) {
            lastPlay[seat] = cards.toList()
            if (DdzCards.UNKNOWN !in cards) jjMaskedReads -= seat
        }
        note("${seat.name}=${cards.joinToString("")}")
    }

    /** 这一手就是本轮这家已经出过、还摆在桌上的那一手:不能当成又出了一手。 */
    internal fun samePlayAgain(seat: DdzSeat, cards: List<String>): Boolean {
        if (cards.isEmpty()) return false
        val start = trickStart() ?: return false
        val index = history.indices.lastOrNull { it >= start && history[it].isNotEmpty() && confirmedSeats.getOrNull(it) == seat }
            ?: return false
        return history[index] == cards
    }

    /**
     * 这一轮读到过牌、却一直没记下(张数对不上、不合牌规)。出牌区被清掉以后看到的「不出」是下一轮的,
     * 不能当这一手记,也不能盖掉已经看到的那一手:照旧判漏,这一局交给简单规则。
     */
    private fun sawUnrecordedPlay(seat: DdzSeat): Boolean =
        (lastSeen[seat] as? DdzSeen.Cards)?.ranks?.let { !samePlayAgain(seat, it) } ?: false

    private fun lastNonEmptyWasMine(): Boolean {
        val index = history.indexOfLast { it.isNotEmpty() }
        return index >= 0 && confirmedSeats.getOrNull(index) == DdzSeat.Me
    }

    private fun inferOwnLeadPasses(turn: DdzSeat?, leading: Boolean) {
        if (turn != DdzSeat.Me || !leading || waiting.isEmpty() || waiting.any { it.first == DdzSeat.Me } || !lastNonEmptyWasMine()) return
        while (waiting.isNotEmpty()) {
            val (seat, _) = waiting.removeFirst()
            record(seat, emptyList())
            lastSeen -= seat
        }
    }

    /**
     * 还等着右家的时候,左家亮出一手新牌:右家这一下是不出,只是「不出」没读到(真人桌上有时根本不显示,
     * 有时只闪一帧),窝在右家桌上的牌就整个被略过。这里按「右家不出 + 左家这一手」补记,顺序不变。
     * 只在唯一说得通时补:右家那边不是牌(没出过牌)、左家这手读得准(没有 ?)、不是他上一手还摆着的旧牌、
     * 认得出牌型而且压得过这一轮;张数读得到时还要正好少掉这一手的张数。否则照旧等闹钟、照旧判漏,不猜。
     */
    private fun inferRightPassBeforeLeftPlay(read: (DdzSide) -> DdzSeen): Boolean {
        if (active != DdzSeat.Right || waiting.isNotEmpty()) return false
        // 右家出牌区摆着牌、或者认不准:他可能真的出过牌,不能替他按不出
        val rightSeen = read(DdzSide.Right)
        if (rightSeen != DdzSeen.Empty && rightSeen != DdzSeen.Pass) return false
        val seen = read(DdzSide.Left)
        if (seen !is DdzSeen.Cards) return false
        val cards = seen.ranks
        if (cards.isEmpty() || cards.any { it.startsWith(DdzCards.UNKNOWN) }) return false
        // 出牌区还摆着他上一手:那不是新的一手
        if (cards == lastPlay[DdzSeat.Left]) return false
        // 右家不出,左家这一手只能是压这一轮:认得出牌型,还得压得过
        val lead = trickLead() ?: return false
        val move = DdzSnapshotRecovery.classify(cards) ?: return false
        if (!DdzSnapshotRecovery.beats(lead, move)) return false
        // 张数读得到时,少掉的正好的这一手;对不上就是还没落稳,等他落了再补
        val played = unplayed(DdzSeat.Left)
        if (played != null && played != cards.size) return false
        if (!steady(DdzSeat.Left to cards, if (played == null) settling.steadyFrames else settling.countedFrames)) return false
        record(DdzSeat.Right, emptyList())
        record(DdzSeat.Left, cards)
        lastSeen -= DdzSeat.Left
        active = DdzSeat.Me
        awaitMeAfterInfer = true
        return true
    }

    /**
     * 我领出的这一轮,另外两家这一帧都像不出:至少一家亮着「不出」(证明这一轮已经转完,不是我的按钮还留着),
     * 两家都没读到牌、也没读到过牌、张数没少(见 [passedSince])。
     */
    private fun othersPassedSinceMyLead(read: (DdzSide) -> DdzSeen): Boolean {
        val others = listOf(DdzSeat.Right, DdzSeat.Left)
        return others.any { read(sideOf(it)) == DdzSeen.Pass } && others.all { passedSince(it, read) }
    }

    private fun note(event: String) {
        trace.addLast("$frameNo:$event")
        if (trace.size > TRACE) trace.removeFirst()
    }

    /**
     * 记住这一帧读到的「不出」或牌。闹钟已经走过这家之后才亮出来的牌是下一轮的新一手,不能盖掉
     * 这一轮已经读到的「不出」:否则补记时下一手的牌会记到上一轮的位置上,领出这一手反而被判成
     * 「压不过」卡在队头。牌刚飞过来那一帧像「不出」、下一帧就落稳成真牌(闹钟没动),照旧覆盖;
     * 只闪一帧的「不出」还没读稳,同一轮后来落稳的真牌也照旧覆盖它。
     */
    private fun rememberSeen(seat: DdzSeat, seen: DdzSeen) {
        if (seen is DdzSeen.Cards && jjRepeatedPlay?.invoke(sideOf(seat), seen.ranks) == false) return
        if (lastSeen[seat] == DdzSeen.Pass && seen is DdzSeen.Cards && (passFrames[seat] ?: 0) >= 2 &&
            (passFrame[seat] ?: -1) < lastAdvanceFrame) return
        lastSeen[seat] = seen
        if (seen == DdzSeen.Pass) {
            passFrames[seat] = when (passFrame[seat]) {
                frameNo -> passFrames[seat] ?: 1
                frameNo - 1 -> (passFrames[seat] ?: 1) + 1
                else -> 1
            }
            passFrame[seat] = frameNo
        } else {
            passFrame -= seat
            passFrames -= seat
        }
    }

    private fun resolve(read: (DdzSide) -> DdzSeen, jjCounts: Map<DdzSide, Int>?) {
        // 队头还没读稳,后面几家却已经出过了:先记住他们的读数,等排到队头再记(见下面的 seen_then_cleared)
        for ((seat, _) in waiting.drop(1)) {
            if (seat == DdzSeat.Me) continue
            // 不补 ?:前面几家还没记,[trickLead] 是旧的那一手,拿它筛补法会把几种都行的错当成只有一种
            val seen = rememberUnsure(seat, read(sideOf(seat)))
            rememberOpponentBoxes(seat, seen)
            val guessed = seen is DdzSeen.Cards && seat != landlord && seen.ranks.any { it.startsWith(DdzCards.UNKNOWN) }
            // 出牌区还摆着他自己上一手:那是「不出」,不是又出了一手
            val oldPlay = seen is DdzSeen.Cards && seen.ranks == lastPlay[seat]
            if (!oldPlay && (seen == DdzSeen.Pass || (seen is DdzSeen.Cards && !guessed))) rememberSeen(seat, seen)
        }
        while (waiting.isNotEmpty()) {
            val (seat, tries) = waiting.first()
            if (seat == DdzSeat.Me) {
                if (!recordWaitingMine()) return
                waiting.removeFirst()
                continue
            }
            val raw = rememberUnsure(seat, read(sideOf(seat)))
            rememberOpponentBoxes(seat, raw)
            val seen = if (raw is DdzSeen.Cards) filledUnknown(raw.ranks) ?: raw else raw
            // 只有地主的牌压着绶带;农民的牌带着猜的那一张就是没认准
            val guessed = seen is DdzSeen.Cards && seat != landlord && seen.ranks.any { it.startsWith(DdzCards.UNKNOWN) } &&
                !(jjMaskedReads.containsKey(seat) && seen.ranks == lastPlay[seat])
            // 剩的张数说这家出了几张:读到的张数对不上(还叠着、还没落下)、或者明明出了牌却像「不出」,都再等等
            val played = unplayed(seat)
            if ((seen == DdzSeen.Pass && !sawUnrecordedPlay(seat)) || (seen is DdzSeen.Cards && !guessed)) rememberSeen(seat, seen)
            // 读到的这一手不合牌规(单张压三带一之类,多半是认错了):不记,和「认不准」一样再等几帧
            val lastCards = (lastSeen[seat] as? DdzSeen.Cards)?.ranks
            val candidate = when {
                seen is DdzSeen.Cards && !guessed -> seen.ranks
                seen == DdzSeen.Empty && lastCards != null && (played == null || played == lastCards.size) -> lastCards
                else -> null
            }
            // 还摆着的旧牌已算在历史里,只在要记成新的一手时核对副牌张数。
            val breaksRules = candidate != null && ((candidate != lastPlay[seat] && illegal(candidate)) ||
                (!fitsOpponentDeck(candidate) && !samePlayAgain(seat, candidate)))
            val recovered = if ((tries <= 1 || jjRetriesExpired) && (breaksRules || seen == DdzSeen.Unsure ||
                    seen == DdzSeen.Empty && candidate == null)) {
                recoverOvercount(seat, jjPendingBoxes[seat])
            } else null
            when {
                recovered != null -> record(seat, recovered)
                breaksRules -> {
                    if (tries <= 1) return fail("illegal_${seat.name.lowercase()}")
                    waiting[0] = seat to tries - 1
                    return
                }
                seen is DdzSeen.Cards && !guessed && (played == null || played == seen.ranks.size) -> {
                    if (samePlayAgain(seat, seen.ranks)) {
                        // 出牌区还摆着他这一轮已经出过的那一手:不是又出了一手,是「不出」
                        if (!steady(seat to "old_play")) return
                        record(seat, emptyList())
                    } else {
                        // 地主最后一张的 ? 后面猜的点数一帧一个样:比稳不稳时只看 ?,不看猜的;照着猜的补出来的也不算
                        val key = DdzSeen.Cards((raw as? DdzSeen.Cards)?.ranks?.map { if (it.startsWith(DdzCards.UNKNOWN)) DdzCards.UNKNOWN else it } ?: seen.ranks)
                        // 新领出或等到决策期限时，用两个立牌和连续读到的点数确认。
                        val counted = jjCounts != null && (jjRetriesExpired || trickLeaderIndex() == null) &&
                            countsMatchPlay(seat, seen.ranks.size, jjCounts) &&
                            jjRepeatedPlay?.invoke(sideOf(seat), seen.ranks) == true && seen.ranks.all { it in DdzCards.RANKS } &&
                            !illegal(seen.ranks)
                        if (!counted && !steady(seat to key, if (played == null) settling.steadyFrames else settling.countedFrames)) return
                        record(seat, seen.ranks)
                    }
                }
                // 「不出」也一样:飞过来的牌缩在头像边上那一下,也会落在「不出」那一条里。
                // 这一轮读到过牌、却一直没记下时,清桌以后亮出来的「不出」是下一轮的,不能拿来记这一手
                seen == DdzSeen.Pass && (played == null || played == 0) && !sawUnrecordedPlay(seat) -> {
                    if (!steady(seat to seen)) return
                    record(seat, emptyList())
                }
                // 读到过「不出」或一手牌、之后出牌区一直空着(没有别的牌落下来):字被清掉、或这一手认不出了,
                // 还是读到的那一手。认错了 DouZero 按牌规核对会报 history_mismatch,不会照着出牌
                seen == DdzSeen.Empty && lastSeen[seat] != null &&
                    (played == null || played == ((lastSeen[seat] as? DdzSeen.Cards)?.ranks?.size ?: 0)) -> {
                    if (!steady(seat to "seen_then_cleared")) return
                    val cards = (lastSeen[seat] as? DdzSeen.Cards)?.ranks ?: emptyList()
                    // 清掉的还是这一轮已经出过的那一手:不是新的一手,是「不出」
                    record(seat, if (samePlayAgain(seat, cards)) emptyList() else cards)
                }
                // 张数没少、出牌区好一阵都空着或者还摆着他上一手:是「不出」。字被清桌(炸弹、新一轮)抹掉了,
                // 或者管不了王时游戏替他不出,桌上留着他上一手
                played == 0 && tries <= settling.maxUnconfirmedFrames - PASS_BY_COUNT &&
                    (seen == DdzSeen.Empty || seen == DdzSeen.Unsure || (seen is DdzSeen.Cards && seen.ranks == lastPlay[seat])) -> {
                    if (!steady(seat to "count_pass")) return
                    record(seat, emptyList())
                }
                // 牌还在飞过来(空着,或者正在落下认不准):下一帧再读,读几次还不行才算漏了、认不准
                else -> {
                    if (tries <= 1) return fail("${if (seen == DdzSeen.Empty) "unread" else "unsure"}_${seat.name.lowercase()}")
                    waiting[0] = seat to tries - 1
                    return
                }
            }
            waiting.removeFirst()
            lastSeen -= seat
        }
        val move = jjObservedMove
        if (move != null && ready()) mine(move.cards, move.hand)
    }

    /**
     * 一手只带一张 ?:把手机猜的点数挨个换上去,只有一种换法既合牌规、又压得住这一轮时才认这一手。
     * 农民出的牌没有绶带,以前带着 ? 只能干等到 unsure_* 停掉整局;可猜的几个点数常常只有一个凑得成牌型
     * (如 [2, ?2,5,3] 只有 2 是一对)。几种都说得通就仍走原来的路:农民接着等,地主的 ? 交给 DouZero 补。
     * 只试手机猜的点数,不自造;已经记下的出牌里这个点数用满了的也不补。[classify] 和 [beats] 就是 #40 那道判罚。
     */
    private fun filledUnknown(ranks: List<String>): DdzSeen.Cards? {
        val unknown = ranks.indices.filter { ranks[it].startsWith(DdzCards.UNKNOWN) }
        if (unknown.size != 1) return null
        val at = unknown.single()
        val guesses = ranks[at].removePrefix(DdzCards.UNKNOWN).split(",").filter { it in DdzCards.RANKS }.distinct()
        val lead = trickLead()
        val options = guesses.mapNotNull { guess ->
            val filled = ranks.toMutableList().also { it[at] = guess }
            val move = DdzSnapshotRecovery.classify(filled) ?: return@mapNotNull null
            if (lead != null && !DdzSnapshotRecovery.beats(lead, move)) return@mapNotNull null
            filled.takeIf { copiesLeft(it, at) }
        }
        return options.singleOrNull()?.let { DdzSeen.Cards(it) }
    }

    /** 这一手加上已经记下的出牌,这个点数没超过一副牌里的张数(王只有一张);手牌不在 tracker 里,不细算。 */
    private fun copiesLeft(filled: List<String>, at: Int): Boolean {
        val rank = filled[at]
        val used = filled.count { it == rank } + history.sumOf { move -> move.count { it == rank } }
        return used <= DdzCards.copies(rank)
    }

    /**
     * 同一家同一个读数连着 [settling.steadyFrames] 帧才算数:几张牌飞过来时先叠成一摞,只看得到最上面那张(7773 读成 3)。
     * 算数后从头数,下一家从这一帧起数。
     */
    private fun steady(key: Any, frames: Int = settling.steadyFrames): Boolean {
        val last = steadyFrameNo[key]
        val count = when (last) {
            frameNo -> steadyFrames[key] ?: 0
            frameNo - 1 -> (steadyFrames[key] ?: 0) + 1
            // 上一帧没见到这个 key:不连着,从这一帧重新数
            else -> 1
        }
        steadyFrameNo[key] = frameNo
        if (count < frames) { steadyFrames[key] = count; return false }
        steadyFrames -= key
        steadyFrameNo -= key
        return true
    }

    /** 这一手读到的牌合不合牌规:不是牌型,或者跟牌压不过这一轮还没人管的那手。带 ? 的没认准,不判。 */
    private fun illegal(cards: List<String>): Boolean {
        if (cards.isEmpty() || cards.any { it.startsWith(DdzCards.UNKNOWN) }) return false
        val move = DdzSnapshotRecovery.classify(cards) ?: return true
        val lead = trickLead() ?: return false
        return !DdzSnapshotRecovery.beats(lead, move)
    }

    /** 只核对当前要压的牌，以前认不准的点数不影响这一轮。 */
    private fun trickLead(): DdzSnapshotRecovery.Move? =
        trickLeaderIndex()?.let { DdzSnapshotRecovery.classify(history[it]) }

    private fun recordWaitingMine(): Boolean {
        val move = jjObservedMove
        if (move == null && !mayPass()) return false
        record(DdzSeat.Me, move?.cards.orEmpty())
        return true
    }

    private fun mayPass(cards: List<String>? = trickLeaderIndex()?.let(history::get)): Boolean =
        jjObservedMove?.cards?.isEmpty() ?: (jjCanRecordMyPass?.let { check -> cards != null && check(cards) } ?: true)

    private fun seatOf(side: DdzSide) = if (side == DdzSide.Left) DdzSeat.Left else DdzSeat.Right

    private companion object {
        const val FIRST = 20
        const val FARMER = 17
        /** 张数没少、出牌区空了这么多帧才按张数算不出。 */
        const val PASS_BY_COUNT = 4
        const val TRACE = 24
    }
}
