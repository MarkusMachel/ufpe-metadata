package ufpe

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.time.Year

/**
 * First asks whether DOAJ lists each journal, since an article can only be missing from DOAJ if it does.
 * Then reads the articles of the listed ones.
 */
class DoajCollector(
    private val fetcher: Fetcher,
    private val records: Records,
    private val listings: Listings,
    private val say: (String) -> Unit,
    private val pageSize: Int = 50,
    private val limit: Int = 1000,
) {
    suspend fun collect(journals: List<Journal>): CollectionResult {
        records.saveFields(DoajRecord.SOURCE, DoajRecord.fields)
        val unknown = sortedMapOf<String, Int>()
        var articles = 0
        var failures = 0
        for (journal in journals) {
            try {
                val count = journal(journal) { unknown.merge(it, 1, Int::plus) }
                say("${journal.portalPath}: ${count?.let { "$it articles" } ?: "not listed in DOAJ"}")
                articles += count ?: 0
            } catch (e: ListIncomplete) {
                failures++
                say("${journal.portalPath}: ${e.message}")
            }
        }
        return CollectionResult(articles, failures, unknown)
    }

    /** The number of articles, or null when the journal is not listed. */
    private suspend fun journal(journal: Journal, unknown: (String) -> Unit): Int? {
        var answer: Answer.Saved? = null
        for (issn in journal.issns) {
            answer = ask(Request("$API/journals/${encode("issn:$issn")}", ContentType.JSON, journal.id), false)
            if (total(answer) == 0) continue

            val pages = articles(issn, journal.id)
            val seen = HashSet<String>()
            for (page in pages) {
                // Read even when already saved, so that a repeated command still reports what it does not know.
                val parsed = page.items.map { DoajRecord.parse(it, unknown) }.filter { seen.add(it.externalId) }
                if (!records.isSaved(page.originalId)) records.saveAll(DoajRecord.SOURCE, page.originalId, parsed)
            }
            listings.save(journal.id, DoajRecord.SOURCE, answer.original.id, true, seen.size)
            return seen.size
        }
        if (answer != null) listings.save(journal.id, DoajRecord.SOURCE, answer.original.id, false, null)
        return null
    }

    private class Page(val originalId: Long, val items: List<JsonObject>)

    /** If the saved pages do not add up, because DOAJ changed in between, everything is asked for once more. */
    private suspend fun articles(issn: String, journalId: Long): List<Page> = try {
        read(issn, journalId, again = false)
    } catch (_: ListIncomplete) {
        read(issn, journalId, again = true)
    }

    /** DOAJ refuses to go past 1,000 results, so a longer list is read year by year. */
    private suspend fun read(issn: String, journalId: Long, again: Boolean): List<Page> {
        val query = "issn:$issn"
        val total = total(ask(request(query, 1, journalId), again))
        val pages = if (total <= limit) pages(query, journalId, again) else buildList {
            var year = Year.now().value + 1
            while (sumOf { it.items.size } < total && year >= FIRST_YEAR) {
                addAll(pages("$query AND bibjson.year:$year", journalId, again))
                year--
            }
        }
        val distinct = pages.flatMap { it.items }.map { it.getValue("id") }.toSet().size
        if (distinct != total) throw ListIncomplete("DOAJ declares $total articles but sent $distinct")
        return pages
    }

    private suspend fun pages(query: String, journalId: Long, again: Boolean): List<Page> {
        val pages = mutableListOf<Page>()
        var number = 1
        while (true) {
            val answer = ask(request(query, number, journalId), again)
            val total = total(answer)
            if (total > limit) throw ListIncomplete("more than $limit articles for $query, and DOAJ does not show the rest")
            pages += Page(answer.original.id, body(answer).getValue("results").jsonArray.map { it.jsonObject })
            if (number * pageSize >= total) return pages
            number++
        }
    }

    private suspend fun ask(request: Request, again: Boolean): Answer.Saved = when (val answer = fetcher.fetch(request, again)) {
        is Answer.Failed -> throw ListIncomplete("DOAJ did not answer (${answer.error})")
        is Answer.Saved -> if (answer.notFound) throw ListIncomplete("DOAJ answered 404 to a search") else answer
    }

    private fun request(query: String, page: Int, journalId: Long) = Request(
        "$API/articles/${encode(query)}?page=$page&pageSize=$pageSize&sort=created_date:asc", ContentType.JSON, journalId,
    )

    private fun body(answer: Answer.Saved) = Json.parseToJsonElement(answer.original.text).jsonObject

    private fun total(answer: Answer.Saved): Int = body(answer).getValue("total").jsonPrimitive.int

    companion object {
        const val API = "https://doaj.org/api/search"
        const val FIRST_YEAR = 1900

        private fun encode(query: String) = URLEncoder.encode(query, Charsets.UTF_8).replace("+", "%20").replace("%3A", ":")
    }
}
