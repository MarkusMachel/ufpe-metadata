package ufpe

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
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
class OaiTest {
    private val jdbi = TestDatabase.jdbi
    private val unknown = mutableListOf<String>()

    private fun real(format: OaiFormat): List<OaiRecord> =
        parseXml(javaClass.getResource("/oai-${format.prefix}.xml")!!.readBytes())
            .children("ListRecords").single().children("record").map { format.parse(it, unknown::add) }

    private fun OaiRecord.values(field: String) = record.values.filter { it.field == field }

    @Test
    fun `a real MARCXML record brings ORCID and affiliation, and the issue date`() {
        val (article, deleted) = real(OaiFormat.MARCXML)
        assertEquals(emptyList(), unknown)
        assertEquals(267410, article.ojsNumber)
        assertEquals(listOf(1, 2), article.values("100/720\$0:orcid").map { it.authorPosition })
        assertEquals(2, article.values("100/720\$u").size)
        assertEquals("2026-11-24 20:42:50", article.values("260\$c").single().value)
        assertEquals("10.51359/2525-5649.2026.267410", article.values("024\$a").single().value)
        assertTrue(deleted.record.isDeleted)
    }

    @Test
    fun `a real Dublin Core record brings every language, and mixed elements are told apart`() {
        val (article, deleted) = real(OaiFormat.DUBLIN_CORE)
        assertEquals(emptyList(), unknown)
        assertEquals(setOf("pt-BR", "es-ES", "en-US"), article.values("dc:title").map { it.language }.toSet())
        assertEquals(12, article.values("dc:subject").size)
        assertEquals("10.51359/2525-5649.2026.267410", article.values("dc:identifier:doi").single().value)
        assertEquals("2525-5649", article.values("dc:source:issn").single().value)
        assertEquals("https://creativecommons.org/licenses/by-nc/4.0", article.values("dc:rights:licence").single().value)
        assertEquals(2026, article.publishedYear)
        assertTrue(deleted.record.isDeleted)
    }

    @Test
    fun `a website is not taken for an ORCID`() {
        val record = parseXml(
            """
            <record><header><identifier>oai:x:article/7</identifier></header><metadata><record>
            <datafield tag="100"><subfield code="a">Ana</subfield><subfield code="0">http://lattes.cnpq.br/1</subfield>
            <subfield code="0">https://orcid.org/0</subfield></datafield></record></metadata></record>
            """.trimIndent().toByteArray()
        )
        val article = OaiFormat.MARCXML.parse(record)
        assertEquals("http://lattes.cnpq.br/1", article.values("100/720\$0:website").single().value)
        assertEquals("https://orcid.org/0", article.values("100/720\$0:orcid").single().value)
    }

    private var expired = true
    private var requests = 0

    /** Three articles on two pages, one of them also with an old "deleted" record. The first token no longer works. */
    private fun TestScope.collector(runId: Long): OaiCollector {
        fun record(n: Int) = """<record><header><identifier>oai:x:article/$n</identifier></header><metadata><dc xmlns:dc="d">
            <dc:date>2021-02-03</dc:date><dc:identifier>10.1234/x.$n</dc:identifier></dc></metadata></record>"""
        val removed = """<record><header status="deleted"><identifier>oai:x:article/9003</identifier><datestamp>2020</datestamp></header></record>"""
        fun page(content: String) = """<OAI-PMH>$content</OAI-PMH>"""
        val client = HttpClient(MockEngine { request ->
            requests++
            val url = request.url.toString()
            respond(
                when {
                    "Identify" in url -> page("<Identify><toolkit><version>3.3.0.25</version></toolkit></Identify>")
                    "resumptionToken=old" in url -> page("""<error code="badResumptionToken">expired</error>""")
                    "resumptionToken=new" in url -> page("""<ListRecords>$removed${record(9003)}<resumptionToken completeListSize="4"/></ListRecords>""")
                    else -> page("""<ListRecords>${record(9001)}${record(9002)}<resumptionToken completeListSize="4">${if (expired) "old" else "new"}</resumptionToken></ListRecords>""")
                        .also { expired = false }
                }
            )
        })
        val fetcher = Fetcher(
            jdbi, client, Originals(Files.createTempDirectory("originals")), RateLimiter(1.milliseconds, testTimeSource), Secrets(), runId,
        )
        return OaiCollector(fetcher, Records(jdbi), Articles(jdbi), { Runs(jdbi).setOjsVersion(runId, it) }, {})
    }

    private fun one(sql: String): String? = jdbi.withHandle<String?, Exception> { db ->
        db.createQuery("select ($sql)::text").mapTo(String::class.java).findOne().orElse(null)
    }

    @Test
    fun `an expired list starts again, articles are created once, and other sources are matched to them`() = runTest {
        Journals(jdbi).save(listOf(JournalEntry("harvested", "Harvested", listOf("5555-5555"), "not_marked", true, "2026-12-24")))
        val journals = Journals(jdbi).inStudy().filter { it.portalPath == "harvested" }
        val runs = Runs(jdbi)
        val runId = runs.continueOrStart(Source.OAI)

        val result = collector(runId).collect(journals)
        assertEquals(0, result.failures)
        assertEquals(3, result.articles)
        val harvested = "article a join journal j on j.id = a.journal_id where j.portal_path = 'harvested'"
        assertEquals("3", one("select count(*) from $harvested"))
        assertEquals("2021", one("select min(published_year) from $harvested"))
        assertEquals("3.3.0.25", one("select ojs_version from run where id = $runId"))

        requests = 0
        collector(runId).collect(journals)
        assertEquals(0, requests)
        runs.finish(runId)

        // One Crossref record found by its address, one by its DOI, and one by the number its DOI ends with.
        val records = Records(jdbi)
        records.saveFields(CrossrefRecord.SOURCE, CrossrefRecord.fields)
        val original = one("select max(id) from raw_document")!!.toLong()
        fun crossref(doi: String, address: String) = ParsedRecord(
            doi, listOf(Value("journal_article/doi_data/doi", doi), Value("journal_article/doi_data/resource", address)), emptyList(),
        )
        records.saveAll(
            CrossrefRecord.SOURCE, original,
            listOf(
                crossref("10.1234/other", "https://periodicos.ufpe.br/revistas/index.php/harvested/article/view/9001"),
                crossref("10.1234/X.9002", "https://elsewhere.org/2"),
                crossref("10.1234/y.9003", "https://elsewhere.org/3"),
            ),
        )
        Articles(jdbi).match()
        fun matched(doi: String) = one(
            "select s.matched_by || ' ' || a.ojs_number from source_record s join article a on a.id = s.article_id where s.source = 'crossref' and s.external_id = '$doi'"
        )
        assertEquals("landing_address 9001", matched("10.1234/other"))
        assertEquals("doi 9002", matched("10.1234/X.9002"))
        assertEquals("doi_suffix 9003", matched("10.1234/y.9003"))
    }
}
