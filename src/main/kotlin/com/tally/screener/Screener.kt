package com.tally.screener

import com.tally.ai.AI_INDICES
import com.tally.ai.AiTrader
import com.tally.ai.AiTraderDesk
import com.tally.ai.IdeaTracker
import com.tally.ai.MarketIntel
import com.tally.ai.TradeIdea
import com.tally.config.ScreenerConfig
import com.tally.config.ScreenerMode
import com.tally.kite.Candle
import com.tally.kite.Instrument
import com.tally.kite.KiteClient
import com.tally.market.GlobalMarkets
import com.tally.market.InstrumentService
import com.tally.market.KiteTicker
import com.tally.market.Tick
import com.tally.util.IST
import com.tally.util.MarketClock
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/** One row of the live mover table. */
@Serializable
data class Mover(
    val symbol: String,
    val kind: String,
    val ltp: Double,
    val changePct: Double,
    /** Day change minus NIFTY's: positive = leading. */
    val rsPct: Double?,
    /** Price change over the last ~15 minutes. */
    val mom15Pct: Double?,
    /** Today's volume vs a normal day at this time of day. */
    val volRatio: Double?,
    val futOiChangePct: Double?,
    /** LONG_BUILDUP, SHORT_BUILDUP, SHORT_COVERING, LONG_UNWINDING or NEUTRAL (from futures price + OI). */
    val flow: String,
    val bias: String,
    val score: Double,
)

@Serializable
data class ScreenerIdea(
    val at: String,
    val ideaId: String,
    val symbol: String,
    val kind: String,
    val setup: String,
    val action: String,
    val entry: Double,
    val stop: Double,
    val target: Double,
    val status: String,
    val note: String,
)

@Serializable
data class ScreenerStatus(
    val mode: String,
    val window: String,
    val tickerConnected: Boolean,
    val tickerError: String?,
    val subscribed: Int,
    val lastTickAgeSec: Long?,
    val universe: Int,
    val seededFor: String?,
    val lastScanAt: String?,
    val lastScanChecked: List<String>,
    val global: String?,
    val niftyChangePct: Double?,
    val movers: List<Mover>,
    val ideas: List<ScreenerIdea>,
    val record: String,
    val lastError: String?,
    val backtest: SetupBacktestResult?,
)

/**
 * The free, always-on scanner. Zerodha ticks stream in over the Kite WebSocket for every stock, its future and the
 * indices; every 15 s the movers are ranked by strength vs NIFTY, volume vs normal and futures OI build-up. At each
 * 5-minute bar close the strongest few get a chart check ([Setups]) on Kite's 5m candles. A setup becomes a normal
 * [TradeIdea] with the same rule checks as Claude's ideas.
 *
 * SHADOW: the idea is recorded and scored by [IdeaTracker] but marked untradeable.
 * LIVE: the idea goes to the AI trader desk, which makes the one Claude call (take it or not, how big).
 * No Claude calls happen here at all.
 */
class Screener(
    private val cfg: ScreenerConfig,
    private val stocks: List<String>,
    private val kite: KiteClient,
    private val instruments: InstrumentService,
    private val ticker: KiteTicker,
    private val intel: MarketIntel,
    private val tracker: IdeaTracker,
    private val trader: AiTrader,
    private val desk: AiTraderDesk,
    private val global: GlobalMarkets,
    private val clock: MarketClock,
) {
    private val log = LoggerFactory.getLogger(Screener::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()

    private data class Entry(val symbol: String, val kind: String, val quoteKey: String, val spot: Instrument, val fut: Instrument?)
    private data class Ref(val avgVolume: Double?, val prevFutOi: Long?)

    @Volatile private var universe: List<Entry> = emptyList()
    @Volatile private var universeDay: LocalDate? = null
    private val refs = ConcurrentHashMap<String, Ref>()
    @Volatile private var seededFor: LocalDate? = null
    /** Sampled (ms, ltp) per spot token, ~every 10 s, for short-term momentum. */
    private val history = ConcurrentHashMap<Long, ArrayDeque<Pair<Long, Double>>>()
    @Volatile private var movers: List<Mover> = emptyList()
    @Volatile private var lastScanAt: ZonedDateTime? = null
    @Volatile private var lastScanChecked: List<String> = emptyList()
    @Volatile private var lastBarKey: String? = null
    private val lastIdeaAt = ConcurrentHashMap<String, ZonedDateTime>()
    @Volatile private var lastError: String? = null
    @Volatile private var globalLine: String? = null
    @Volatile private var lastBacktest: SetupBacktestResult? = null

    val mode get() = cfg.mode
    /** The scheduled Claude idea scans are replaced by the screener in LIVE mode. */
    val replacesAiScans get() = cfg.mode == ScreenerMode.LIVE

    fun start() {
        if (cfg.mode == ScreenerMode.OFF) return
        ticker.onTick(::record)
        ticker.start()
        scope.launch {
            delay(15_000)
            while (isActive) {
                guard("loop") { tick() }
                delay(15_000)
            }
        }
        log.info("Screener started in {} mode, setups {}-{}", cfg.mode, cfg.start, cfg.end)
    }

    fun shutdown() { scope.cancel(); ticker.shutdown() }

    private suspend fun tick() {
        if (!kite.isLoggedIn) return
        val now = clock.now()
        if (!clock.isTradingDay(now)) return
        ensureUniverse(now.toLocalDate())
        if (seededFor != now.toLocalDate()) seed(now.toLocalDate())
        if (!clock.isOpen(now)) return
        movers = rank(now)
        if (globalLine == null || now.minute % 10 == 0) globalLine = runCatching { global.bias() }.getOrNull()

        // Chart check once per completed 5-minute bar, ~15-60 s after it closes so Kite's candle is final.
        val barKey = "${now.toLocalDate()} ${now.hour}:${now.minute / 5}"
        if (now.minute % 5 == 0 && now.second >= 10 && barKey != lastBarKey) {
            lastBarKey = barKey
            val t = now.toLocalTime()
            if (!t.isBefore(cfg.start) && !t.isAfter(cfg.end.plusMinutes(1))) scan(now)
        }
    }

    // ------------------------------------------------------------ universe + reference data

    private suspend fun ensureUniverse(day: LocalDate) {
        if (universeDay == day && universe.isNotEmpty()) return
        val nse = instruments.instruments("NSE")
        val nfo = instruments.instruments("NFO")
        val futs = nfo.filter { it.segment == "NFO-FUT" && it.expiry != null && !it.expiry.isBefore(day) }
            .groupBy { it.name }.mapValues { (_, v) -> v.minBy { it.expiry!! } }
        val list = buildList {
            AI_INDICES.forEach { (name, key) ->
                val spot = nse.firstOrNull { it.tradingsymbol == key.substringAfter(":") && it.segment == "INDICES" } ?: return@forEach
                add(Entry(name, "INDEX", key, spot, futs[name]))
            }
            (stocks + futs.keys).distinct().forEach { sym -> // whole F&O list; index names fail the EQ check below
                val spot = nse.firstOrNull { it.tradingsymbol == sym && it.instrumentType == "EQ" } ?: return@forEach
                if (futs[sym] == null) return@forEach // no F&O: no options to trade either
                add(Entry(sym, "STOCK", "NSE:$sym", spot, futs[sym]))
            }
        }
        universe = list
        universeDay = day
        val tokens = list.flatMap { listOfNotNull(it.spot.instrumentToken, it.fut?.instrumentToken) } +
            listOfNotNull(nse.firstOrNull { it.tradingsymbol == "INDIA VIX" && it.segment == "INDICES" }?.instrumentToken)
        ticker.subscribe(tokens)
        log.info("Screener universe: {} underlyings, {} streamed instruments", list.size, tokens.size)
    }

    /** Once a day: 20-day average volume per stock and yesterday's futures OI. ~2 Kite history calls per name. */
    private suspend fun seed(day: LocalDate) = lock.withLock {
        if (seededFor == day) return@withLock
        val now = ZonedDateTime.now(IST).toLocalDateTime()
        for (e in universe) {
            val avgVol = if (e.kind == "STOCK") runCatching {
                kite.historical(e.spot.instrumentToken, "day", now.minusDays(40), now)
                    .filter { dayOf(it) < day }.takeLast(20).map { it.volume.toDouble() }.takeIf { it.size >= 5 }?.average()
            }.getOrNull() else null
            val prevOi = e.fut?.let { f ->
                runCatching {
                    kite.historical(f.instrumentToken, "day", now.minusDays(10), now, oi = true).lastOrNull { dayOf(it) < day }?.oi
                }.getOrNull()
            }
            refs[e.symbol] = Ref(avgVol, prevOi)
        }
        seededFor = day
        log.info("Screener seeded reference data for {} names", universe.size)
    }

    private fun dayOf(c: Candle) = KiteClient.parseCandleTime(c.time).toLocalDate()

    // ------------------------------------------------------------ live ranking

    private fun record(t: Tick) {
        val dq = history.getOrPut(t.token) { ArrayDeque() }
        synchronized(dq) {
            val last = dq.lastOrNull()
            if (last == null || t.receivedAtMs - last.first >= 10_000) {
                dq.addLast(t.receivedAtMs to t.ltp)
                while (dq.size > 200) dq.removeFirst()
            }
        }
    }

    private fun momentum(token: Long, ltp: Double, minutes: Int): Double? {
        val dq = history[token] ?: return null
        val cutoff = System.currentTimeMillis() - minutes * 60_000L
        val past = synchronized(dq) { dq.firstOrNull { it.first >= cutoff } } ?: return null
        if (System.currentTimeMillis() - past.first < minutes * 30_000L) return null // not enough history yet
        return (ltp - past.second) / past.second * 100
    }

    private fun rank(now: ZonedDateTime): List<Mover> {
        val nifty = universe.firstOrNull { it.symbol == "NIFTY" }?.let { ticker.latest(it.spot.instrumentToken) }
        val niftyChg = nifty?.let { chg(it) }
        val elapsed = Duration.between(now.with(LocalTime.of(9, 15)), now).toMinutes().coerceIn(15, 375)
        return universe.mapNotNull { e ->
            val t = ticker.latest(e.spot.instrumentToken) ?: return@mapNotNull null
            val c = chg(t) ?: return@mapNotNull null
            val rs = if (e.kind == "STOCK") niftyChg?.let { c - it } else null
            val ref = refs[e.symbol]
            val volRatio = if (t.volume != null && ref?.avgVolume != null && ref.avgVolume > 0)
                t.volume / (ref.avgVolume * elapsed / 375.0) else null
            val ft = e.fut?.let { ticker.latest(it.instrumentToken) }
            val oiChg = if (ft?.oi != null && ref?.prevFutOi != null && ref.prevFutOi > 0) (ft.oi - ref.prevFutOi) * 100.0 / ref.prevFutOi else null
            val flow = flowOf(c, oiChg)
            val strength = rs ?: c
            val aligned = when (flow) {
                "LONG_BUILDUP", "SHORT_COVERING" -> strength > 0
                "SHORT_BUILDUP", "LONG_UNWINDING" -> strength < 0
                else -> null
            }
            val flowMult = when (aligned) { true -> 1.5; false -> 0.5; null -> 1.0 }
            val score = abs(strength) * (1 + (volRatio ?: 1.0).coerceAtMost(3.0) / 3) * flowMult
            val bias = when {
                aligned == false -> "NONE"
                e.kind == "INDEX" -> if (aligned == true) (if (strength > 0) "LONG" else "SHORT") else "EITHER"
                strength >= 0.3 -> "LONG"
                strength <= -0.3 -> "SHORT"
                else -> "NONE"
            }
            Mover(e.symbol, e.kind, t.ltp, r2(c), rs?.let(::r2), momentum(e.spot.instrumentToken, t.ltp, 15)?.let(::r2),
                volRatio?.let(::r2), oiChg?.let(::r2), flow, bias, r2(score))
        }.sortedByDescending { it.score }
    }

    private fun chg(t: Tick) = t.close?.takeIf { it > 0 }?.let { (t.ltp - it) / it * 100 }

    // ------------------------------------------------------------ setups -> ideas

    private suspend fun scan(now: ZonedDateTime) {
        val picks = movers.filter { it.kind == "INDEX" || it.bias != "NONE" }
            .let { ms -> ms.filter { it.kind == "INDEX" } + ms.filter { it.kind == "STOCK" }.take(cfg.candidates) }
            .filter { m -> lastIdeaAt[m.symbol]?.let { Duration.between(it, now).toMinutes() >= cfg.cooldownMinutes } ?: true }
        lastScanAt = now
        lastScanChecked = picks.map { it.symbol }
        val params = Setups.Params(start = cfg.start, end = cfg.end)
        val made = mutableListOf<String>()
        for (m in picks) {
            val e = universe.firstOrNull { it.symbol == m.symbol } ?: continue
            val bars = runCatching { completedBars(e.spot.instrumentToken, now, days = 7) }.getOrElse {
                log.debug("Screener candles {} failed: {}", m.symbol, it.message); continue
            }
            if (bars.size < 40) continue
            val setup = Setups.detect(bars, bars.lastIndex, m.rsPct, params) ?: continue
            if (m.bias != "EITHER" && setup.action != m.bias) continue
            val idea = toIdea(e, m, setup, now) ?: continue
            tracker.add(listOf(idea))
            lastIdeaAt[m.symbol] = now
            made += idea.id
            log.info("Screener {} {} {} {} entry {} stop {} target {} [{}]", cfg.mode, m.symbol, setup.kind, setup.action,
                setup.entry, setup.stop, setup.target, if (idea.levelsOk) "sent to desk" else idea.note)
        }
        if (made.isNotEmpty() && cfg.mode == ScreenerMode.LIVE) {
            trader.onIdeas(made)
            guard("desk") { desk.decide() }
        }
    }

    private fun toIdea(e: Entry, m: Mover, s: Setup, now: ZonedDateTime): TradeIdea? {
        val flow = buildString {
            append("Screener flow: ${m.symbol} ${"%+.2f".format(m.changePct)}% on the day")
            m.rsPct?.let { append(", ${"%+.2f".format(it)}% vs NIFTY") }
            m.volRatio?.let { append(", volume ${"%.1f".format(it)}x normal") }
            m.futOiChangePct?.let { append(", futures OI ${"%+.1f".format(it)}% (${m.flow})") }
            globalLine?.let { append(". Global: $it") }
            append(". Rule-based setup from Zerodha data; the track record is still being built.")
        }
        val raw = TradeIdea(
            id = "scr-" + UUID.randomUUID().toString().take(8), createdAt = now.toString(), index = e.symbol,
            quoteKey = e.quoteKey, kind = e.kind, action = s.action, confidence = 50,
            entry = s.entry, stopLoss = s.stop, target = s.target, horizonMinutes = 90,
            rationale = "${s.reason} $flow",
            invalidation = "A completed 5m close beyond the stop at ${s.stop}.",
            refPrice = m.ltp,
        )
        val v = intel.validate(raw, now)
        if (!v.levelsOk) {
            log.debug("Screener idea {} rejected by rule checks: {}", e.symbol, v.note)
            return null
        }
        return if (cfg.mode == ScreenerMode.LIVE) v.copy(note = "Screener ${s.kind}; ${v.note}")
        else v.copy(qualified = false, levelsOk = false, note = "Screener shadow (not traded): ${s.kind}")
    }

    private suspend fun completedBars(token: Long, now: ZonedDateTime, days: Long): List<Bar> {
        val to = now.toLocalDateTime()
        return kite.historical(token, "5minute", to.minusDays(days), to).map(::toBar)
            .filter { !it.time.plusMinutes(5).isAfter(now) }
    }

    private fun toBar(c: Candle) = Bar(KiteClient.parseCandleTime(c.time), c.open, c.high, c.low, c.close, c.volume)

    // ------------------------------------------------------------ backtest + status

    /** Replays the setups over the last [days] days of Kite 5m candles for the whole universe (free, ~30 s). */
    suspend fun backtest(days: Long): SetupBacktestResult {
        require(days in 5..60) { "days must be 5-60" }
        check(kite.isLoggedIn) { "Log in to Kite first" }
        ensureUniverse(clock.now().toLocalDate())
        val now = clock.now()
        val series = linkedMapOf<String, List<Bar>>()
        for (e in universe) {
            runCatching { completedBars(e.spot.instrumentToken, now, days) }.onSuccess { series[e.symbol] = it }
        }
        val res = SetupBacktest.run(series, series["NIFTY"], Setups.Params(start = cfg.start, end = cfg.end))
        lastBacktest = res
        log.info("Screener backtest {} days: {} trades, avg {}R, total {}R", days, res.trades, res.avgR, res.totalR)
        return res
    }

    suspend fun status(): ScreenerStatus {
        val ideas = tracker.recent(400).filter { it.id.startsWith("scr-") }
        val resolved = ideas.filter { it.status in setOf("TARGET", "STOP", "EXPIRED") }
        val record = if (resolved.isEmpty()) "No resolved screener ideas yet (${ideas.size} open or recorded)."
        else "${resolved.size} resolved: ${resolved.count { it.status == "TARGET" }} target, ${resolved.count { it.status == "STOP" }} stop, " +
            "${resolved.count { it.status == "EXPIRED" }} expired (${"%.0f".format(resolved.count { it.status == "TARGET" } * 100.0 / resolved.size)}% hit target)."
        val lastTick = ticker.lastMessageAtMs().takeIf { it > 0 }
        return ScreenerStatus(
            mode = cfg.mode.name, window = "${cfg.start}-${cfg.end}", tickerConnected = ticker.connected, tickerError = ticker.lastError,
            subscribed = ticker.subscribedCount(), lastTickAgeSec = lastTick?.let { (System.currentTimeMillis() - it) / 1000 },
            universe = universe.size, seededFor = seededFor?.toString(), lastScanAt = lastScanAt?.toString(), lastScanChecked = lastScanChecked,
            global = globalLine, niftyChangePct = movers.firstOrNull { it.symbol == "NIFTY" }?.changePct,
            movers = movers.take(20),
            ideas = ideas.take(25).map { i ->
                ScreenerIdea(i.createdAt, i.id, i.index, i.kind, i.note.substringAfter("Screener ").substringBefore(";").removePrefix("shadow (not traded): "),
                    i.action, i.entry, i.stopLoss, i.target, i.status, i.note)
            },
            record = record, lastError = lastError, backtest = lastBacktest,
        )
    }

    private suspend fun guard(name: String, block: suspend () -> Unit) {
        try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) {
            lastError = "$name: ${e.message}"
            log.warn("Screener {} failed: {}", name, e.message)
        }
    }

    companion object {
        /** Futures price + OI read: needs at least a 1% OI change to call it build-up/unwinding. */
        fun flowOf(priceChgPct: Double, oiChgPct: Double?): String = when {
            oiChgPct == null || abs(oiChgPct) < 1.0 -> "NEUTRAL"
            priceChgPct > 0 && oiChgPct > 0 -> "LONG_BUILDUP"
            priceChgPct < 0 && oiChgPct > 0 -> "SHORT_BUILDUP"
            priceChgPct > 0 -> "SHORT_COVERING"
            else -> "LONG_UNWINDING"
        }

        private fun r2(x: Double) = Math.round(x * 100) / 100.0
    }
}
