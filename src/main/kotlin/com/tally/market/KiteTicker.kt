package com.tally.market

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.consumeEach
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** One streamed price update. Fields Kite doesn't send for a mode/segment stay null. */
data class Tick(
    val token: Long,
    val ltp: Double,
    val open: Double?,
    val high: Double?,
    val low: Double?,
    /** Previous session's close. */
    val close: Double?,
    val volume: Long?,
    val avgPrice: Double?,
    val buyQty: Long?,
    val sellQty: Long?,
    val oi: Long?,
    val oiDayHigh: Long?,
    val oiDayLow: Long?,
    val receivedAtMs: Long,
)

/**
 * Kite Connect streaming ticks over WebSocket (wss://ws.kite.trade), included in the Kite Connect subscription,
 * so constant monitoring costs nothing per update. Runs while [urlProvider] returns a URL (i.e. Kite is logged
 * in) and reconnects with backoff. Up to 3000 instruments per connection; we subscribe everything in "full"
 * mode, which carries volume, buy/sell quantity and open interest.
 *
 * Binary format (big-endian): int16 packet count, then per packet int16 length + payload. Lengths: 8 = LTP,
 * 28/32 = index quote/full, 44 = quote, 184 = full. Prices are in paise for NSE/NFO.
 */
class KiteTicker(private val urlProvider: () -> String?) {
    private val log = LoggerFactory.getLogger(KiteTicker::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = HttpClient(CIO) { install(WebSockets) { pingIntervalMillis = 20_000 } }
    private val ticks = ConcurrentHashMap<Long, Tick>()
    private val wanted = ConcurrentHashMap.newKeySet<Long>()
    @Volatile private var session: DefaultClientWebSocketSession? = null
    private val lastMessage = AtomicLong(0)
    @Volatile var connected = false
        private set
    @Volatile var lastError: String? = null
        private set
    private val listeners = mutableListOf<(Tick) -> Unit>()
    private var job: Job? = null

    fun onTick(l: (Tick) -> Unit) { synchronized(listeners) { listeners += l } }

    fun latest(token: Long): Tick? = ticks[token]
    fun all(): Map<Long, Tick> = ticks
    fun lastMessageAtMs() = lastMessage.get()
    fun subscribedCount() = wanted.size

    /** Replaces the subscription set; applied immediately if connected, otherwise on the next connect. */
    suspend fun subscribe(tokens: Collection<Long>) {
        val add = tokens.filter { it !in wanted }
        val drop = wanted.filter { it !in tokens }
        wanted.removeAll(drop.toSet()); wanted.addAll(add)
        val s = session ?: return
        runCatching {
            if (drop.isNotEmpty()) s.send(Frame.Text("""{"a":"unsubscribe","v":${drop}}"""))
            if (add.isNotEmpty()) {
                s.send(Frame.Text("""{"a":"subscribe","v":${add}}"""))
                s.send(Frame.Text("""{"a":"mode","v":["full",${add}]}"""))
            }
        }.onFailure { log.warn("Ticker subscribe failed: {}", it.message) }
    }

    fun start() {
        if (job != null) return
        job = scope.launch {
            var backoff = 2_000L
            while (isActive) {
                val url = urlProvider()
                if (url == null || wanted.isEmpty()) { delay(5_000); continue }
                try {
                    client.webSocket(url) {
                        session = this
                        connected = true
                        lastError = null
                        backoff = 2_000L
                        val tokens = wanted.toList()
                        send(Frame.Text("""{"a":"subscribe","v":$tokens}"""))
                        send(Frame.Text("""{"a":"mode","v":["full",$tokens]}"""))
                        log.info("Kite ticker connected, {} instruments", tokens.size)
                        incoming.consumeEach { f ->
                            lastMessage.set(System.currentTimeMillis())
                            when (f) {
                                is Frame.Binary -> handle(f.readBytes())
                                is Frame.Text -> f.readText().takeIf { it.contains("\"error\"") }?.let { log.warn("Ticker: {}", it.take(300)) }
                                else -> {}
                            }
                            // Kite invalidates tokens daily; drop the socket when the session is gone.
                            if (urlProvider() == null) close(CloseReason(CloseReason.Codes.NORMAL, "logged out"))
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e.message
                    log.warn("Kite ticker error: {}", e.message)
                } finally {
                    session = null
                    connected = false
                }
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(60_000)
            }
        }
    }

    fun shutdown() { scope.cancel(); client.close() }

    private fun handle(bytes: ByteArray) {
        if (bytes.size < 2) return // heartbeat
        val now = System.currentTimeMillis()
        for (t in parse(bytes, now)) {
            ticks[t.token] = t
            val ls = synchronized(listeners) { listeners.toList() }
            ls.forEach { runCatching { it(t) } }
        }
    }

    companion object {
        /** Parses one binary message into ticks. Public for tests. */
        fun parse(bytes: ByteArray, now: Long = System.currentTimeMillis()): List<Tick> {
            val buf = ByteBuffer.wrap(bytes)
            if (bytes.size < 2) return emptyList()
            val count = buf.short.toInt() and 0xffff
            val out = ArrayList<Tick>(count)
            repeat(count) {
                if (buf.remaining() < 2) return out
                val len = buf.short.toInt() and 0xffff
                if (buf.remaining() < len) return out
                val p = ByteBuffer.wrap(bytes, buf.position(), len).slice()
                buf.position(buf.position() + len)
                parsePacket(p, len, now)?.let { out += it }
            }
            return out
        }

        private fun parsePacket(p: ByteBuffer, len: Int, now: Long): Tick? {
            val token = p.getInt(0).toLong() and 0xffffffffL
            val segment = (token and 0xff).toInt()
            val divisor = when (segment) { 3 -> 10_000_000.0; 6 -> 10_000.0; else -> 100.0 } // CDS, BCD, rest
            fun price(off: Int) = p.getInt(off) / divisor
            fun long(off: Int) = p.getInt(off).toLong() and 0xffffffffL
            return when (len) {
                8 -> Tick(token, price(4), null, null, null, null, null, null, null, null, null, null, null, now)
                28, 32 -> Tick(token, price(4), open = price(16), high = price(8), low = price(12), close = price(20),
                    volume = null, avgPrice = null, buyQty = null, sellQty = null, oi = null, oiDayHigh = null, oiDayLow = null, receivedAtMs = now)
                44, 184 -> Tick(
                    token, price(4), open = price(28), high = price(32), low = price(36), close = price(40),
                    volume = long(16), avgPrice = price(12), buyQty = long(20), sellQty = long(24),
                    oi = if (len == 184) long(48) else null, oiDayHigh = if (len == 184) long(52) else null,
                    oiDayLow = if (len == 184) long(56) else null, receivedAtMs = now,
                )
                else -> null
            }
        }
    }
}
