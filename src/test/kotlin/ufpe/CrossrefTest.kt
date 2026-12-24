package ufpe

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class CrossrefTest {
    private val jdbi = TestDatabase.jdbi
    private val realRecord = javaClass.getResource("/crossref-267410.xml")!!.readBytes()

    @Test
    fun `a real record is read completely`() {
        val unknown = mutableListOf<String>()
        val record = CrossrefRecord.parse(realRecord, unknown::add)
        fun values(field: String) = record.values.filter { it.field == field }

        assertEquals(emptyList(), unknown)
        assertEquals("10.51359/2525-5649.2026.267410", record.externalId)
        assertEquals(3, values("journal_article/titles/title").size)
        assertEquals(listOf("pt", "en", "es"), values("journal_article/abstract").map { it.language })
        assertEquals(listOf(1, 2), values("journal_article/contributors/person_name/ORCID").map { it.authorPosition })
        assertEquals(listOf("2026-12-14"), values("journal_article/publication_date").map { it.value })
        assertEquals(listOf("pt"), values("journal_article@language").map { it.value })
        assertEquals(39, record.references.size)
        assertTrue(record.references.all { it.text != null })
    }

    @Test
    fun `an element without a place is reported, and a subtitle stays with its title`() {
        val unknown = mutableListOf<String>()
        val record = CrossrefRecord.parse(
            xml("10.1/a", "<titles><title>One</title></titles><titles><title>Two</title><subtitle>Sub</subtitle></titles><novelty>x</novelty>"),
            unknown::add,
        )
        assertEquals(listOf("journal_article/novelty"), unknown)
        assertEquals(2, record.values.single { it.field.endsWith("subtitle") }.position)
    }

    private fun xml(doi: String, article: String) = """
        <crossref_result xmlns="http://www.crossref.org/qrschema/3.0"><query_result><body><query status="resolved">
        <doi type="journal_article">$doi</doi><doi_record><crossref><journal><journal_article>$article</journal_article></journal></crossref></doi_record>
        </query></body></query_result></crossref_result>
    """.trimIndent().toByteArray()

    private fun page(total: Int, next: String, vararg items: Pair<String, String>) =
        items.joinToString(",", """{"message":{"total-results":$total,"next-cursor":"$next","items":[""", "]}}") { (doi, type) ->
            """{"DOI":"$doi","type":"$type"}"""
        }

    private var broken = true
    private val asked = mutableListOf<String>()

    private fun TestScope.collector(runId: Long): CrossrefCollector {
        val client = HttpClient(MockEngine { request ->
            val url = request.url.toString().also(asked::add)
            when {
                "/journals/9999-9999/" in url -> respond("Resource not found.", HttpStatusCode.NotFound)
                "cursor=*" in url || "cursor=%2A" in url -> respond(page(3, if (broken) "old" else "new", "10.1/a" to "journal-article", "10.1/issue" to "journal-issue"))
                "cursor=old" in url -> respond("""{"status":"failed","message":[{"type":"cursor-invalid"}]}""", HttpStatusCode.NotFound)
                "cursor=new" in url -> respond(page(3, "end", "10.1/b(1)" to "journal-article"))
                else -> respond(xml(url.substringAfter("/works/").substringBefore("/transform"), "<titles><title>T</title></titles>"))
            }
        })
        val fetcher = Fetcher(
            jdbi, client, Originals(Files.createTempDirectory("originals")),
            RateLimiter(1.milliseconds, testTimeSource), Secrets(), runId,
        )
        return CrossrefCollector(fetcher, fetcher, Records(jdbi), {}, rows = 2)
    }

    @Test
    fun `a list whose cursor expired starts again, and repeating the command adds nothing`() = runTest {
        val runs = Runs(jdbi)
        jdbi.useHandle<Exception> { it.execute("update run set finished_at = now() where finished_at is null") }
        Journals(jdbi).save(listOf(JournalEntry("test", "Test", listOf("1111-1111", "9999-9999"), "not_marked", true, "2026-12-24")))
        val journals = Journals(jdbi).inStudy().filter { it.portalPath == "test" }
        val runId = runs.continueOrStart(Source.CROSSREF)

        val first = collector(runId).collect(journals)
        assertEquals(1, first.failures)

        broken = false
        val second = collector(runId).collect(journals)
        assertEquals(0, second.failures)
        assertEquals(2, second.articles)

        asked.clear()
        assertEquals(0, collector(runId).collect(journals).failures)
        assertEquals(emptyList(), asked)

        val saved = jdbi.withHandle<Int, Exception> { db ->
            db.createQuery(
                """
                select count(*) from source_record s join raw_document d on d.id = s.raw_document_id
                join request r on r.id = d.request_id where r.run_id = :run
                """
            ).bind("run", runId).mapTo(Int::class.javaObjectType).one()
        }
        assertEquals(2, saved)
        runs.finish(runId)
    }
}
