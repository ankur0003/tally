package com.tally.ai

import com.tally.util.IST
import com.tally.util.TallyJson
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZonedDateTime

@Serializable
data class ChatMessage(val role: String, val text: String, val at: String, val costUsd: Double? = null)

/**
 * Dashboard chat with the bot. Every question is answered with a fresh snapshot of the bot's own state: today's
 * trades and P&L, the last week of journaled trades and reviews, day debriefs, the playbook, recent ideas, the
 * news brief and the money limits. Read-only: it explains and advises, it never places, closes or changes anything.
 * The conversation is kept per mode in chat.json / chat_live.json (last [KEEP] messages).
 */
class ChatBot(
    private val api: ClaudeApi,
    private val intel: MarketIntel,
    private val ideas: IdeaTracker,
    private val trader: AiTrader,
    private val desk: AiTraderDesk,
    private val journal: TradeJournal,
    private val global: com.tally.market.GlobalMarkets,
    private val mode: String,
    private val kiteLoggedIn: () -> Boolean,
    private val budgetUsd: Double,
    dataDir: Path,
) {
    private val log = LoggerFactory.getLogger(ChatBot::class.java)
    private val file = dataDir.resolve(if (mode == "LIVE") "chat_live.json" else "chat.json")
    private val lock = Mutex()
    private val history: MutableList<ChatMessage> = runCatching {
        if (Files.exists(file)) TallyJson.decodeFromString(ListSerializer(ChatMessage.serializer()), Files.readString(file)).toMutableList() else null
    }.getOrNull() ?: mutableListOf()

    suspend fun messages(): List<ChatMessage> = lock.withLock { history.toList() }

    suspend fun clear() = lock.withLock { history.clear(); save() }

    /** Answers [question]; one at a time so turns never interleave. */
    suspend fun ask(question: String): ChatMessage = lock.withLock {
        val q = question.trim()
        require(q.isNotEmpty()) { "Message is empty" }
        require(q.length <= 4000) { "Message is too long (max 4000 characters)" }
        check(api.configured) { "ANTHROPIC_API_KEY is not set" }

        val now = ZonedDateTime.now(IST)
        val userMsg = ChatMessage("user", q, now.toString())
        val context = context(now)

        // Earlier turns go in as plain text; only the newest question carries the live snapshot.
        val turns = history.takeLast(SEND).dropWhile { it.role != "user" }.map { m ->
            buildJsonObject { put("role", m.role); put("content", m.text) }
        } + buildJsonObject {
            put("role", "user")
            put("content", "Live snapshot of the bot right now:\n<bot_state>\n$context\n</bot_state>\n\nMy question: $q")
        }
        val body = buildJsonObject {
            put("model", api.model)
            put("max_tokens", 8000)
            put("system", SYSTEM)
            putJsonObject("output_config") { put("effort", "medium") }
            putJsonArray("tools") {
                addJsonObject { put("type", "web_search_20260209"); put("name", "web_search"); put("max_uses", 3) }
            }
            put("fallbacks", "default")
        }
        val r = api.converse(body, turns)
        val answer = when (r.stopReason) {
            "refusal" -> "I can't answer that one."
            else -> r.text.ifBlank { "(no answer: ${r.stopReason})" }
        }
        val reply = ChatMessage("assistant", answer, ZonedDateTime.now(IST).toString(), Math.round(r.costUsd * 1000) / 1000.0)
        history += userMsg
        history += reply
        while (history.size > KEEP) history.removeAt(0)
        save()
        log.info("Chat: {} chars asked, {} chars answered, \${}", q.length, answer.length, "%.3f".format(r.costUsd))
        reply
    }

    private suspend fun context(now: ZonedDateTime): String {
        val today = now.toLocalDate()
        val weekStart = today.minusDays(7).toString()
        val trader = runCatching { TallyJson.encodeToString(AiTraderStatus.serializer(), trader.status()) }.getOrElse { "unavailable: ${it.message}" }
        val desk = runCatching { TallyJson.encodeToString(AiTraderDeskStatus.serializer(), desk.status().let { it.copy(runs = it.runs.takeLast(6)) }) }.getOrElse { "unavailable" }
        val week = journal.since(weekStart)
        val byDay = week.groupBy { it.day }.toSortedMap().map { (d, es) ->
            val pnl = es.sumOf { it.pnl ?: 0.0 }
            "$d: ${es.size} trades, P&L ₹${"%,.0f".format(pnl)}, ${es.count { (it.pnl ?: 0.0) > 0 }} wins"
        }
        val trades = week.joinToString("\n\n") { e ->
            buildString {
                append(e.oneLine().substringBefore(" | "))
                append("\n  entry ${e.entryPrice} stop ${e.stopPrice} target ${e.targetPrice} exit ${e.exitPrice ?: "-"} peak ${e.peakPrice ?: "-"} qty ${e.quantity} closed ${e.closedAt?.take(16) ?: "-"}")
                e.deskReason?.let { append("\n  why taken: ${it.take(500)}") }
                e.review?.let { append("\n  review ${it.verdict}: ${it.lesson.take(600)}") }
            }
        }
        val recentIdeas = ideas.recent(15).joinToString("\n") { i ->
            "${i.createdAt.take(16)} ${i.index} ${i.action} conf ${i.confidence} entry ${i.entry} stop ${i.stopLoss} target ${i.target} -> ${i.status}"
        }
        val spend = api.spendToday()
        return buildString {
            appendLine("now: $now | mode: $mode | Zerodha logged in: ${kiteLoggedIn()} | Claude spend today: \$${"%.2f".format(spend.usd)} of \$$budgetUsd budget (${spend.calls} calls)")
            appendLine("\n## Today: AI trader status (money limits, open/closed trades, log)\n${trader.take(9000)}")
            appendLine("\n## AI fund manager (desk)\n${desk.take(4000)}")
            appendLine("\n## Last 7 days by day\n${byDay.joinToString("\n").ifBlank { "no trades" }}")
            appendLine("\n## Last 7 days: every trade\n${trades.ifBlank { "none" }.take(20000)}")
            appendLine("\n## Day debriefs\n${journal.recentDays(7).joinToString("\n").take(8000)}")
            appendLine("\n## ${journal.playbookPrompt().ifBlank { "No playbook yet." }}")
            appendLine("\n## Latest ideas (newest first)\n${recentIdeas.ifBlank { "none" }}")
            appendLine("\n## Global markets\n${runCatching { TallyJson.encodeToString(global.snapshot()) }.getOrDefault("unavailable").take(3000)}")
            appendLine("\n## News brief\n${intel.latestBrief?.let { "(${it.at})\n${it.markdown.take(4000)}" } ?: "none yet"}")
        }
    }

    private fun save() {
        runCatching { Files.writeString(file, TallyJson.encodeToString(ListSerializer(ChatMessage.serializer()), history)) }
            .onFailure { log.warn("Could not save chat: {}", it.message) }
    }

    companion object {
        private const val KEEP = 60
        private const val SEND = 20

        private val SYSTEM = """
            You are tally, an AI trading bot that trades Indian index and stock options (NSE F&O) for one retail trader
            on Zerodha. You are chatting with that trader, your owner, in the bot's dashboard.

            Every question comes with a live snapshot of your own state in <bot_state>: today's money limits, open and
            closed trades and P&L, the last 7 days of trades with your post-trade reviews, day debriefs, your playbook,
            the latest ideas, global markets and the news brief. Treat it as the ground truth about what you did. If
            something isn't in it, say you don't have that data rather than guessing.

            How to answer:
            - Be direct and specific. Quote the real numbers: times, symbols, entry/stop/exit, rupee P&L.
            - When asked what went right or wrong, separate the market read from execution (entry location, stop
              placement, trade management, rule breaks), and say plainly when a trade should not have been taken.
            - Be honest about the edge. A short track record proves little; never promise profits or a daily figure.
            - You may use web search for current news or prices when the snapshot doesn't cover it.
            - Keep answers short: a few sentences or a tight list. Use markdown sparingly (short lists, bold for key
              numbers). Rupees as ₹ with Indian digit grouping.

            You cannot act from this chat. You can't place, close or modify trades, change settings, or turn trading
            on or off. If the trader wants that, tell them which dashboard control to use (for example "Square off
            all", the "Let AI trade" switch, or Trade settings).
        """.trimIndent()
    }
}
