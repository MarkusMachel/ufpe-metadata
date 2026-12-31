package ufpe

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class DoajTest {
    private val jdbi = TestDatabase.jdbi
    private val runs = Runs(jdbi)

    @Test
    fun `an article is read with its authors in order`() {
        val unknown = mutableListOf<String>()
        val record = DoajRecord.parse(
            Json.parseToJsonElement(
                """
                {"id": "x1", "bibjson": {"title": "T", "year": "2022", "keywords": ["a", "b"],
                 "identifier": [{"type": "doi", "id": "10.1/a"}, {"type": "eissn", "id": "1111-1111"}],
                 "author": [{"name": "Ana", "affiliations": ["UFPE", "USP"]}, {"name": "Bia", "orcid_id": "https://orcid.org/0"}],
                 "journal": {"issns": ["1111-1111"], "volume": "3"}, "novelty": "x"}}
                """
            ).jsonObject,
            unknown::add,
        )
        fun values(field: String) = record.values.filter { it.field == field }.map { Triple(it.authorPosition, it.position, it.value) }

        assertEquals(listOf("bibjson.novelty"), unknown)
        assertEquals("x1", record.externalId)
        assertEquals(listOf(Triple(1, 1, "UFPE"), Triple(1, 2, "USP")), values("bibjson.author.affiliations"))
        assertEquals(listOf(Triple(2, 1, "https://orcid.org/0")), values("bibjson.author.orcid_id"))
        assertEquals(listOf(Triple(null, 1, "10.1/a")), values("bibjson.identifier:doi"))
        assertEquals(2, values("bibjson.keywords").size)
    }

    /** Five articles, two per page, and no more than three results per search. */
    private val years = mapOf("a" to 2020, "b" to 2020, "c" to 2020, "d" to 2018, "e" to 2015)
    private var lost: String? = null
    private var requests = 0

    private fun TestScope.collector(runId: Long): DoajCollector {
        val client = HttpClient(MockEngine { request ->
            requests++
            val url = request.url.toString()
            when {
                "/journals/issn:2222-2222" in url -> respond("""{"total": 1, "results": [{}]}""")
                "/journals/" in url -> respond("""{"total": 0, "results": []}""")
                else -> {
                    val year = Regex("bibjson.year:(\\d+)").find(url)?.groupValues?.get(1)?.toInt()
                    val found = years.filterValues { year == null || it == year }.keys.toList()
                    val page = Regex("page=(\\d+)").find(url)!!.groupValues[1].toInt()
                    val items = found.drop((page - 1) * 2).take(2).filter { it != lost }
                    respond(items.joinToString(",", """{"total": ${found.size}, "results": [""", "]}") { """{"id": "$it", "bibjson": {"title": "T"}}""" })
                }
            }
        })
        val fetcher = Fetcher(
            jdbi, client, Originals(Files.createTempDirectory("originals")), RateLimiter(1.milliseconds, testTimeSource), Secrets(), runId,
        )
        return DoajCollector(fetcher, Records(jdbi), Listings(jdbi, runId), {}, pageSize = 2, limit = 3)
    }

    private fun count(sql: String, runId: Long) = jdbi.withHandle<Int, Exception> { db ->
        db.createQuery(sql).bind("run", runId).mapTo(Int::class.javaObjectType).one()
    }

    @Test
    fun `a list over the limit is read by year, and a gap is noticed`() = runTest {
        Journals(jdbi).save(
            listOf(
                JournalEntry("listed", "Listed", listOf("3333-3333", "2222-2222"), "not_marked", true, "2026-12-24"),
                JournalEntry("unlisted", "Unlisted", listOf("4444-4444"), "not_marked", true, "2026-12-24"),
            )
        )
        val journals = Journals(jdbi).inStudy().filter { it.portalPath in setOf("listed", "unlisted") }
        val runId = runs.continueOrStart(Source.DOAJ)
        val records = """
            select count(*) from source_record s join raw_document d on d.id = s.raw_document_id
            join request r on r.id = d.request_id where r.run_id = :run
        """

        lost = "c"
        assertEquals(1, collector(runId).collect(journals).failures)
        assertEquals(0, count(records, runId))

        lost = null
        val result = collector(runId).collect(journals)
        assertEquals(0, result.failures)
        assertEquals(5, result.articles)
        assertEquals(5, count(records, runId))
        assertEquals(1, count("select count(*) from journal_listing where run_id = :run and is_listed and article_count = 5", runId))
        assertEquals(1, count("select count(*) from journal_listing where run_id = :run and not is_listed and article_count is null", runId))

        requests = 0
        collector(runId).collect(journals)
        assertEquals(0, requests)
        assertEquals(5, count(records, runId))
        runs.finish(runId)
    }
}
