package ufpe

import org.w3c.dom.Element
import org.xml.sax.SAXException
import java.net.URLEncoder

/**
 * Harvests every article of each journal in both formats: MARCXML brings ORCID and affiliation, Dublin Core
 * brings every language and the keywords. This is what creates the rows of the article table.
 */
class OaiCollector(
    private val fetcher: Fetcher,
    private val records: Records,
    private val articles: Articles,
    private val ojsVersion: (String) -> Unit,
    private val say: (String) -> Unit,
) {
    private class TokenExpired : Exception()

    private class Page(val originalId: Long, val records: List<Element>, val token: String?, val total: Int?)

    suspend fun collect(journals: List<Journal>): CollectionResult {
        OaiFormat.entries.forEach { records.saveFields(it.source, it.fields) }
        val unknown = sortedMapOf<String, Int>()
        val found = HashSet<Long>()
        var failures = 0
        for ((i, journal) in journals.withIndex()) {
            try {
                if (i == 0) version(journal)
                for (format in OaiFormat.entries) {
                    val pages = list(journal, format)
                    val all = HashSet<Long>()
                    val live = HashSet<Long>()
                    for (page in pages) {
                        val parsed = page.records.map { format.parse(it) { path -> unknown.merge("${format.source} $path", 1, Int::plus) } }
                        parsed.mapTo(all) { it.ojsNumber }
                        parsed.filterNot { it.record.isDeleted }.mapTo(live) { it.ojsNumber }
                        if (!records.isSaved(page.originalId)) articles.saveHarvest(journal.id, format, page.originalId, parsed, records)
                    }
                    say("${journal.portalPath} (${format.prefix}): ${live.size} articles, and ${all.size - live.size} deleted")
                    found += live
                }
            } catch (e: ListIncomplete) {
                failures++
                say("${journal.portalPath}: ${e.message}")
            }
        }
        return CollectionResult(found.size, failures, unknown)
    }

    private suspend fun version(journal: Journal) {
        val answer = ask(Request("${address(journal)}?verb=Identify", ContentType.XML, journal.id), false)
        parse(answer).descendant("toolkit")?.descendant("version")?.textContent?.trim()?.let(ojsVersion)
    }

    /** Starts again only when it must, since every page costs the portal about ten seconds. */
    private suspend fun list(journal: Journal, format: OaiFormat): List<Page> = try {
        read(journal, format, again = false)
    } catch (_: TokenExpired) {
        say("${journal.portalPath} (${format.prefix}): the list expired and starts again")
        fetcher.discardUnfinished("${address(journal)}?verb=ListRecords")
        try {
            read(journal, format, again = true)
        } catch (_: TokenExpired) {
            throw ListIncomplete("the list expired twice")
        }
    }

    private suspend fun read(journal: Journal, format: OaiFormat, again: Boolean): List<Page> {
        val pages = mutableListOf<Page>()
        var query = "metadataPrefix=${format.prefix}"
        while (true) {
            val answer = ask(Request("${address(journal)}?verb=ListRecords&$query", ContentType.XML, journal.id), again)
            val page = page(answer)
            pages += page
            val token = page.token ?: break
            query = "resumptionToken=${URLEncoder.encode(token, Charsets.UTF_8)}"
        }
        val total = pages.first().total ?: return pages
        // An article that was removed and published again appears twice, with different dates, and counts twice.
        val distinct = pages.flatMap { it.records }
            .map { it.descendant("identifier")!!.textContent to it.descendant("datestamp")?.textContent }.toSet().size
        // Something was published or removed while the pages were being read.
        if (distinct != total) if (again) throw ListIncomplete("the portal declares $total records but sent $distinct different ones") else throw TokenExpired()
        return pages
    }

    private fun page(answer: Answer.Saved): Page {
        val root = parse(answer)
        val list = root.children("ListRecords").firstOrNull()
        val token = list?.children("resumptionToken")?.firstOrNull()
        return Page(
            answer.original.id, list?.children("record").orEmpty(),
            token?.textContent?.trim()?.ifEmpty { null }, token?.getAttribute("completeListSize")?.toIntOrNull(),
        )
    }

    private fun parse(answer: Answer.Saved): Element = try {
        parseXml(answer.original.body)
    } catch (e: SAXException) {
        throw ListIncomplete("the portal sent a page that is not valid XML (${e.message})")
    }

    private suspend fun ask(request: Request, again: Boolean): Answer.Saved = when (val answer = fetcher.fetch(request, again, ::errorIn)) {
        is Answer.Failed -> if (answer.error == EXPIRED) throw TokenExpired() else throw ListIncomplete("stopped halfway (${answer.error})")
        is Answer.Saved -> if (answer.notFound) throw ListIncomplete("the portal answered 404") else answer
    }

    companion object {
        private const val EXPIRED = "badResumptionToken"
        private val ERROR = Regex("""<error\s+code="(\w+)"""")

        private fun address(journal: Journal) = "https://periodicos.ufpe.br/revistas/${journal.portalPath}/oai"

        /** OAI-PMH sends its errors with HTTP 200. An empty journal is a result, not an error. */
        private fun errorIn(original: Original): String? =
            ERROR.find(original.text.take(3000))?.groupValues?.get(1)?.takeIf { it != "noRecordsMatch" }
    }
}
