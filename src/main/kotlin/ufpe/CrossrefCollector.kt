package ufpe

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder

/**
 * First the lists, by ISSN and optionally by prefix, to learn which DOIs exist. Then the full XML of each
 * article. Books, issues and journals stay in the saved lists, outside the article counts.
 */
class CrossrefCollector(
    private val lists: Fetcher,
    private val articles: Fetcher,
    private val records: Records,
    private val say: (String) -> Unit,
    private val rows: Int = 200,
) {
    class Result(val articles: Int, val failures: Int, val unknown: Map<String, Int>)

    private class ListIncomplete(message: String) : Exception(message)

    suspend fun collect(journals: List<Journal>, prefix: String? = null): Result {
        records.saveFields(CrossrefRecord.SOURCE, CrossrefRecord.fields)
        val found = LinkedHashMap<String, Long?>()
        var failures = 0

        suspend fun read(name: String, address: String, journalId: Long?) = try {
            val dois = list(address, journalId)
            dois.forEach { found.putIfAbsent(it, journalId) }
            say("$name: ${dois.size} articles")
        } catch (e: ListIncomplete) {
            failures++
            say("$name: ${e.message}")
        }

        for (journal in journals) for (issn in journal.issns) {
            read("${journal.portalPath} ($issn)", "$API/journals/$issn/works", journal.id)
        }
        if (prefix != null) read("Prefix $prefix", "$API/prefixes/$prefix/works", null)

        val unknown = sortedMapOf<String, Int>()
        found.entries.forEachIndexed { i, (doi, journalId) ->
            if (!article(doi, journalId) { path -> unknown.merge(path, 1, Int::plus) }) failures++
            if ((i + 1) % 100 == 0) say("${i + 1} of ${found.size} articles read")
        }
        return Result(found.size, failures, unknown)
    }

    /** The DOI of every article in one list. */
    private suspend fun list(address: String, journalId: Long?): Set<String> {
        fun request(cursor: String) =
            Request("$address?rows=$rows&cursor=${encode(cursor)}", ContentType.JSON, journalId)

        // Cursors expire after minutes, so a list that was left halfway starts from its first page.
        val again = !isComplete(::request)
        if (again) lists.discardUnfinished("$address?")

        val articles = LinkedHashSet<String>()
        val all = HashSet<String>()
        var cursor = "*"
        while (true) {
            val answer = when (val it = lists.fetch(request(cursor), again, ::errorIn)) {
                is Answer.Failed -> throw ListIncomplete("the list stopped halfway (${it.error})")
                is Answer.Saved -> it
            }
            if (answer.notFound) return articles
            val page = Page(answer.original)
            all += page.items.keys
            articles += page.items.filterValues { it == "journal-article" }.keys
            if (page.isLast) {
                if (all.size < page.total) throw ListIncomplete("Crossref declares ${page.total} records but sent ${all.size}")
                return articles
            }
            cursor = page.next
        }
    }

    private fun isComplete(request: (String) -> Request): Boolean {
        var cursor = "*"
        while (true) {
            val answer = lists.saved(request(cursor)) ?: return false
            if (answer.notFound) return true
            val page = Page(answer.original)
            if (page.isLast) return true
            cursor = page.next
        }
    }

    private suspend fun article(doi: String, journalId: Long?, unknown: (String) -> Unit): Boolean {
        val address = "$API/works/${encode(doi).replace("%2F", "/")}/transform/application/vnd.crossref.unixsd+xml"
        val answer = articles.fetch(Request(address, ContentType.XML, journalId))
        if (answer !is Answer.Saved || answer.notFound) {
            say("$doi: ${(answer as? Answer.Failed)?.error ?: "listed, but its record was not found"}")
            return false
        }
        if (records.isSaved(answer.original.id)) return true
        return try {
            records.save(CrossrefRecord.SOURCE, answer.original.id, CrossrefRecord.parse(answer.original.body, unknown))
            true
        } catch (e: Exception) {
            say("$doi: saved, but could not be read (${e.message})")
            false
        }
    }

    private inner class Page(original: Original) {
        private val message = Json.parseToJsonElement(original.text).jsonObject.getValue("message").jsonObject
        val total = message.getValue("total-results").jsonPrimitive.int
        private val entries = message.getValue("items").jsonArray.map { it.jsonObject }
        val items: Map<String, String> = entries.associate { it.text("DOI")!! to (it.text("type") ?: "unknown") }
        val isLast = entries.size < rows
        val next get() = message.text("next-cursor") ?: error("Crossref sent a full page without a next cursor")
    }

    companion object {
        const val API = "https://api.crossref.org"

        private fun encode(text: String) = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

        private fun JsonObject.text(name: String): String? = get(name)?.jsonPrimitive?.content

        /** Crossref answers 404 both for an unknown journal and for an expired cursor; only the first is a result. */
        private fun errorIn(original: Original): String? = "cursor-invalid".takeIf { it in original.text.take(500) }
    }
}
