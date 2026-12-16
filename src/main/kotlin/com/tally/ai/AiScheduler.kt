package com.tally.ai

import com.tally.config.AiConfig
import com.tally.util.Alerts
import com.tally.util.MarketClock
import kotlinx.coroutines.*
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.LocalTime
import java.time.ZonedDateTime

/**
 * Background loops:
 *  - every 15s: manage the open AI trade (stop / target / expiry / EOD)
 *  - every 60s: score open ideas; run the news brief and idea generation when due and within budget
 *  - after each idea run: the AI trader's fund-manager decision, when it is switched on
 * After 15:20: a once-a-day debrief of all ideas and trades into the playbook ([TradeJournal.reviewDay]).
 * Briefs run 08:30-15:30 IST on weekdays; ideas only while the market is open, 09:25-14:45.
 */
class AiScheduler(
    private val cfg: AiConfig,
    private val api: ClaudeApi,
    private val intel: MarketIntel,
    private val tracker: IdeaTracker,
    private val trader: AiTrader,
    private val desk: AiTraderDesk,
    private val journal: TradeJournal,
    private val clock: MarketClock,
    private val kiteReady: () -> Boolean,
    /** False when the Zerodha screener (LIVE) replaces the scheduled Claude idea scans. */
    private val aiScansEnabled: () -> Boolean = { true },
    private val alerts: Alerts? = null,
    private val loginUrl: String = "the dashboard",
) {
    private val log = LoggerFactory.getLogger(AiScheduler::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile var lastError: String? = null
        private set
    @Volatile private var lastIdeasAt: ZonedDateTime? = null
    @Volatile private var lastStockIdeasAt: ZonedDateTime? = null
    @Volatile private var dayReviewTried = ""
    private val loginAlertsSent = mutableSetOf<String>()

    fun start() {
        scope.launch {
            while (isActive) {
                guard("trade manager") { if (kiteReady()) trader.manage() }
                delay(15_000)
            }
        }
        scope.launch {
            delay(30_000)
            while (isActive) {
                if (cfg.scheduler && api.configured) guard("position manager") { if (kiteReady()) desk.manageOpen() }
                delay(30_000)
            }
        }
        scope.launch {
            while (isActive) {
                guard("login alert") { checkLogin() }
                delay(60_000)
            }
        }
        scope.launch {
            delay(20_000) // let the app finish starting
            while (isActive) {
                guard("idea scoring") { if (kiteReady()) tracker.evaluate() }
                if (cfg.scheduler && api.configured) {
                    guard("brief") { if (briefDue()) intel.refreshBrief(kiteReady()) }
                    if (aiScansEnabled()) {
                        guard("ideas") { if (ideasDue() && tradeable()) runIdeas() }
                        guard("stock ideas") { if (stockIdeasDue() && tradeable()) runStockIdeas() }
                    }
                    guard("day review") { if (dayReviewDue()) journal.reviewDay(clock.now().toLocalDate().toString(), "") }
                }
                delay(60_000)
            }
        }
    }

    fun shutdown() = scope.cancel()

    fun overBudget() = api.spendToday().usd >= cfg.dailyBudgetUsd

    suspend fun runIdeas(): IdeaRun {
        lastIdeasAt = clock.now()
        val run = intel.generateIdeas()
        trader.onIdeas(run.ideaIds)
        guard("AI trader") { desk.decide() }
        return run
    }

    suspend fun runStockIdeas(): IdeaRun {
        lastStockIdeasAt = clock.now()
        val run = intel.generateStockIdeas()
        trader.onIdeas(run.ideaIds)
        guard("AI trader") { desk.decide() }
        return run
    }

    /**
     * Ideas cost most of the AI bill; skip them when none could be traded (slots full, daily loss budget used,
     * profit goal hit). The next run starts as soon as a slot frees, since the last run is then overdue.
     */
    private suspend fun tradeable(): Boolean = trader.canOpenNew()

    private fun stockIdeasDue(): Boolean {
        if (cfg.allStocks.isEmpty()) return false
        val now = clock.now()
        val t = now.toLocalTime()
        if (!kiteReady() || !clock.isOpen(now) || t.isBefore(LocalTime.of(9, 30)) || t.isAfter(LocalTime.of(14, 30))) return false
        if (overBudget()) return false
        val last = lastStockIdeasAt ?: intel.latestStockRun?.let { ZonedDateTime.parse(it.at) } ?: return true
        return Duration.between(last, now).toMinutes() >= cfg.stockIdeaMinutes
    }

    /**
     * Pushes an alert when Kite is not logged in on a trading day: at 09:00 (time to log in before ideas start at
     * 09:25), then 09:20, 10:00, 11:00 and 12:00 while it is still missing. Each slot fires at most once a day.
     */
    private suspend fun checkLogin() {
        val now = clock.now()
        if (!clock.isTradingDay(now) || kiteReady()) return
        val slot = LOGIN_ALERT_TIMES.lastOrNull { !now.toLocalTime().isBefore(it) } ?: return
        if (now.toLocalTime().isAfter(slot.plusMinutes(10))) return // started late; skip stale slots
        val key = "${now.toLocalDate()} $slot"
        if (!loginAlertsSent.add(key)) return
        alerts?.send("tally: Kite not logged in", "No Zerodha session at ${slot}, so the bot cannot trade today until you log in: $loginUrl")
    }

    /** End-of-day debrief into the playbook, once per trading day after the 15:15 square-off. */
    private fun dayReviewDue(): Boolean {
        val now = clock.now()
        val t = now.toLocalTime()
        if (!clock.isTradingDay(now) || t.isBefore(LocalTime.of(15, 20)) || t.isAfter(LocalTime.of(18, 0))) return false
        val today = now.toLocalDate().toString()
        // Tried at most once a day, so a failing review can't burn budget every minute.
        if (today in journal.playbook.daysReviewed || dayReviewTried == today) return false
        dayReviewTried = today
        return true
    }

    private fun briefDue(): Boolean {
        val now = clock.now()
        val t = now.toLocalTime()
        if (!clock.isTradingDay(now) || t.isBefore(LocalTime.of(8, 30)) || !t.isBefore(LocalTime.of(15, 30))) return false
        if (overBudget()) return false
        val last = intel.latestBrief?.let { ZonedDateTime.parse(it.at) } ?: return true
        return Duration.between(last, now).toMinutes() >= cfg.briefMinutes
    }

    private fun ideasDue(): Boolean {
        val now = clock.now()
        val t = now.toLocalTime()
        if (!kiteReady() || !clock.isOpen(now) || t.isBefore(LocalTime.of(9, 25)) || t.isAfter(LocalTime.of(14, 45))) return false
        if (overBudget()) return false
        val last = lastIdeasAt ?: intel.latestRun?.let { ZonedDateTime.parse(it.at) } ?: return true
        return Duration.between(last, now).toMinutes() >= cfg.ideaMinutes
    }

    private companion object {
        val LOGIN_ALERT_TIMES = listOf(LocalTime.of(9, 0), LocalTime.of(9, 20), LocalTime.of(10, 0), LocalTime.of(11, 0), LocalTime.of(12, 0))
    }

    private suspend fun guard(name: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastError = "$name: ${e.message}"
            log.warn("AI {} failed: {}", name, e.message)
        }
    }
}
