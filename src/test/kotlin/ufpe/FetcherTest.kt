package ufpe

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** Runs against a real PostgreSQL in a temporary container, and a pretend web server. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FetcherTest {
    private val runs = Runs(jdbi)
    private val dataDir = Files.createTempDirectory("originals")
    private val request = Request("https://api.test/works?cursor=*&api_key=k1", ContentType.JSON)

    // A finished earlier run, so that each test starts its own.
    private val runId = jdbi.withHandle<Long, Exception> { db ->
        db.execute("update run set finished_at = now() where finished_at is null")
        runs.continueOrStart(Source.CROSSREF)
    }

    private var calls = 0

    private fun TestScope.fetcher(answer: MockRequestHandleScope.(call: Int) -> HttpResponseData) = Fetcher(
        jdbi, HttpClient(MockEngine { answer(++calls) }), Originals(dataDir),
        RateLimiter(1.milliseconds, testTimeSource), Secrets(listOf("k1")), runId,
    )

    private fun column(name: String): String? = jdbi.withHandle<String?, Exception> { db ->
        db.createQuery("select $name::text from request where run_id = :run").bind("run", runId)
            .mapTo(String::class.java).findOne().orElse(null)
    }

    @Test
    fun `an answer is saved as received and not asked for twice`() = runTest {
        val fetcher = fetcher { respond("""{"título": 1}""") }
        val first = assertIs<Answer.Saved>(fetcher.fetch(request))
        val second = assertIs<Answer.Saved>(fetcher.fetch(request))
        assertEquals(1, calls)
        assertEquals(first.original.id, second.original.id)
        assertEquals("""{"título": 1}""", second.original.text)
        assertEquals("https://api.test/works?cursor=*", column("url"))
        assertEquals("done", column("status"))
    }

    @Test
    fun `an expired list can be asked for again, keeping both originals`() = runTest {
        val fetcher = fetcher { respond("page $it") }
        val first = assertIs<Answer.Saved>(fetcher.fetch(request))
        val second = assertIs<Answer.Saved>(fetcher.fetch(request, again = true))
        assertNotEquals(first.original.id, second.original.id)
        assertEquals("page 2", assertIs<Answer.Saved>(fetcher.fetch(request)).original.text)
    }

    @Test
    fun `not found is a result`() = runTest {
        val fetcher = fetcher { respond("no", HttpStatusCode.NotFound) }
        assertTrue(assertIs<Answer.Saved>(fetcher.fetch(request)).notFound)
        assertTrue(assertIs<Answer.Saved>(fetcher.fetch(request)).notFound)
        assertEquals(1, calls)
        assertEquals("done", column("status"))
    }

    @Test
    fun `a temporary error is tried again`() = runTest {
        val fetcher = fetcher { if (it < 3) respond("", HttpStatusCode.BadGateway) else respond("ok") }
        assertIs<Answer.Saved>(fetcher.fetch(request))
        assertEquals("3", column("attempts"))
        assertEquals(null, column("error"))
    }

    @Test
    fun `after three retries the request fails, and a later try can still succeed`() = runTest {
        val fetcher = fetcher { if (it <= 4) throw IOException("lost https://api.test/?api_key=k1") else respond("ok") }
        assertIs<Answer.Failed>(fetcher.fetch(request))
        assertEquals(4, calls)
        assertEquals("failed", column("status"))
        assertEquals("IOException: lost https://api.test/?api_key=***", column("error"))
        assertIs<Answer.Saved>(fetcher.fetch(request))
    }

    @Test
    fun `too many requests waits as long as asked`() = runTest {
        val fetcher = fetcher {
            if (it == 1) respond("", HttpStatusCode.TooManyRequests, headersOf("Retry-After", "90")) else respond("ok")
        }
        assertIs<Answer.Saved>(fetcher.fetch(request))
        assertTrue(currentTime >= 90_000)
    }

    @Test
    fun `a very long wait stops the run and leaves the request pending`() = runTest {
        val fetcher = fetcher { respond("", HttpStatusCode.TooManyRequests, headersOf("Retry-After", "30000")) }
        assertFailsWith<StopForNow> { fetcher.fetch(request) }
        assertEquals("pending", column("status"))
        assertFailsWith<IllegalStateException> { runs.finish(runId) }
        assertEquals(runId, runs.continueOrStart(Source.CROSSREF))
    }

    @Test
    fun `an error inside a successful answer fails, but the original is kept`() = runTest {
        val fetcher = fetcher { respond("<error code='badResumptionToken'/>") }
        val answer = fetcher.fetch(request) { if ("<error" in it.text) "badResumptionToken" else null }
        assertEquals("badResumptionToken", assertIs<Answer.Failed>(answer).error)
        assertEquals("1", column("(select count(*) from raw_document where request_id = request.id)"))
    }

    @Test
    fun `bytes that are not valid text go to a file and come back the same`() = runTest {
        val body = byteArrayOf(0x3c, 0xE7.toByte(), 0x00, 0x3e)
        val fetcher = fetcher { respond(body) }
        fetcher.fetch(request)
        assertContentEquals(body, assertIs<Answer.Saved>(fetcher.fetch(request)).original.body)
        assertEquals(1, calls)
    }

    @Test
    fun `originals cannot be changed`() = runTest {
        fetcher { respond("ok") }.fetch(request)
        assertFailsWith<Exception> { jdbi.useHandle<Exception> { it.execute("update raw_document set content = 'x'") } }
        assertFailsWith<Exception> { jdbi.useHandle<Exception> { it.execute("delete from raw_document") } }
    }

    @Test
    fun `a finished run is followed by a new one`() = runTest {
        fetcher { respond("ok") }.fetch(request)
        runs.finish(runId)
        assertNotEquals(runId, runs.continueOrStart(Source.CROSSREF))
        assertTrue(runs.list().first { it.id == runId }.let { it.finished && it.done == 1 })
    }

    @Test
    fun `the database has the fourteen tables of the plan`() {
        val tables = jdbi.withHandle<List<String>, Exception> { db ->
            db.createQuery("select tablename::text from pg_tables where schemaname = 'public' and tablename <> 'flyway_schema_history' order by 1")
                .mapTo(String::class.java).list()
        }
        assertEquals(
            listOf(
                "article", "field", "field_value", "identifier_check", "issue", "journal", "journal_field",
                "journal_listing", "pdf_file", "raw_document", "reference", "request", "run", "source_record",
            ),
            tables,
        )
    }

    private val jdbi get() = TestDatabase.jdbi
}
