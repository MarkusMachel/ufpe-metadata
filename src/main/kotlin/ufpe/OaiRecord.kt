package ufpe

import org.w3c.dom.Element
import javax.xml.XMLConstants

/** One article as the portal's harvesting service describes it, in one of the two formats. */
class OaiRecord(val ojsNumber: Long, val publishedYear: Int?, val record: ParsedRecord)

enum class OaiFormat(val prefix: String, val source: String, val fields: List<Field>) {

    /** "available" was read from the marcxml template and class in the stable-3_3_0 branch of OJS. */
    MARCXML("marcxml", "marcxml", listOf(
        Field("header:datestamp", "record update date"),
        Field("header:setSpec", "section", repeatable = true),
        Field("022\$a", "ISSN", repeatable = true),
        Field("024\$a", "DOI"),
        Field("245\$a", "title"),
        Field("100/720\$a", "author name", repeatable = true),
        Field("100/720\$u", "author affiliation", repeatable = true),
        Field("100/720\$0:orcid", "author ORCID", repeatable = true),
        Field("100/720\$0:website", "author website", repeatable = true, optional = true),
        Field("520\$a", "abstract"),
        // OJS 3.3 puts disciplines and subjects here, never the keywords.
        Field("653\$a", "subjects", repeatable = true, optional = true),
        Field("260\$b", "publisher"),
        Field("260\$c", "issue date"),
        Field("655\$a", "section type", optional = true),
        Field("786\$n", "issue description"),
        Field("546\$a", "article language"),
        Field("500\$a", "coverage", optional = true),
        Field("540\$a", "copyright"),
        Field("856\$u", "article address"),
        Field("856\$q", "file type", repeatable = true),
    )) {
        override fun read(metadata: Element, reader: Reader) {
            // OJS writes one of the 260 fields as "dataField".
            for (field in metadata.children().filter { it.localName.equals("datafield", ignoreCase = true) }) {
                val tag = field.getAttribute("tag")
                val isAuthor = tag == "100" || tag == "720"
                val author = if (isAuthor) reader.nextAuthor() else null
                for (subfield in field.children("subfield")) {
                    val name = "${if (isAuthor) "100/720" else tag}\$${subfield.getAttribute("code")}"
                    val text = subfield.textContent.trim()
                    reader.add(if (name == "100/720\$0") "$name:${if ("orcid.org/" in text) "orcid" else "website"}" else name, text, author)
                }
            }
        }
    },

    /** The same, from Dc11SchemaArticleAdapter. An element that holds different things is split by its content. */
    DUBLIN_CORE("oai_dc", "oai_dc", listOf(
        Field("header:datestamp", "record update date"),
        Field("header:setSpec", "section", repeatable = true),
        Field("dc:title", "title", repeatable = true),
        Field("dc:creator", "author name", repeatable = true),
        Field("dc:subject", "keywords", repeatable = true),
        Field("dc:description", "abstract", repeatable = true),
        Field("dc:publisher", "publisher", repeatable = true),
        Field("dc:contributor", "funding", repeatable = true, optional = true),
        Field("dc:date", "publication date"),
        Field("dc:type", "article type", repeatable = true),
        Field("dc:format", "file type", repeatable = true),
        Field("dc:identifier:address", "article address"),
        Field("dc:identifier:doi", "DOI"),
        Field("dc:identifier:other", "other identifier", repeatable = true, optional = true),
        Field("dc:source:issue", "issue description", repeatable = true),
        Field("dc:source:issn", "ISSN", repeatable = true),
        Field("dc:source:doi", "issue DOI", optional = true),
        Field("dc:language", "article language", repeatable = true),
        Field("dc:relation:address", "file address", repeatable = true),
        Field("dc:relation:doi", "file DOI", repeatable = true, optional = true),
        Field("dc:relation:other", "other relation", repeatable = true, optional = true),
        Field("dc:coverage", "coverage", repeatable = true, optional = true),
        Field("dc:rights:copyright", "copyright", repeatable = true),
        Field("dc:rights:licence", "licence", repeatable = true),
    )) {
        override fun read(metadata: Element, reader: Reader) {
            for (element in metadata.children()) {
                val text = element.textContent.trim()
                val name = "dc:${element.localName}"
                val language = element.getAttributeNS(XMLConstants.XML_NS_URI, "lang").ifEmpty { null }
                val author = if (name == "dc:creator") reader.nextAuthor() else null
                val isAddress = text.startsWith("http://") || text.startsWith("https://")
                val isDoi = DOI.matches(text)
                reader.add(
                    when (name) {
                        "dc:identifier", "dc:relation" -> name + if (isDoi) ":doi" else if (isAddress) ":address" else ":other"
                        "dc:source" -> name + if (ISSN.matches(text)) ":issn" else if (isDoi) ":doi" else ":issue"
                        "dc:rights" -> name + if (isAddress) ":licence" else ":copyright"
                        else -> name
                    },
                    text, author, language,
                )
            }
        }
    };

    protected abstract fun read(metadata: Element, reader: Reader)

    protected class Reader(private val known: Set<String>, private val unknown: (String) -> Unit) {
        val values = mutableListOf<Value>()
        private var author = 0

        /** Counts nameless authors too, so that positions agree between the two formats. */
        fun nextAuthor() = ++author

        fun add(field: String, value: String, author: Int? = null, language: String? = null) {
            if (value.isEmpty() || field in LEFT_IN_ORIGINAL) return
            if (field !in known) return unknown(field)
            val position = values.count { it.field == field && it.authorPosition == author && it.language == language } + 1
            values += Value(field, value, position, author, language)
        }
    }

    /** Reads one "record" element. A deleted article has a header and nothing else. */
    fun parse(record: Element, unknown: (String) -> Unit = {}): OaiRecord {
        val header = record.children("header").single()
        val identifier = header.children("identifier").single().textContent.trim()
        val number = identifier.substringAfterLast("article/", "").toLongOrNull() ?: error("Unexpected identifier: $identifier")
        val reader = Reader(fields.mapTo(HashSet()) { it.name }, unknown)
        header.children("datestamp").forEach { reader.add("header:datestamp", it.textContent.trim()) }
        header.children("setSpec").forEach { reader.add("header:setSpec", it.textContent.trim()) }
        record.children("metadata").firstOrNull()?.children()?.firstOrNull()?.let { read(it, reader) }
        return OaiRecord(
            number,
            reader.values.firstOrNull { it.field == "dc:date" }?.value?.take(4)?.toIntOrNull(),
            ParsedRecord(identifier, reader.values, emptyList(), isDeleted = header.getAttribute("status") == "deleted"),
        )
    }

    private companion object {
        val DOI = Regex("""10\.\d{4,9}/\S+""")
        val ISSN = Regex("""\d{4}-\d{3}[\dXx]""")

        /** Constants that say nothing about the article. */
        val LEFT_IN_ORIGINAL = setOf("024\$2", "042\$a")
    }
}
