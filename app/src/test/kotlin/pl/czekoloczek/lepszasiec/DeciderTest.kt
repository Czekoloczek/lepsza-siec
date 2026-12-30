package pl.czekoloczek.lepszasiec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeciderTest {
    private var now = 0L
    private fun Decider.step(wifi: Double?, cell: Double?, w: Boolean = true, c: Boolean = true): Decider.Verdict? {
        now += 10_000
        return round(now, wifi, cell, w, c)
    }

    @Test fun clearlyBetterMobileDataNeedsThreeRounds() {
        val d = Decider()
        assertNull(d.step(5000.0, 800.0))
        assertNull(d.step(5000.0, 800.0))
        assertEquals(Link.CELL, d.step(5000.0, 800.0)?.link)
    }

    @Test fun oneBadRoundDoesNotSwitch() {
        val d = Decider()
        repeat(20) {
            assertNull(d.step(5000.0, 800.0))
            assertNull(d.step(5000.0, 800.0))
            assertNull(d.step(700.0, 800.0))
        }
    }

    @Test fun slightlyBetterMobileDataIsNotWorthTheMoney() {
        val d = Decider()
        repeat(20) { assertNull(d.step(1000.0, 800.0)) }
        repeat(20) { assertNull(d.step(400.0, 150.0)) }
    }

    @Test fun deadWifiIsLeftAtOnceAndWifiComesBack() {
        val d = Decider()
        assertEquals(Link.CELL, d.step(Double.POSITIVE_INFINITY, 900.0)?.link)
        val back = (1..20).firstOrNull { d.step(900.0, 900.0) != null }
        assertEquals("about as good, so it has to last two minutes", 13, back)
        assertEquals(Link.WIFI, d.current)
    }

    @Test fun badMobileDataIsLeftSoon() {
        val d = Decider()
        repeat(3) { d.step(5000.0, 800.0) }
        assertEquals(Link.CELL, d.current)
        repeat(6) { assertNull(d.step(1000.0, 800.0)) }
        val back = (1..10).firstOrNull { d.step(1000.0, 3400.0) != null }
        assertEquals("clearly worse mobile data does not wait two minutes", 3, back)
    }

    /** What the journal from a train showed: Wi-Fi good for a minute or so, then slow again, mobile data good all the time. */
    @Test fun wifiThatIsGoodForAMinuteIsNotWorthReturningTo() {
        val d = Decider()
        var switches = 0
        repeat(360) { i -> if (d.step(if (i % 18 < 8) 500.0 else 900.0, 400.0) != null) switches++ }
        assertEquals(1, switches)
        assertEquals(Link.CELL, d.current)
    }

    @Test fun returnsThatDoNotLastBecomeRarer() {
        val d = Decider()
        val stays = ArrayList<Long>()
        var since = 0L
        repeat(6 * 60 * 3) {
            // Good for as long as it takes to come back, and slow right after that.
            val verdict = d.step(if (d.current == Link.CELL) 500.0 else 900.0, 400.0) ?: return@repeat
            if (verdict.link == Link.WIFI) stays += (now - since) / 60_000
            since = now
        }
        assertEquals(listOf(2L, 4L, 8L, 16L, 16L), stays.take(5))
        // A return that lasts brings the patience back.
        while (d.current == Link.CELL) d.step(500.0, 400.0)
        repeat(70) { d.step(500.0, 400.0) }
        while (d.current == Link.WIFI) d.step(900.0, 400.0)
        assertEquals(13, (1..200).first { d.step(500.0, 400.0) != null })
    }

    @Test fun anotherWifiGetsAFreshStart() {
        val d = Decider()
        repeat(3) {
            while (d.current == Link.WIFI) d.step(900.0, 400.0)
            while (d.current == Link.CELL) d.step(500.0, 400.0)
        }
        d.step(null, 400.0, w = false)
        assertEquals(13, (1..200).first { d.step(100.0, 120.0) != null })
    }

    @Test fun bothDeadStays() {
        val d = Decider()
        repeat(5) { assertNull(d.step(Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY)) }
        assertEquals(Link.WIFI, d.current)
    }

    @Test fun nobodyIsLeftOnMobileDataWhenNothingAnswers() {
        val d = Decider()
        assertEquals(Link.CELL, d.step(null, null, w = false)?.link)
        assertNull("not measured yet", d.step(null, Double.POSITIVE_INFINITY))
        val back = (1..5).firstOrNull { d.step(Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY) != null }
        assertEquals(3, back)
        assertEquals(Link.WIFI, d.current)
    }

    @Test fun missingNetworks() {
        val d = Decider()
        assertEquals(Link.CELL, d.step(null, 900.0, w = false)?.link)
        assertNull(d.step(null, null, w = false))
        assertEquals("roaming or the daily limit takes mobile data away", Link.WIFI, d.step(9000.0, null, c = false)?.link)
    }

    @Test fun wobblingLinksDoNotFlap() {
        val d = Decider()
        var switches = 0
        repeat(360) { i -> if (d.step(if (i % 7 < 4) 3000.0 else 900.0, 1000.0) != null) switches++ }
        assertTrue("$switches switches in an hour", switches <= 1)
    }

    @Test fun pageTime() {
        val s = LinkStats()
        assertNull(s.pageMs(0, true))
        repeat(5) { s.add(Sample(100, 8000), 0) }
        assertEquals(800.0, s.pageMs(0, true)!!, 1.0)
        assertEquals(400.0, s.pageMs(0, false)!!, 1.0)
        assertEquals("old speed is forgotten", 400.0, s.pageMs(LinkStats.SPEED_VALID_MS + 1, true)!!, 1.0)
        s.add(Sample(null), 0)
        assertTrue("loss makes it worse", s.pageMs(0, true)!! > 800)
        s.add(Sample(null), 0)
        assertTrue(s.pageMs(0, true)!!.isInfinite())
        s.add(Sample(100), 0)
        assertTrue(!s.pageMs(0, true)!!.isInfinite())
    }
}
