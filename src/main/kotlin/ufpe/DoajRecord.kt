package ufpe

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/** Reads one article as DOAJ's search returns it. DOAJ keeps one language per article and does not say which. */
object DoajRecord {
    const val SOURCE = "doaj"

    /** "available" was read from DOAJJsonFilter and DOAJXmlFilter in the stable-3_3_0 branch of OJS. */
    val fields = listOf(
        Field("bibjson.title", "title"),
        Field("bibjson.abstract", "abstract"),
        Field("bibjson.keywords", "keywords", repeatable = true),
        Field("bibjson.author.name", "author name", repeatable = true),
        Field("bibjson.author.orcid_id", "author ORCID", repeatable = true),
        Field("bibjson.author.affiliations", "author affiliation", repeatable = true),
        Field("bibjson.year", "publication date"),
        Field("bibjson.month", "publication date"),
        Field("bibjson.identifier:doi", "DOI"),
        Field("bibjson.identifier:pissn", "ISSN"),
        Field("bibjson.identifier:eissn", "ISSN"),
        Field("bibjson.link.url", "article address", repeatable = true),
        Field("bibjson.reference", "references", available = false, repeatable = true),
        Field("bibjson.journal.title", "journal name"),
        Field("bibjson.journal.volume", "volume"),
        Field("bibjson.journal.number", "issue"),
        Field("bibjson.journal.start_page", "first page"),
        Field("bibjson.journal.end_page", "last page"),
        Field("bibjson.journal.publisher", "publisher"),
        Field("bibjson.journal.country", "journal country"),
        Field("bibjson.journal.language", "journal language", repeatable = true),
        Field("bibjson.subject.term", "journal subject", repeatable = true),
        Field("created_date", "first deposit date"),
        Field("last_updated", "record update date"),
    )

    private val known = fields.mapTo(HashSet()) { it.name }

    /** Technical details, or repetitions of a field above, kept only in the original. */
    private val leftInOriginal = setOf(
        "id", "bibjson.link.type", "bibjson.link.content_type", "bibjson.journal.issns",
        "bibjson.subject.code", "bibjson.subject.scheme",
    )

    fun parse(article: JsonObject, unknown: (String) -> Unit = {}): ParsedRecord {
        val id = article["id"]?.jsonPrimitive?.content ?: error("DOAJ article without an id")
        val values = mutableListOf<Value>()

        fun add(path: String, value: String, author: Int?) {
            if (value.isBlank() || path in leftInOriginal) return
            if (path !in known) return unknown(path)
            values += Value(path, value, values.count { it.field == path && it.authorPosition == author } + 1, author)
        }

        fun read(element: JsonElement, path: String, author: Int?) {
            when (element) {
                is JsonNull -> Unit
                is JsonPrimitive -> add(path, element.content, author)
                is JsonArray -> element.forEachIndexed { i, it ->
                    read(it, path, if (path == "bibjson.author") i + 1 else author)
                }
                is JsonObject ->
                    if (path == "bibjson.identifier") {
                        add("$path:${element.text("type")}", element.text("id").orEmpty(), author)
                    } else {
                        element.forEach { (name, it) -> read(it, if (path.isEmpty()) name else "$path.$name", author) }
                    }
            }
        }

        read(article, "", null)
        return ParsedRecord(id, values, emptyList())
    }

    private fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.content
}
