package ufpe

import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Reads the XML Crossref keeps for one article. The JSON is not enough: it shows only the first abstract,
 * even when the journal deposited one per language.
 */
object CrossrefRecord {
    const val SOURCE = "crossref"

    private const val PERSON = "journal_article/contributors/person_name"
    private const val REFERENCES = "journal_article/citation_list"

    /**
     * Names are paths inside the "journal" element. "available = false" marks what the Crossref export of
     * OJS 3.3 has no code for, read from ArticleCrossrefXmlFilter in the stable-3_3_0 branch.
     */
    val fields = listOf(
        Field("journal_article@language", "article language"),
        Field("journal_article/titles/title", "title", repeatable = true),
        Field("journal_article/titles/subtitle", "subtitle", repeatable = true, optional = true),
        Field("$PERSON/given_name", "author name", repeatable = true),
        Field("$PERSON/surname", "author name", repeatable = true),
        Field("$PERSON/suffix", "author name", available = false, repeatable = true, optional = true),
        Field("$PERSON/alt-name/name/given_name", "author name in another language", repeatable = true, optional = true),
        Field("$PERSON/alt-name/name/surname", "author name in another language", repeatable = true, optional = true),
        Field("$PERSON/ORCID", "author ORCID", repeatable = true),
        Field("$PERSON/ORCID@authenticated", "ORCID verified", available = false, repeatable = true),
        Field("$PERSON/affiliation", "author affiliation", available = false, repeatable = true),
        Field("$PERSON/affiliations/institution/institution_name", "author affiliation", available = false, repeatable = true),
        Field("$PERSON/affiliations/institution/institution_id", "author affiliation identifier", available = false, repeatable = true, optional = true),
        Field("journal_article/contributors/organization", "author name", available = false, repeatable = true, optional = true),
        Field("journal_article/abstract", "abstract", repeatable = true),
        Field("journal_article/publication_date", "publication date", repeatable = true),
        Field("journal_article/acceptance_date", "acceptance date", available = false, optional = true),
        Field("journal_article/pages/first_page", "first page"),
        Field("journal_article/pages/last_page", "last page"),
        Field("journal_article/pages/other_pages", "other pages", optional = true),
        Field("journal_article/publisher_item/item_number", "article number", available = false, repeatable = true, optional = true),
        Field("journal_article/program/license_ref", "licence", repeatable = true),
        Field("journal_article/program/assertion", "funding", available = false, repeatable = true, optional = true),
        Field(REFERENCES, "references", repeatable = true),
        Field("journal_article/doi_data/doi", "DOI"),
        Field("journal_article/doi_data/resource", "article address"),
        Field("journal_article/doi_data/collection/item/resource", "file address", repeatable = true),
        Field("journal_article/component_list/component/titles/title", "supplementary file title", repeatable = true, optional = true),
        Field("journal_article/component_list/component/doi_data/doi", "supplementary file DOI", repeatable = true, optional = true),
        Field("journal_article/component_list/component/doi_data/resource", "supplementary file address", repeatable = true, optional = true),
        Field("journal_issue/titles/title", "issue title", repeatable = true, optional = true),
        Field("journal_issue/journal_volume/volume", "volume"),
        Field("journal_issue/issue", "issue"),
        Field("journal_issue/publication_date", "issue date", repeatable = true),
        Field("journal_issue/doi_data/doi", "issue DOI", optional = true),
        Field("journal_issue/doi_data/resource", "issue address", optional = true),
        Field("journal_metadata/full_title", "journal name", repeatable = true),
        Field("journal_metadata/abbrev_title", "journal short name", repeatable = true),
        Field("journal_metadata/issn", "ISSN", repeatable = true),
        Field("journal_metadata/doi_data/doi", "journal DOI", optional = true),
        Field("journal_metadata/doi_data/resource", "journal address", optional = true),
        Field("crm-item:publisher-name", "publisher"),
        Field("crm-item:owner-prefix", "DOI owner prefix"),
        Field("crm-item:created", "first deposit date"),
        Field("crm-item:last-update", "last deposit date"),
        Field("crm-item:citedby-count", "citation count"),
    )

    private val known = fields.mapTo(HashSet()) { it.name }

    /** Technical details, kept only in the original. */
    private val leftInOriginal = setOf(
        "journal_article@publication_type", "journal_article@metadata_distribution_opts",
        "$PERSON@contributor_role", "$PERSON@sequence",
        "journal_article/contributors/organization@contributor_role", "journal_article/contributors/organization@sequence",
        "journal_article/program@name", "journal_article/program/license_ref@applies_to", "journal_article/program/license_ref@start_date",
        "journal_article/publication_date@media_type", "journal_issue/publication_date@media_type",
        "journal_metadata/issn@media_type",
        "journal_article/doi_data/collection@property", "journal_article/doi_data/collection/item@crawler",
        "journal_article/doi_data/collection/item/resource@mime_type",
        "journal_article/component_list/component@parent_relation",
    )

    /** [unknown] receives the path of every element or attribute that has no place in [fields]. */
    fun parse(xml: ByteArray, unknown: (String) -> Unit = {}): ParsedRecord {
        val query = document(xml).descendant("query") ?: error("Not a Crossref record")
        val doi = query.children("doi").firstOrNull()?.textContent?.trim() ?: error("Crossref record without a DOI")
        val journal = query.descendant("journal") ?: error("Crossref record $doi does not describe a journal article")
        val reader = Reader(unknown)
        query.children("crm-item").forEach { reader.add("crm-item:${it.getAttribute("name")}", it.textContent, Context(), report = false) }
        journal.children().forEach { reader.read(it, it.localName, Context()) }
        return ParsedRecord(doi, reader.values, reader.references)
    }

    private data class Context(val author: Int? = null, val language: String? = null, val block: Int? = null)

    private class Reader(private val unknown: (String) -> Unit) {
        val values = mutableListOf<Value>()
        val references = mutableListOf<ReferenceRow>()

        fun read(element: Element, path: String, outer: Context) {
            val context = if (path == "journal_article") outer else outer.copy(language = element.language() ?: outer.language)
            attributes(element, path, context)
            when {
                path == REFERENCES -> element.children("citation").forEachIndexed { i, it -> references += reference(i + 1, it) }
                path.endsWith("_date") -> add(path, date(element), context)
                path in known -> add(path, text(element), context)
                element.children().isEmpty() -> if (element.textContent.isNotBlank()) unknown(path)
                else -> {
                    var author = 0
                    var block = 0
                    element.children().forEach { child ->
                        val inner = when {
                            path == "journal_article/contributors" -> context.copy(author = ++author)
                            child.localName == "titles" -> context.copy(block = ++block)
                            else -> context
                        }
                        read(child, "$path/${child.localName}", inner)
                    }
                }
            }
        }

        fun add(field: String, value: String, context: Context, report: Boolean = true) {
            if (value.isBlank()) return
            if (field !in known) return if (report) unknown(field) else Unit
            // A subtitle keeps the number of its title, since Crossref does not say the language of either.
            val position = context.block ?: (values.count { it.field == field && it.authorPosition == context.author } + 1)
            values += Value(field, value, position, context.author, context.language)
        }

        private fun attributes(element: Element, path: String, context: Context) {
            for (i in 0 until element.attributes.length) {
                val attribute = element.attributes.item(i)
                if (attribute.namespaceURI == XMLConstants.XMLNS_ATTRIBUTE_NS_URI) continue
                val name = "$path@${attribute.localName}"
                when {
                    name in known -> add(name, attribute.nodeValue, context)
                    attribute.localName in setOf("language", "lang", "schemaLocation") || name in leftInOriginal -> Unit
                    else -> unknown(name)
                }
            }
        }

        private fun reference(position: Int, citation: Element): ReferenceRow {
            val text = citation.children("unstructured_citation").firstOrNull()?.textContent
                ?: citation.children().filter { it.localName != "doi" }.joinToString(", ") { it.textContent.trim() }
            return ReferenceRow(position, text.ifBlank { null }, citation.children("doi").firstOrNull()?.textContent?.trim())
        }
    }

    /** Year, month and day as Crossref has them; month and day may be missing. */
    private fun date(element: Element): String = listOf("year", "month", "day")
        .mapNotNull { part -> element.children(part).firstOrNull()?.textContent?.trim()?.padStart(2, '0') }
        .joinToString("-")

    /** Paragraphs on separate lines; other markup, such as italics, is dropped. The original keeps it. */
    private fun text(element: Element): String {
        val paragraphs = element.children("p")
        return if (paragraphs.isEmpty()) element.textContent else paragraphs.joinToString("\n") { it.textContent }
    }

    private fun document(xml: ByteArray): Element = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }.newDocumentBuilder().parse(ByteArrayInputStream(xml)).documentElement

    private fun Element.children(name: String? = null): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }.filter { name == null || it.localName == name }

    private fun Element.descendant(name: String): Element? = getElementsByTagNameNS("*", name).item(0) as? Element

    private fun Element.language(): String? =
        (getAttribute("language").ifEmpty { getAttributeNS(XMLConstants.XML_NS_URI, "lang") }).ifEmpty { null }
}
