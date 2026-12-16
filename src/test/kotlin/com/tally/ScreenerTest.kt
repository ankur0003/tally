package com.tally

import com.tally.market.KiteTicker
import com.tally.screener.Bar
import com.tally.screener.Screener
import com.tally.screener.SetupBacktest
import com.tally.screener.Setups
import com.tally.util.IST
import java.nio.ByteBuffer
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScreenerTest {
    @Test
    fun `parses full-mode stock packet and index packet`() {
        val full = ByteBuffer.allocate(184)
        full.putInt(0, 408065)            // token (segment byte 1 = NSE)
        full.putInt(4, 150_025)           // ltp 1500.25
        full.putInt(16, 1_234_567)        // volume
        full.putInt(28, 149_000); full.putInt(32, 151_000); full.putInt(36, 148_500); full.putInt(40, 148_000)
        full.putInt(48, 98_765)           // OI
        val index = ByteBuffer.allocate(28)
        index.putInt(0, 256265)
        index.putInt(4, 2_534_965)        // 25349.65
        index.putInt(20, 2_500_000)       // prev close 25000

        val msg = ByteBuffer.allocate(2 + 2 + 184 + 2 + 28)
        msg.putShort(2); msg.putShort(184); msg.put(full.array()); msg.putShort(28); msg.put(index.array())
        val ticks = KiteTicker.parse(msg.array(), now = 1L)

        assertEquals(2, ticks.size)
        val s = ticks[0]
        assertEquals(408065, s.token)
        assertEquals(1500.25, s.ltp)
        assertEquals(1_234_567, s.volume)
        assertEquals(1480.0, s.close)
        assertEquals(98_765, s.oi)
        val i = ticks[1]
        assertEquals(25349.65, i.ltp)
        assertEquals(25000.0, i.close)
        assertNull(i.volume)
    }

    @Test
    fun `heartbeat is ignored`() {
        assertTrue(KiteTicker.parse(byteArrayOf(0)).isEmpty())
    }

    @Test
    fun `futures flow classification`() {
        assertEquals("LONG_BUILDUP", Screener.flowOf(1.2, 4.0))
        assertEquals("SHORT_BUILDUP", Screener.flowOf(-1.2, 4.0))
        assertEquals("SHORT_COVERING", Screener.flowOf(1.2, -3.0))
        assertEquals("LONG_UNWINDING", Screener.flowOf(-1.2, -3.0))
        assertEquals("NEUTRAL", Screener.flowOf(1.2, 0.4))
        assertEquals("NEUTRAL", Screener.flowOf(1.2, null))
    }

    /** Yesterday drifting, today a floor at 1000 tested three times, then a strong green bar off it at ~11:30. */
    private fun floorDay(): List<Bar> {
        val bars = mutableListOf<Bar>()
        val d0 = LocalDate.of(2026, 11, 25)
        fun at(d: LocalDate, k: Int) = ZonedDateTime.of(d, LocalTime.of(9, 15).plusMinutes(5L * k), IST)
        for (k in 0 until 75) {
            val c = 1010.0 + (if (k % 2 == 0) 1.0 else -1.0)
            bars += Bar(at(d0, k), c, c + 2, c - 2, c, 1000)
        }
        val d1 = d0.plusDays(1)
        val pattern = listOf(1012.0, 1008.0, 1004.0, 1002.0, 1001.0, 1001.5, 1003.0, 1002.0, 1001.0, 1001.6,
            1003.5, 1003.0, 1002.0, 1001.2, 1002.5, 1003.0, 1002.5, 1002.0, 1001.4, 1002.0, 1003.0, 1002.5, 1001.8, 1002.2, 1002.0)
        pattern.forEachIndexed { k, c ->
            val low = if (c < 1001.7) 1000.0 else c - 1.2
            bars += Bar(at(d1, k), c + 0.3, c + 1.2, low, c, 1000)
        }
        val k = pattern.size
        bars += Bar(at(d1, k), 1002.0, 1004.0, 1001.8, 1003.8, 2500) // closes away from the floor
        return bars
    }

    @Test
    fun `detects a floor bounce with structural stop and 2R target`() {
        val bars = floorDay()
        val s = Setups.detect(bars, bars.lastIndex, rsPct = 0.5, p = Setups.Params(start = LocalTime.of(9, 30)))
        assertNotNull(s)
        assertEquals("LONG", s.action)
        assertTrue(s.stop < 1000.0, "stop below the floor: ${s.stop}")
        assertEquals(s.entry + 2 * (s.entry - s.stop), s.target, 0.02)
    }

    @Test
    fun `no long setup on a laggard or outside the time window`() {
        val bars = floorDay()
        assertNull(Setups.detect(bars, bars.lastIndex, rsPct = -0.8, p = Setups.Params(start = LocalTime.of(9, 30)))?.takeIf { it.action == "LONG" })
        assertNull(Setups.detect(bars, bars.lastIndex, rsPct = 0.5, p = Setups.Params(start = LocalTime.of(12, 0))))
    }

    @Test
    fun `backtest resolves trades and reports R`() {
        val bars = floorDay().toMutableList()
        val last = bars.last()
        // Price then runs up through the target.
        for (k in 1..6) {
            val c = last.close + k * 1.5
            bars += Bar(last.time.plusMinutes(5L * k), c - 1, c + 0.5, c - 1.2, c, 1500)
        }
        val res = SetupBacktest.run(mapOf("TEST" to bars), null, Setups.Params(start = LocalTime.of(9, 30)))
        assertTrue(res.trades >= 1)
        res.recent.forEach { t ->
            when (t.outcome) {
                "STOP" -> assertEquals(-1.0, t.r, 0.01)
                "TARGET" -> assertEquals(2.0, t.r, 0.01)
                else -> assertTrue(t.r > -1.0 && t.r < 2.0)
            }
        }
        // One trade at a time: entries never overlap.
        assertEquals(res.recent.size, res.recent.map { it.time }.distinct().size)
    }
}
