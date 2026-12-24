package ufpe

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.delay
import org.jdbi.v3.core.Handle
import org.jdbi.v3.core.Jdbi
import java.io.IOException
import java.time.Duration.between
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
import java.time.format.DateTimeParseException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toKotlinDuration

data class Request(
    val url: String,
    val type: ContentType,
    val journalId: Long? = null,
    val articleId: Long? = null,
    val headers: Map<String, String> = emptyMap(),
)

sealed interface Answer {
    /** [notFound] is a result, not a failure: the source was asked and does not have it. */
    class Saved(val original: Original, val notFound: Boolean) : Answer
    class Failed(val error: String) : Answer
}

/** The service asked for a wait too long to sit through. The request stays pending for the next time. */
class StopForNow(message: String) : Exception(message)

/**
 * Makes the requests of one run, following the rules every API shares: respect the speed limit, save the
 * answer before reading it, try again after a temporary error, and never repeat what is already done.
 */
class Fetcher(
    private val jdbi: Jdbi,
    private val client: HttpClient,
    private val originals: Originals,
    private val limiter: RateLimiter,
    private val secrets: Secrets,
    private val runId: Long,
) {
    /**
     * [again] asks once more even if the address was already done, for a list whose cursor expired.
     * [errorIn] finds an error that the HTTP status alone does not show, and returns its text.
     */
    suspend fun fetch(request: Request, again: Boolean = false, errorIn: (Original) -> String? = { null }): Answer {
        val requestId = jdbi.inTransaction<Long, Exception> { register(it, request) }
        if (!again) alreadyDone(requestId)?.let { return it }
        setPending(requestId)

        var temporaryErrors = 0
        var tooManyRequests = 0
        while (true) {
            limiter.waitTurn()
            val response = try {
                val received = client.get(request.url) { request.headers.forEach { (name, value) -> header(name, value) } }
                Response(received, received.bodyAsBytes())
            } catch (e: IOException) {
                val error = secrets.cleanText("${e::class.simpleName}: ${e.message}")
                recordTry(requestId, null, error)
                if (++temporaryErrors > MAX_RETRIES) return fail(requestId, error)
                delay(FIRST_WAIT * (1 shl (temporaryErrors - 1)))
                continue
            }

            val status = response.http.status.value
            when {
                status == 200 || status == 404 -> return save(requestId, request, response, errorIn)

                status == 429 -> {
                    recordTry(requestId, status, "Too many requests")
                    limiter.slowDown()
                    val wait = retryAfter(response.http) ?: DEFAULT_429_WAIT
                    if (wait > LONGEST_WAIT || ++tooManyRequests > MAX_429) {
                        throw StopForNow("The service asked to wait $wait. Run the same command later to continue.")
                    }
                    delay(wait)
                }

                status in 500..599 -> {
                    recordTry(requestId, status, "HTTP $status")
                    if (++temporaryErrors > MAX_RETRIES) return fail(requestId, "HTTP $status")
                    delay(maxOf(FIRST_WAIT * (1 shl (temporaryErrors - 1)), retryAfter(response.http) ?: Duration.ZERO)
                        .coerceAtMost(LONGEST_WAIT))
                }

                else -> {
                    recordTry(requestId, status, "HTTP $status")
                    return fail(requestId, "HTTP $status")
                }
            }
        }
    }

    /** The answer already saved in this run for this address, without asking the service. */
    fun saved(request: Request): Answer.Saved? = jdbi.withHandle<Long?, Exception> { db ->
        find(db, secrets.cleanUrl(request.url))
    }?.let(::alreadyDone)

    /**
     * For a list that starts again: forgets the pages that were asked for but never arrived, because their
     * cursors no longer work. A page that did arrive with an error keeps its original and its error text.
     */
    fun discardUnfinished(addressStart: String) = jdbi.useTransaction<Exception> { db ->
        val unfinished = "run_id = :run and starts_with(url, :start) and status <> 'done'"
        val hasOriginal = "exists (select 1 from raw_document d where d.request_id = request.id)"
        for (sql in listOf(
            "delete from request where $unfinished and not $hasOriginal",
            "update request set status = 'done' where $unfinished and $hasOriginal",
        )) db.createUpdate(sql).bind("run", runId).bind("start", addressStart).execute()
    }

    private class Response(val http: HttpResponse, val body: ByteArray)

    private fun register(db: Handle, request: Request): Long {
        val url = secrets.cleanUrl(request.url)
        db.createUpdate(
            """
            insert into request (run_id, journal_id, article_id, url) values (:run, :journal, :article, :url)
            on conflict (run_id, url) do nothing
            """
        ).bind("run", runId).bind("journal", request.journalId).bind("article", request.articleId).bind("url", url).execute()
        return find(db, url)!!
    }

    private fun find(db: Handle, url: String): Long? =
        db.createQuery("select id from request where run_id = :run and url = :url")
            .bind("run", runId).bind("url", url).mapTo(Long::class.javaObjectType).findOne().orElse(null)

    private fun alreadyDone(requestId: Long): Answer.Saved? = jdbi.withHandle<Answer.Saved?, Exception> { db ->
        val httpStatus = db.createQuery("select http_status from request where id = :id and status = 'done'")
            .bind("id", requestId).mapTo(Int::class.javaObjectType).findOne().orElse(null)
        httpStatus?.let { Answer.Saved(originals.latest(db, requestId)!!, notFound = it == 404) }
    }

    /** The original is committed first, so an answer that cannot be read is still kept. */
    private fun save(requestId: Long, request: Request, response: Response, errorIn: (Original) -> String?): Answer {
        val status = response.http.status.value
        val id = jdbi.inTransaction<Long, Exception> { db ->
            recordTry(db, requestId, status, null)
            originals.save(db, requestId, request.type, response.body)
        }
        val original = Original(id, response.body)
        errorIn(original)?.let { return fail(requestId, it) }
        setStatus(requestId, "done", null)
        return Answer.Saved(original, notFound = status == 404)
    }

    private fun fail(requestId: Long, error: String): Answer.Failed {
        setStatus(requestId, "failed", error)
        return Answer.Failed(error)
    }

    private fun setPending(requestId: Long) = setStatus(requestId, "pending", null)

    private fun setStatus(requestId: Long, status: String, error: String?) = jdbi.useHandle<Exception> { db ->
        db.createUpdate("update request set status = :status, error = :error where id = :id")
            .bind("status", status).bind("error", error).bind("id", requestId).execute()
    }

    private fun recordTry(requestId: Long, httpStatus: Int?, error: String?) =
        jdbi.useHandle<Exception> { recordTry(it, requestId, httpStatus, error) }

    private fun recordTry(db: Handle, requestId: Long, httpStatus: Int?, error: String?) {
        db.createUpdate(
            """
            update request set attempts = attempts + 1, http_status = :http, last_tried_at = now(), error = :error
            where id = :id
            """
        ).bind("http", httpStatus).bind("error", error).bind("id", requestId).execute()
    }

    companion object {
        const val MAX_RETRIES = 3
        const val MAX_429 = 5
        val FIRST_WAIT = 5.seconds
        val DEFAULT_429_WAIT = 1.minutes
        val LONGEST_WAIT = 15.minutes

        fun httpClient(contactEmail: String?) = HttpClient(Java) {
            install(UserAgent) { 
                agent = if (contactEmail == null) "metadata-collector/$codeVersion"
                else "ufpe-metadata/$codeVersion (mailto:$contactEmail)"
            }
            install(HttpTimeout) {
                connectTimeoutMillis = 30_000
                requestTimeoutMillis = 120_000
            }
        }

        /** Seconds, or a date. */
        internal fun retryAfter(response: HttpResponse): Duration? {
            val value = response.headers[HttpHeaders.RetryAfter]?.trim() ?: return null
            value.toLongOrNull()?.let { return it.seconds.coerceAtLeast(Duration.ZERO) }
            return try {
                between(Instant.now(), ZonedDateTime.parse(value, RFC_1123_DATE_TIME).toInstant())
                    .toKotlinDuration().coerceAtLeast(Duration.ZERO)
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }
}
