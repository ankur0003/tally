package com.tally.screener

import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.LocalTime

@Serializable
data class BacktestTrade(
    val symbol: String,
    val time: String,
    val kind: String,
    val action: String,
    val entry: Double,
    val stop: Double,
    val target: Double,
    /** TARGET, STOP or EXPIRED. */
    val outcome: String,
    /** Result in R (risk units): +2 at target, -1 at stop, the close-out move at expiry. */
    val r: Double,
)

@Serializable
data class BacktestGroup(val name: String, val trades: Int, val targets: Int, val stops: Int, val expired: Int, val winRatePct: Double, val avgR: Double, val totalR: Double)

@Serializable
data class SetupBacktestResult(
    val from: String,
    val to: String,
    val symbols: Int,
    val trades: Int,
    val avgR: Double,
    val totalR: Double,
    val bySetup: List<BacktestGroup>,
    val byHour: List<BacktestGroup>,
    val bySymbol: List<BacktestGroup>,
    val recent: List<BacktestTrade>,
    val notes: List<String>,
)

/**
 * Replays [Setups.detect] bar by bar over historical 5-minute candles. One trade per symbol at a time, filled at
 * the signal bar's close; a bar that touches both stop and target counts as a STOP (conservative). Trades end at
 * the target, the stop, after [horizonBars] bars or at 15:15. Results are on the underlying in R, before option
 * premium decay, spreads and charges, so live results will be worse than this.
 */
object SetupBacktest {
    fun run(
        series: Map<String, List<Bar>>,
        nifty: List<Bar>?,
        params: Setups.Params = Setups.Params(),
        horizonBars: Int = 18,
    ): SetupBacktestResult {
        val niftyRs = nifty?.let { changeByTime(it) }
        val trades = mutableListOf<BacktestTrade>()
        for ((sym, bars) in series) {
            if (bars.size < 40) continue
            val s = Setups.Series(bars)
            val chg = dayChange(bars)
            var i = 30
            while (i < bars.size - 1) {
                val rs = chg[i]?.let { c -> niftyRs?.get(bars[i].time.toLocalDateTimeKey())?.let { c - it } }
                val setup = Setups.detect(s, i, if (sym in INDEX_NAMES) null else rs, params)
                if (setup == null) { i++; continue }
                val (t, exitIdx) = simulate(sym, bars, i, setup, horizonBars)
                trades += t
                i = exitIdx + 1
            }
        }
        fun group(name: String, ts: List<BacktestTrade>) = BacktestGroup(
            name, ts.size, ts.count { it.outcome == "TARGET" }, ts.count { it.outcome == "STOP" }, ts.count { it.outcome == "EXPIRED" },
            if (ts.isEmpty()) 0.0 else r2(ts.count { it.r > 0 } * 100.0 / ts.size),
            if (ts.isEmpty()) 0.0 else r2(ts.sumOf { it.r } / ts.size), r2(ts.sumOf { it.r }),
        )
        val all = series.values.flatten()
        return SetupBacktestResult(
            from = all.minOfOrNull { it.time }?.toLocalDate()?.toString() ?: "-",
            to = all.maxOfOrNull { it.time }?.toLocalDate()?.toString() ?: "-",
            symbols = series.size, trades = trades.size,
            avgR = if (trades.isEmpty()) 0.0 else r2(trades.sumOf { it.r } / trades.size), totalR = r2(trades.sumOf { it.r }),
            bySetup = trades.groupBy { "${it.kind} ${it.action}" }.map { (k, v) -> group(k, v) }.sortedByDescending { it.totalR },
            byHour = trades.groupBy { it.time.substring(11, 13) + ":00" }.toSortedMap().map { (k, v) -> group(k, v) },
            bySymbol = trades.groupBy { it.symbol }.map { (k, v) -> group(k, v) }.sortedByDescending { it.totalR },
            recent = trades.sortedByDescending { it.time }.take(40),
            notes = listOf(
                "Underlying moves only: bought options lose extra to time decay, the bid/ask spread and about ₹60 of charges per trade.",
                "Break-even needs avgR > 0 after those costs; treat anything under +0.15R per trade as no edge.",
                "Futures OI and volume-surge filters from the live screener are not in this replay (no tick history).",
            ),
        )
    }

    private fun simulate(sym: String, bars: List<Bar>, i: Int, s: Setup, horizon: Int): Pair<BacktestTrade, Int> {
        val long = s.action == "LONG"
        val day = bars[i].time.toLocalDate()
        var j = i + 1
        var outcome = "EXPIRED"
        var exit = bars[i].close
        while (j < bars.size && j <= i + horizon) {
            val b = bars[j]
            if (b.time.toLocalDate() != day || b.time.toLocalTime().isAfter(SQUARE_OFF)) { j--; break }
            val stopHit = if (long) b.low <= s.stop else b.high >= s.stop
            val targetHit = if (long) b.high >= s.target else b.low <= s.target
            if (stopHit) { outcome = "STOP"; exit = s.stop; break }
            if (targetHit) { outcome = "TARGET"; exit = s.target; break }
            exit = b.close
            j++
        }
        j = j.coerceAtMost(bars.size - 1)
        val move = if (long) exit - s.entry else s.entry - exit
        val r = if (s.risk > 0) move / s.risk else 0.0
        return BacktestTrade(sym, bars[i].time.toLocalDateTime().toString(), s.kind, s.action, s.entry, s.stop, s.target, outcome, r2(r)) to j
    }

    /** % change from the previous session's last close, per bar (null on the first day). */
    private fun dayChange(bars: List<Bar>): Array<Double?> {
        val out = arrayOfNulls<Double>(bars.size)
        var prevClose: Double? = null
        var lastDay: LocalDate? = null
        var lastClose: Double? = null
        bars.forEachIndexed { k, b ->
            val d = b.time.toLocalDate()
            if (d != lastDay) { prevClose = lastClose; lastDay = d }
            out[k] = prevClose?.let { (b.close - it) / it * 100 }
            lastClose = b.close
        }
        return out
    }

    private fun changeByTime(nifty: List<Bar>): Map<String, Double> {
        val c = dayChange(nifty)
        return nifty.indices.mapNotNull { k -> c[k]?.let { nifty[k].time.toLocalDateTimeKey() to it } }.toMap()
    }

    private fun java.time.ZonedDateTime.toLocalDateTimeKey() = toLocalDateTime().toString()

    private val SQUARE_OFF = LocalTime.of(15, 10)
    val INDEX_NAMES = setOf("NIFTY", "BANKNIFTY")
    private fun r2(x: Double) = Math.round(x * 100) / 100.0
}
