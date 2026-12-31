package ufpe

import org.jdbi.v3.core.Handle
import org.jdbi.v3.core.Jdbi

/** A row of the field table. [name] is unique within a source. */
data class Field(
    val name: String,
    /** What it holds in plain terms: this is what makes one standard comparable with another. */
    val information: String,
    /** Can UFPE's version, OJS 3.3, fill it? */
    val available: Boolean = true,
    val repeatable: Boolean = false,
    val optional: Boolean = false,
    val public: Boolean = true,
)

data class Value(
    val field: String, val value: String, val position: Int = 1,
    val authorPosition: Int? = null, val language: String? = null,
)

data class ReferenceRow(val position: Int, val text: String?, val doi: String?)

class ParsedRecord(
    val externalId: String, val values: List<Value>, val references: List<ReferenceRow>, val isDeleted: Boolean = false,
)

/** The journal_listing table. */
class Listings(private val jdbi: Jdbi, private val runId: Long) {
    fun save(journalId: Long, source: String, originalId: Long, isListed: Boolean, articles: Int?) = jdbi.useHandle<Exception> { db ->
        db.createUpdate(
            """
            insert into journal_listing (journal_id, run_id, raw_document_id, source, is_listed, article_count)
            values (:journal, :run, :original, :source, :listed, :articles)
            on conflict (run_id, journal_id, source) do update set
                raw_document_id = excluded.raw_document_id, is_listed = excluded.is_listed, article_count = excluded.article_count
            """
        ).bind("journal", journalId).bind("run", runId).bind("original", originalId).bind("source", source)
            .bind("listed", isListed).bind("articles", articles).execute()
    }
}

/** The field, source_record, field_value and reference tables. */
class Records(private val jdbi: Jdbi) {

    fun saveFields(source: String, fields: List<Field>) = jdbi.useTransaction<Exception> { db ->
        val batch = db.prepareBatch(
            """
            insert into field (source, name, information, available, public, repeatable, is_optional)
            values (:source, :name, :information, :available, :public, :repeatable, :optional)
            on conflict (source, name) do update set
                information = excluded.information, available = excluded.available, public = excluded.public,
                repeatable = excluded.repeatable, is_optional = excluded.is_optional
            """
        )
        fields.forEach {
            batch.bind("source", source).bind("name", it.name).bind("information", it.information)
                .bind("available", it.available).bind("public", it.public).bind("repeatable", it.repeatable)
                .bind("optional", it.optional).add()
        }
        batch.execute()
    }

    fun isSaved(originalId: Long): Boolean = jdbi.withHandle<Boolean, Exception> { db ->
        db.createQuery("select exists (select 1 from source_record where raw_document_id = :id)").bind("id", originalId)
            .mapTo(Boolean::class.javaObjectType).one()
    }

    /** Everything or nothing, so an interrupted original is read again from the start. */
    fun saveAll(source: String, originalId: Long, records: List<ParsedRecord>) = jdbi.useTransaction<Exception> { db ->
        records.forEach { save(db, source, originalId, it) }
    }

    /** [articleId] is given when the source itself says which article it is, and [matchedBy] tells how. */
    fun save(
        db: Handle, source: String, originalId: Long, record: ParsedRecord, articleId: Long? = null, matchedBy: String? = null,
    ) {
        val id = db.createQuery(
            """
            insert into source_record (raw_document_id, source, external_id, is_deleted, article_id, matched_by)
            values (:original, :source, :external, :deleted, :article, :matchedBy) returning id
            """
        ).bind("original", originalId).bind("source", source).bind("external", record.externalId)
            .bind("deleted", record.isDeleted).bind("article", articleId).bind("matchedBy", matchedBy)
            .mapTo(Long::class.javaObjectType).one()
        saveValues(db, source, id, record.values)
        saveReferences(db, id, record.references)
    }

    private fun saveValues(db: Handle, source: String, recordId: Long, values: List<Value>) {
        if (values.isEmpty()) return
        val batch = db.prepareBatch(
            """
            insert into field_value (source_record_id, field_id, language, author_position, position, value)
            values (:record, (select id from field where source = :source and name = :field), :language, :author, :position, :value)
            """
        )
        values.forEach {
            batch.bind("record", recordId).bind("source", source).bind("field", it.field).bind("language", it.language)
                .bind("author", it.authorPosition).bind("position", it.position).bind("value", it.value).add()
        }
        batch.execute()
    }

    private fun saveReferences(db: Handle, recordId: Long, references: List<ReferenceRow>) {
        if (references.isEmpty()) return
        val batch = db.prepareBatch(
            "insert into reference (source_record_id, position, text, doi) values (:record, :position, :text, :doi)"
        )
        references.forEach {
            batch.bind("record", recordId).bind("position", it.position).bind("text", it.text).bind("doi", it.doi).add()
        }
        batch.execute()
    }
}
