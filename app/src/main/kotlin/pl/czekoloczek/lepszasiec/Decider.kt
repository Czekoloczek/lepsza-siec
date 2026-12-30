package pl.czekoloczek.lepszasiec

enum class Link { WIFI, CELL;
    val other get() = if (this == WIFI) CELL else WIFI
}

/** One measurement. [rttMs] is null when it failed; [kbps] is null when the speed was not measured. */
data class Sample(val rttMs: Int?, val kbps: Int? = null)

/** Recent measurements of one link, turned into one number that can be compared: how long a typical page would take. */
class LinkStats {
    private val rtts = ArrayDeque<Int>()
    private val oks = ArrayDeque<Boolean>()
    private val speeds = ArrayDeque<Pair<Long, Int>>()
    var failuresInRow = 0
        private set

    fun clear() { rtts.clear(); oks.clear(); speeds.clear(); failuresInRow = 0 }

    fun add(sample: Sample, now: Long) {
        oks.addLast(sample.rttMs != null)
        if (oks.size > 8) oks.removeFirst()
        if (sample.rttMs == null) { failuresInRow++; return }
        failuresInRow = 0
        rtts.addLast(sample.rttMs)
        if (rtts.size > 3) rtts.removeFirst()
        sample.kbps?.let {
            speeds.addLast(now to it)
            if (speeds.size > 3) speeds.removeFirst()
        }
    }

    val rttMs get() = median(rtts)
    val lossPercent get() = if (oks.isEmpty()) null else oks.count { !it } * 100 / oks.size
    val dead get() = failuresInRow >= DEAD_AFTER
    val measured get() = oks.isNotEmpty()

    /** Old speeds say nothing about a moving train. */
    fun kbps(now: Long): Int? = median(speeds.filter { now - it.first <= SPEED_VALID_MS }.map { it.second })

    /** Milliseconds; infinite when the link does not answer, null when nothing is known yet. */
    fun pageMs(now: Long, useSpeed: Boolean): Double? {
        if (dead) return Double.POSITIVE_INFINITY
        val rtt = rttMs ?: return null
        val speed = if (useSpeed) kbps(now) else null
        val download = if (speed == null) 0.0 else PAGE_KB * 8.0 * 1000 / speed.coerceAtLeast(1)
        return (ROUND_TRIPS * rtt + download) * (1 + 3.0 * (lossPercent ?: 0) / 100)
    }

    companion object {
        const val DEAD_AFTER = 2
        const val SPEED_VALID_MS = 5 * 60_000L
        private const val PAGE_KB = 400
        private const val ROUND_TRIPS = 4

        fun median(values: Collection<Int>): Int? = if (values.isEmpty()) null else values.sorted()[values.size / 2]
    }
}

/**
 * Chooses the link. Mobile data costs money, so it has to be clearly better to be chosen. A link that stopped answering
 * is left at once, a clearly worse one after [ROUNDS] rounds in a row.
 *
 * Coming back to a Wi-Fi that is merely good enough only saves data, so it has to stay good for [patience] first. On a
 * train it often is good for a minute; each return that did not last doubles the patience, one that lasted resets it.
 */
class Decider {
    var current = Link.WIFI
        private set
    private var streak = 0
    private var bothDead = 0
    private var switchedAt = Long.MIN_VALUE / 2
    private var goodSince: Long? = null
    private var patience = PATIENCE_MS

    data class Verdict(val link: Link, val reason: String)

    /** Costs as in [LinkStats.pageMs]; null means unknown. [Verdict] is returned only when the link changes. */
    fun round(now: Long, wifi: Double?, cell: Double?, wifiPresent: Boolean, cellPresent: Boolean): Verdict? {
        val want = when {
            !wifiPresent && cellPresent -> {
                val verdict = change(Link.CELL, now, "nie ma Wi-Fi")
                goodSince = null
                patience = PATIENCE_MS // the next Wi-Fi may be a different one
                return verdict
            }
            !cellPresent -> return change(Link.WIFI, now, "dane komórkowe niedostępne")
            wifi == null || cell == null -> { streak = 0; goodSince = null; return null }
            wifi.isInfinite() && cell.isInfinite() -> {
                // Nothing to compare. Wi-Fi means here that Android chooses, so nobody is kept on mobile data for nothing.
                streak = 0
                goodSince = null
                return if (++bothDead < ROUNDS) null else change(Link.WIFI, now, "żadna sieć nie odpowiada, wybiera Android")
            }
            current == Link.WIFI && wifi.isInfinite() -> return change(Link.CELL, now, "Wi-Fi nie odpowiada")
            current == Link.CELL && cell.isInfinite() -> return change(Link.WIFI, now, "dane komórkowe nie odpowiadają")
            current == Link.WIFI -> cell < wifi * CELL_BETTER && wifi - cell > MIN_GAIN_MS
            else -> wifi < cell * WIFI_BETTER
        }
        bothDead = 0
        streak = if (want) streak + 1 else 0
        val goodEnough = current == Link.CELL && (wifi < cell * WIFI_AS_GOOD || wifi < GOOD_ENOUGH_MS)
        goodSince = if (goodEnough) goodSince ?: now else null
        if (now - switchedAt < MIN_STAY_MS) return null
        if (streak >= ROUNDS) return change(current.other, now, "${if (current == Link.WIFI) "dane komórkowe" else "Wi-Fi"} wyraźnie lepsze")
        if (goodSince?.let { now - it >= patience } != true) return null
        return change(Link.WIFI, now, "Wi-Fi wystarcza od ${patience / 60_000} min")
    }

    fun force(link: Link, now: Long) { change(link, now, "") }

    private fun change(link: Link, now: Long, reason: String): Verdict? {
        streak = 0
        bothDead = 0
        if (link == current) return null
        goodSince = null
        if (link == Link.CELL) patience = if (now - switchedAt >= LASTED_MS) PATIENCE_MS else minOf(patience * 2, MAX_PATIENCE_MS)
        current = link
        switchedAt = now
        return Verdict(link, reason)
    }

    companion object {
        const val ROUNDS = 3
        const val MIN_STAY_MS = 45_000L
        const val CELL_BETTER = 0.6
        const val WIFI_BETTER = 0.7
        const val WIFI_AS_GOOD = 1.15
        const val MIN_GAIN_MS = 300.0
        const val GOOD_ENOUGH_MS = 600.0
        const val PATIENCE_MS = 2 * 60_000L
        const val MAX_PATIENCE_MS = 16 * 60_000L
        const val LASTED_MS = 10 * 60_000L
    }
}
