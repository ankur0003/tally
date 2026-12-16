package com.tally.screener

import com.tally.strategy.Indicators
import kotlinx.serialization.Serializable
import java.time.LocalTime
import java.time.ZonedDateTime
import kotlin.math.abs

/** One completed price bar. */
data class Bar(val time: ZonedDateTime, val open: Double, val high: Double, val low: Double, val close: Double, val volume: Long)

/** A rule-based trade setup on the underlying: enter near [entry], stop at [stop], target at [target]. */
@Serializable
data class Setup(
    val kind: String,
    val action: String,
    val entry: Double,
    val stop: Double,
    val target: Double,
    val reason: String,
) {
    val risk get() = abs(entry - stop)
}

/**
 * Chart setups on completed 5-minute bars. Pure functions with no I/O, so the live screener and the backtester
 * run exactly the same code. Every setup has a structural stop and a 2R target, and needs room to run.
 *
 *  - FLOOR_BOUNCE / CEILING_REJECT: a level tested 3+ times today holds and the last bar turns away from it.
 *  - BOX_BREAK: a tight 1-2 hour range breaks on a completed bar with above-average volume.
 *  - TREND_PULLBACK: in a clean 5m trend, price dips to the EMA21 and the last bar resumes the trend.
 */
object Setups {
    data class Params(
        val start: LocalTime = LocalTime.of(10, 0),
        val end: LocalTime = LocalTime.of(14, 0),
        val rewardR: Double = 2.0,
        /** Skip dead tape: 5m ATR must be at least this % of price. */
        val minAtrPct: Double = 0.08,
    )

    /**
     * Evaluates the bar at [i] (must be completed). [rsPct] is the underlying's day change minus NIFTY's, when
     * known: longs need it >= 0 and shorts <= 0, so the bot trades leaders up and laggards down.
     */
    fun detect(bars: List<Bar>, i: Int, rsPct: Double?, p: Params = Params()): Setup? = detect(Series(bars), i, rsPct, p)

    /** Indicators computed once over a bar list, so a backtest can call [detect] on every bar cheaply. */
    class Series(val bars: List<Bar>) {
        private val closes = bars.map { it.close }
        val ema9 = Indicators.ema(closes, 9)
        val ema21 = Indicators.ema(closes, 21)
        val rsi = Indicators.rsi(closes, 14)
        val atr = Indicators.atr(bars.map { it.high }, bars.map { it.low }, closes, 14)
    }

    fun detect(series: Series, i: Int, rsPct: Double?, p: Params = Params()): Setup? {
        val bars = series.bars
        if (i < 30 || i >= bars.size) return null
        val bar = bars[i]
        val t = bar.time.toLocalTime().plusMinutes(5) // the bar's close
        if (t.isBefore(p.start) || t.isAfter(p.end)) return null
        val day = bar.time.toLocalDate()
        val dayStart = (i downTo 0).takeWhile { bars[it].time.toLocalDate() == day }.last()
        if (i - dayStart < 6) return null // let the first 30 minutes settle

        val ema9 = series.ema9
        val ema21 = series.ema21
        val rsi = series.rsi[i]
        val atr = series.atr[i]
        if (atr.isNaN() || rsi.isNaN() || atr / bar.close * 100 < p.minAtrPct) return null

        val today = bars.subList(dayStart, i + 1)
        val dayHigh = today.maxOf { it.high }
        val dayLow = today.minOf { it.low }
        val longOk = (rsPct == null || rsPct >= 0) && rsi < 75
        val shortOk = (rsPct == null || rsPct <= 0) && rsi > 25
        val ctx = Ctx(bars, i, dayStart, atr, ema9, ema21, rsi, dayHigh, dayLow, p)

        return listOfNotNull(
            if (longOk) floorBounce(ctx, long = true) else null,
            if (shortOk) floorBounce(ctx, long = false) else null,
            if (longOk) boxBreak(ctx, long = true) else null,
            if (shortOk) boxBreak(ctx, long = false) else null,
            if (longOk) trendPullback(ctx, long = true) else null,
            if (shortOk) trendPullback(ctx, long = false) else null,
        ).firstOrNull()
    }

    private class Ctx(
        val bars: List<Bar>, val i: Int, val dayStart: Int, val atr: Double, val ema9: DoubleArray, val ema21: DoubleArray,
        val rsi: Double, val dayHigh: Double, val dayLow: Double, val p: Params,
    ) {
        val bar get() = bars[i]
    }

    /** Builds the setup if risk is sane (0.6-2.5 ATR) and there's at least 1R of room to the day's extreme. */
    private fun make(c: Ctx, kind: String, long: Boolean, stop: Double, why: String): Setup? {
        val entry = c.bar.close
        val risk = if (long) entry - stop else stop - entry
        if (risk < 0.6 * c.atr || risk > 2.5 * c.atr) return null
        val room = if (long) c.dayHigh - entry else entry - c.dayLow
        val atExtreme = room < 0.2 * c.atr // already at the day high/low: a breakout, not a ceiling
        if (!atExtreme && room < risk) return null
        val target = if (long) entry + c.p.rewardR * risk else entry - c.p.rewardR * risk
        val reason = "%s: %s Entry %.2f, stop %.2f (%.1f ATR), target %.2f (%.0fR). 5m ATR %.2f, RSI %.0f, EMA9 %.2f / EMA21 %.2f.".format(
            kind, why, entry, stop, risk / c.atr, target, c.p.rewardR, c.atr, c.rsi, c.ema9[c.i], c.ema21[c.i],
        )
        return Setup(kind, if (long) "LONG" else "SHORT", r2(entry), r2(stop), r2(target), reason)
    }

    private fun floorBounce(c: Ctx, long: Boolean): Setup? {
        val from = maxOf(c.dayStart, c.i - 18)
        val window = c.bars.subList(from, c.i) // excludes the trigger bar
        if (window.size < 8) return null
        val level = if (long) window.minOf { it.low } else window.maxOf { it.high }
        val touches = window.count { if (long) it.low <= level + 0.3 * c.atr else it.high >= level - 0.3 * c.atr }
        if (touches < 3) return null
        val b = c.bar
        val away = if (long) b.close - level else level - b.close
        val turned = if (long) b.close > b.open && b.close > c.ema9[c.i] else b.close < b.open && b.close < c.ema9[c.i]
        if (!turned || away < 0.5 * c.atr || away > 2.0 * c.atr) return null
        val stop = if (long) level - 0.3 * c.atr else level + 0.3 * c.atr
        val name = if (long) "FLOOR_BOUNCE" else "CEILING_REJECT"
        val why = "%s %.2f was tested %d times in the last %d bars and the last bar closed %s it and %s EMA9.".format(
            if (long) "Floor" else "Ceiling", level, touches, window.size, if (long) "up off" else "down from", if (long) "above" else "below",
        )
        return make(c, name, long, stop, why)
    }

    private fun boxBreak(c: Ctx, long: Boolean): Setup? {
        val n = 15
        val from = c.i - n
        if (from < c.dayStart) return null
        val box = c.bars.subList(from, c.i)
        val top = box.maxOf { it.high }
        val bottom = box.minOf { it.low }
        val height = top - bottom
        if (height > 2.5 * c.atr || height < 0.8 * c.atr) return null
        val b = c.bar
        val avgVol = box.map { it.volume }.average()
        if (avgVol <= 0 || b.volume < 1.3 * avgVol) return null
        val range = (b.high - b.low).takeIf { it > 0 } ?: return null
        val broke = if (long) b.close > top + 0.1 * c.atr && (b.close - b.low) / range > 0.7
        else b.close < bottom - 0.1 * c.atr && (b.high - b.close) / range > 0.7
        if (!broke) return null
        val mid = (top + bottom) / 2
        val why = "%d-bar box %.2f-%.2f (%.1f ATR tall) broke %s on a completed bar with %.1fx the box's average volume.".format(
            n, bottom, top, height / c.atr, if (long) "upwards" else "downwards", b.volume / avgVol,
        )
        return make(c, "BOX_BREAK", long, mid, why)
    }

    private fun trendPullback(c: Ctx, long: Boolean): Setup? {
        val i = c.i
        val trend = (i - 6..i).all { if (long) c.ema9[it] > c.ema21[it] else c.ema9[it] < c.ema21[it] }
        val rising = if (long) c.ema21[i] > c.ema21[i - 6] else c.ema21[i] < c.ema21[i - 6]
        if (!trend || !rising) return null
        if (long && c.rsi !in 50.0..70.0 || !long && c.rsi !in 30.0..50.0) return null
        val recent = c.bars.subList(i - 3, i + 1)
        val dipped = recent.withIndex().any { (k, x) ->
            val e = c.ema21[i - 3 + k]
            if (long) x.low <= e + 0.2 * c.atr else x.high >= e - 0.2 * c.atr
        }
        val b = c.bar
        val resumed = if (long) b.close > b.open && b.close > c.ema9[i] else b.close < b.open && b.close < c.ema9[i]
        if (!dipped || !resumed) return null
        val stop = if (long) recent.minOf { it.low } - 0.2 * c.atr else recent.maxOf { it.high } + 0.2 * c.atr
        val why = "5m trend %s (EMA9 %s EMA21 for 7 bars, EMA21 %s), price pulled back to the EMA21 and the last bar resumed the trend.".format(
            if (long) "up" else "down", if (long) "above" else "below", if (long) "rising" else "falling",
        )
        return make(c, "TREND_PULLBACK", long, stop, why)
    }

    private fun r2(x: Double) = Math.round(x * 100) / 100.0
}
