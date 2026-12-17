package dev.coughlin.deathban.webhook

import dev.coughlin.deathban.config.WebhookUrl
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger

/**
 * Posts messages to one Discord webhook from a single background thread.
 *
 * [offer] never blocks: a full queue drops the message and counts it. The worker sends
 * one message at a time, at most one every [minInterval] (2 s keeps under Discord's
 * 30 messages a minute per channel), waits out a 429's `retry_after` and an exhausted
 * bucket's `X-RateLimit-Reset-After`, retries a 502, 503 or 504 after [gatewayBackoff]
 * (twice that the second time), and gives every request [requestTimeout].
 * Nothing it logs contains the webhook token.
 */
class DiscordWebhookClient internal constructor(
    private val target: URI,
    private val label: String,
    private val logger: Logger,
    private val userAgent: String,
    capacity: Int = DEFAULT_CAPACITY,
    private val minInterval: Duration = Duration.ofSeconds(2),
    private val requestTimeout: Duration = Duration.ofSeconds(10),
    connectTimeout: Duration = Duration.ofSeconds(5),
    private val maxRetryAfter: Duration = Duration.ofMinutes(5),
    private val maxAttempts: Int = 3,
    private val gatewayBackoff: Duration = Duration.ofSeconds(2),
) {
    constructor(url: WebhookUrl, logger: Logger, userAgent: String) : this(url.uri, url.masked, logger, userAgent)

    sealed interface Outcome {
        data class Sent(
            val status: Int,
        ) : Outcome

        data class Failed(
            val reason: String,
        ) : Outcome

        data object Dropped : Outcome
    }

    private class Job(
        val content: String,
        val done: ((Outcome) -> Unit)?,
    )

    private val queue = ArrayBlockingQueue<Job>(capacity)
    private val http =
        HttpClient
            .newBuilder()
            .connectTimeout(connectTimeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()
    private val sentCount = AtomicLong()
    private val droppedCount = AtomicLong()
    private val failedCount = AtomicLong()

    @Volatile private var accepting = true

    // System.nanoTime() before which the next request must not start.
    private var notBefore = System.nanoTime()

    private val worker =
        Thread(::run, "DeathBanPro-Discord-webhook").apply {
            isDaemon = true
            start()
        }

    val sent: Long get() = sentCount.get()
    val dropped: Long get() = droppedCount.get()
    val failed: Long get() = failedCount.get()
    val queued: Int get() = queue.size

    /**
     * Queues [content] for sending and returns at once. Returns false, and reports
     * [Outcome.Dropped] to [done], when the queue is full or the client is shut down.
     * [done] runs on the webhook thread for a message that was queued.
     */
    fun offer(
        content: String,
        done: ((Outcome) -> Unit)? = null,
    ): Boolean {
        val job = Job(content, done)
        if (accepting && queue.offer(job)) {
            // shutdown can start between the check and the offer; the worker may have drained already.
            if (accepting || !queue.remove(job)) return true
        }
        drop(job, if (accepting) "the queue is full" else "the webhook is shutting down")
        return false
    }

    /**
     * Stops accepting messages, lets the worker send what is queued for up to [drain],
     * then interrupts it. Returns within about [drain] plus one second, whatever Discord does.
     */
    fun shutdown(drain: Duration = Duration.ZERO) {
        accepting = false
        worker.join(drain.toMillis().coerceAtLeast(1))
        if (worker.isAlive) {
            worker.interrupt()
            worker.join(JOIN_AFTER_INTERRUPT_MS)
        }
        http.shutdownNow()
    }

    internal val isRunning: Boolean get() = worker.isAlive

    private fun run() {
        var current: Job? = null
        try {
            while (true) {
                current = if (accepting) queue.poll(POLL_MS, TimeUnit.MILLISECONDS) else queue.poll()
                val job = current
                if (job == null) {
                    if (accepting) continue else break
                }
                waitUntil(notBefore)
                deliver(job)
                current = null
            }
        } catch (ignored: InterruptedException) {
            // shutdown interrupted a wait or a request. That message was not sent.
            current?.let { drop(it, "the webhook was shut down") }
        } finally {
            generateSequence { queue.poll() }.forEach { drop(it, "the webhook was shut down") }
        }
    }

    private fun deliver(job: Job) {
        val request =
            HttpRequest
                .newBuilder(target)
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .header("User-Agent", userAgent)
                .POST(HttpRequest.BodyPublishers.ofString(DiscordMarkdown.payload(job.content), StandardCharsets.UTF_8))
                .build()
        var attempt = 0
        while (true) {
            attempt++
            val started = System.nanoTime()
            notBefore = started + minInterval.toNanos()
            val response =
                try {
                    http.send(request, HttpResponse.BodyHandlers.ofString())
                } catch (e: IOException) {
                    fail(job, "request failed: ${redact(e.toString())}")
                    return
                }
            bucketExhausted(response)?.let { reset -> notBefore = maxOf(notBefore, System.nanoTime() + reset.toNanos()) }
            val status = response.statusCode()
            when {
                status in 200..299 -> {
                    sentCount.incrementAndGet()
                    report(job, Outcome.Sent(status))
                    return
                }
                status == 429 -> {
                    val wait = retryAfter(response)
                    notBefore = maxOf(notBefore, System.nanoTime() + wait.toNanos())
                    if (attempt >= maxAttempts) {
                        fail(job, "rate limited (HTTP 429) $attempt times")
                        return
                    }
                    logger.warning("Discord webhook $label is rate limited; retrying in ${wait.toMillis()} ms")
                    waitUntil(notBefore)
                }
                // Discord's gateway errors: the message was not posted, and Discord asks for a
                // retry. Failed at once, a brief Discord outage lost every ban post in it.
                status in RETRY_STATUSES && attempt < maxAttempts -> {
                    val wait = gatewayBackoff.multipliedBy(attempt.toLong())
                    notBefore = maxOf(notBefore, System.nanoTime() + wait.toNanos())
                    logger.warning("Discord webhook $label answered HTTP $status; retrying in ${wait.toMillis()} ms")
                    waitUntil(notBefore)
                }
                else -> {
                    val hint = if (status == 401 || status == 404) "; check discord-webhook.url" else ""
                    fail(job, "HTTP $status$hint")
                    return
                }
            }
        }
    }

    /** Discord's `retry_after` (seconds, from the JSON body), else `Retry-After`, capped at [maxRetryAfter]. */
    internal fun retryAfter(response: HttpResponse<String>): Duration {
        val seconds =
            RETRY_AFTER_JSON
                .find(response.body().orEmpty())
                ?.groupValues
                ?.get(1)
                ?.toDoubleOrNull()
                ?: response
                    .headers()
                    .firstValue("Retry-After")
                    .orElse(null)
                    ?.toDoubleOrNull()
                ?: 1.0
        return secondsToDuration(seconds)
    }

    private fun bucketExhausted(response: HttpResponse<String>): Duration? {
        val remaining = response.headers().firstValue("X-RateLimit-Remaining").orElse(null) ?: return null
        if (remaining != "0") return null
        val reset =
            response
                .headers()
                .firstValue("X-RateLimit-Reset-After")
                .orElse(null)
                ?.toDoubleOrNull() ?: return null
        return secondsToDuration(reset)
    }

    private fun secondsToDuration(seconds: Double): Duration {
        if (!seconds.isFinite() || seconds <= 0) return Duration.ZERO
        val millis = (seconds * 1000).toLong()
        return Duration.ofMillis(millis).coerceAtMost(maxRetryAfter)
    }

    private fun waitUntil(deadline: Long) {
        val wait = deadline - System.nanoTime()
        if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait)
    }

    private fun fail(
        job: Job,
        reason: String,
    ) {
        failedCount.incrementAndGet()
        logger.warning("Discord webhook $label: message not delivered, $reason")
        report(job, Outcome.Failed(reason))
    }

    private fun drop(
        job: Job,
        reason: String,
    ) {
        val total = droppedCount.incrementAndGet()
        if (total == 1L || total % DROP_LOG_EVERY == 0L) {
            logger.warning("Discord webhook $label: dropped a message because $reason ($total dropped so far)")
        }
        report(job, Outcome.Dropped)
    }

    private fun report(
        job: Job,
        outcome: Outcome,
    ) {
        val done = job.done ?: return
        try {
            done(outcome)
        } catch (e: RuntimeException) {
            logger.warning("Discord webhook callback failed: ${redact(e.toString())}")
        }
    }

    private fun redact(text: String): String = WebhookUrl.redact(text.replace(target.toString(), label))

    companion object {
        const val DEFAULT_CAPACITY = 100
        private const val POLL_MS = 250L
        private const val JOIN_AFTER_INTERRUPT_MS = 1000L
        private const val DROP_LOG_EVERY = 50L
        private val RETRY_STATUSES = setOf(502, 503, 504)
        private val RETRY_AFTER_JSON = Regex("\"retry_after\"\\s*:\\s*([0-9]+(?:\\.[0-9]+)?)")
    }
}
