package dev.coughlin.deathban.webhook

import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Runs against a local fake of Discord's webhook endpoint, never the real one. */
class DiscordWebhookClientTest {
    private class Received(
        val at: Long,
        val body: String,
        val headers: Map<String, String>,
    )

    private val token = "s3cret-T0ken_value"
    private val received = CopyOnWriteArrayList<Received>()
    private val responses = ConcurrentLinkedQueue<(HttpExchange) -> Unit>()
    private val release = CountDownLatch(1)
    private val logLines = CopyOnWriteArrayList<String>()
    private val clients = mutableListOf<DiscordWebhookClient>()
    private val server: HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/api/webhooks/") { exchange ->
                val body = exchange.requestBody.readAllBytes().decodeToString()
                received +=
                    Received(
                        System.nanoTime(),
                        body,
                        exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() },
                    )
                (responses.poll() ?: ::noContent)(exchange)
            }
            start()
        }
    private val logger =
        Logger.getAnonymousLogger().apply {
            useParentHandlers = false
            addHandler(
                object : Handler() {
                    override fun publish(record: LogRecord) {
                        logLines += record.message
                    }

                    override fun flush() = Unit

                    override fun close() = Unit
                },
            )
        }

    @AfterEach
    fun tearDown() {
        release.countDown()
        clients.forEach { it.shutdown() }
        server.stop(0)
        (server.executor as java.util.concurrent.ExecutorService).shutdownNow()
        assertTrue(logLines.none { it.contains(token) }, "a log line contained the webhook token: $logLines")
    }

    private fun client(
        capacity: Int = 10,
        minInterval: Duration = Duration.ZERO,
        requestTimeout: Duration = Duration.ofSeconds(5),
        maxAttempts: Int = 3,
        target: URI = URI("http://127.0.0.1:${server.address.port}/api/webhooks/123/$token"),
    ) = DiscordWebhookClient(
        target = target,
        label = "https://discord.com/api/webhooks/123/****",
        logger = logger,
        userAgent = "DeathBanPro-test",
        capacity = capacity,
        minInterval = minInterval,
        requestTimeout = requestTimeout,
        connectTimeout = Duration.ofSeconds(2),
        maxRetryAfter = Duration.ofSeconds(5),
        maxAttempts = maxAttempts,
        gatewayBackoff = Duration.ofMillis(100),
    ).also { clients += it }

    private fun noContent(exchange: HttpExchange) {
        exchange.sendResponseHeaders(204, -1)
        exchange.close()
    }

    private fun respond(
        status: Int,
        body: String = "",
        headers: Map<String, String> = emptyMap(),
    ): (HttpExchange) -> Unit =
        { exchange ->
            headers.forEach { (k, v) -> exchange.responseHeaders.add(k, v) }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }

    private fun hang(): (HttpExchange) -> Unit =
        { exchange ->
            release.await(30, TimeUnit.SECONDS)
            noContent(exchange)
        }

    private fun outcomes() = LinkedBlockingQueue<DiscordWebhookClient.Outcome>()

    @Test
    fun `posts JSON content with mentions suppressed`() {
        val done = outcomes()
        client().offer("**Steve** @everyone <@&42>", done::add)

        assertIs<DiscordWebhookClient.Outcome.Sent>(done.poll(5, TimeUnit.SECONDS))
        val request = received.single()
        val json = JsonParser.parseString(request.body).asJsonObject
        assertEquals("**Steve** @everyone <@&42>", json["content"].asString)
        assertEquals(0, json["allowed_mentions"].asJsonObject["parse"].asJsonArray.size())
        assertEquals("application/json", request.headers["content-type"])
        assertEquals("DeathBanPro-test", request.headers["user-agent"])
    }

    @Test
    fun `waits out a 429 retry_after and sends the message again`() {
        responses += respond(429, """{"message":"You are being rate limited.","retry_after":0.4,"global":false}""")
        val done = outcomes()
        val client = client()
        client.offer("one", done::add)

        assertEquals(DiscordWebhookClient.Outcome.Sent(204), done.poll(5, TimeUnit.SECONDS))
        assertEquals(2, received.size)
        val gap = Duration.ofNanos(received[1].at - received[0].at)
        assertTrue(gap >= Duration.ofMillis(380), "retried after $gap")
        assertEquals(1, client.sent)
        assertEquals(0, client.failed)
    }

    @Test
    fun `a 429 also holds back the next message, and the Retry-After header is the fallback`() {
        responses += respond(429, "", mapOf("Retry-After" to "1"))
        val done = outcomes()
        val client = client(maxAttempts = 1)
        client.offer("first", done::add)
        client.offer("second", done::add)

        assertIs<DiscordWebhookClient.Outcome.Failed>(done.poll(5, TimeUnit.SECONDS))
        assertEquals(DiscordWebhookClient.Outcome.Sent(204), done.poll(5, TimeUnit.SECONDS))
        val gap = Duration.ofNanos(received[1].at - received[0].at)
        assertTrue(gap >= Duration.ofMillis(950), "second message sent $gap after the 429")
        assertEquals(1, client.failed)
    }

    @Test
    fun `gives up after the last 429 attempt`() {
        repeat(3) { responses += respond(429, """{"retry_after":0.05}""") }
        val done = outcomes()
        val client = client(maxAttempts = 3)
        client.offer("x", done::add)

        val outcome = assertIs<DiscordWebhookClient.Outcome.Failed>(done.poll(5, TimeUnit.SECONDS))
        assertTrue(outcome.reason.contains("429"))
        assertEquals(3, received.size)
        assertEquals(1, client.failed)
    }

    @Test
    fun `a 502, 503 or 504 is retried after a backoff, and the message is sent`() {
        responses += respond(502, "<html>Bad Gateway</html>")
        responses += respond(503)
        val done = outcomes()
        val client = client(maxAttempts = 3)
        client.offer("through the outage", done::add)

        assertEquals(DiscordWebhookClient.Outcome.Sent(204), done.poll(5, TimeUnit.SECONDS))
        assertEquals(3, received.size)
        assertTrue(received.all { "through the outage" in it.body })
        // 100 ms, then 200 ms.
        assertTrue(Duration.ofNanos(received[1].at - received[0].at) >= Duration.ofMillis(90))
        assertTrue(Duration.ofNanos(received[2].at - received[1].at) >= Duration.ofMillis(190))
        assertEquals(1, client.sent)
        assertEquals(0, client.failed)
    }

    @Test
    fun `gateway errors give up after the last attempt, and other errors are not retried`() {
        repeat(2) { responses += respond(504) }
        responses += respond(500)
        val done = outcomes()
        val client = client(maxAttempts = 2)
        client.offer("a", done::add)
        assertTrue(assertIs<DiscordWebhookClient.Outcome.Failed>(done.poll(5, TimeUnit.SECONDS)).reason.contains("504"))
        client.offer("b", done::add)
        assertTrue(assertIs<DiscordWebhookClient.Outcome.Failed>(done.poll(5, TimeUnit.SECONDS)).reason.contains("500"))

        assertEquals(3, received.size)
        assertEquals(2, client.failed)
    }

    @Test
    fun `an exhausted bucket delays the next request`() {
        responses += respond(204, headers = mapOf("X-RateLimit-Remaining" to "0", "X-RateLimit-Reset-After" to "0.5"))
        val done = outcomes()
        val client = client()
        client.offer("a", done::add)
        client.offer("b", done::add)

        repeat(2) { assertIs<DiscordWebhookClient.Outcome.Sent>(done.poll(5, TimeUnit.SECONDS)) }
        val gap = Duration.ofNanos(received[1].at - received[0].at)
        assertTrue(gap >= Duration.ofMillis(480), "second request $gap after the bucket emptied")
    }

    @Test
    fun `keeps the global minimum interval between requests`() {
        val done = outcomes()
        val client = client(minInterval = Duration.ofMillis(250))
        repeat(3) { client.offer("m$it", done::add) }

        repeat(3) { assertIs<DiscordWebhookClient.Outcome.Sent>(done.poll(5, TimeUnit.SECONDS)) }
        received.zipWithNext().forEach { (a, b) ->
            val gap = Duration.ofNanos(b.at - a.at)
            assertTrue(gap >= Duration.ofMillis(240), "requests only $gap apart")
        }
    }

    @Test
    fun `a full queue drops and counts new messages without blocking`() {
        responses += hang()
        val done = outcomes()
        val client = client(capacity = 2)
        assertTrue(client.offer("in flight"))
        // Wait until the worker has taken it and is stuck in the request.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (received.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(1, received.size)

        assertTrue(client.offer("queued 1"))
        assertTrue(client.offer("queued 2"))
        val started = System.nanoTime()
        assertFalse(client.offer("dropped", done::add))
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofMillis(100))

        assertEquals(DiscordWebhookClient.Outcome.Dropped, done.poll())
        assertEquals(1, client.dropped)
        assertEquals(2, client.queued)
        assertTrue(logLines.any { it.contains("queue is full") })
    }

    @Test
    fun `every request has a timeout`() {
        responses += hang()
        val done = outcomes()
        val client = client(requestTimeout = Duration.ofMillis(300))
        client.offer("slow", done::add)

        val outcome = assertIs<DiscordWebhookClient.Outcome.Failed>(done.poll(5, TimeUnit.SECONDS))
        assertTrue(outcome.reason.contains("HttpTimeoutException"), outcome.reason)
        assertEquals(1, client.failed)
    }

    @Test
    fun `shutdown does not hang on a request Discord never answers`() {
        responses += hang()
        val done = outcomes()
        val client = client(requestTimeout = Duration.ofSeconds(30))
        client.offer("stuck", done::add)
        client.offer("waiting", done::add)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (received.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)

        val started = System.nanoTime()
        client.shutdown(Duration.ofMillis(200))
        val took = Duration.ofNanos(System.nanoTime() - started)

        assertTrue(took < Duration.ofSeconds(3), "shutdown took $took")
        assertFalse(client.isRunning)
        assertEquals(2, client.dropped, "the interrupted and the queued message are dropped and counted")
        assertEquals(listOf(DiscordWebhookClient.Outcome.Dropped, DiscordWebhookClient.Outcome.Dropped), done.toList())
        assertFalse(client.offer("after shutdown", done::add))
        assertEquals(3, client.dropped)
    }

    @Test
    fun `shutdown sends what is queued when Discord answers within the drain time`() {
        val client = client()
        repeat(5) { client.offer("m$it") }

        client.shutdown(Duration.ofSeconds(3))

        assertEquals(5, received.size)
        assertEquals(5, client.sent)
        assertFalse(client.isRunning)
    }

    @Test
    fun `failures are logged without the token`() {
        responses += respond(404, """{"message":"Unknown Webhook","code":10015}""")
        val done = outcomes()
        client().offer("x", done::add)
        val outcome = assertIs<DiscordWebhookClient.Outcome.Failed>(done.poll(5, TimeUnit.SECONDS))
        assertTrue(outcome.reason.contains("check discord-webhook.url"))

        // Nothing listens on this port: the connection error names the target.
        val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }
        client(target = URI("http://127.0.0.1:$port/api/webhooks/123/$token")).offer("y", done::add)
        assertIs<DiscordWebhookClient.Outcome.Failed>(done.poll(10, TimeUnit.SECONDS))

        assertTrue(logLines.size >= 2)
        // tearDown asserts that no line contains the token.
    }
}
