package ufpe

import org.jdbi.v3.core.Jdbi

/** The article table, and the link from each source's records to it. */
class Articles(private val jdbi: Jdbi) {

    /** Saves one page of the harvest: the articles, and what the page says about each. */
    fun saveHarvest(journalId: Long, format: OaiFormat, originalId: Long, page: List<OaiRecord>, records: Records) =
        jdbi.useTransaction<Exception> { db ->
            for (item in page) {
                val articleId = db.createQuery(
                    """
                    insert into article (journal_id, ojs_number, published_year, year_source)
                    values (:journal, :number, cast(:year as integer), case when cast(:year as integer) is not null then :source end)
                    on conflict (ojs_number) do update set
                        published_year = coalesce(excluded.published_year, article.published_year),
                        year_source = coalesce(excluded.year_source, article.year_source)
                    returning id
                    """
                ).bind("journal", journalId).bind("number", item.ojsNumber).bind("year", item.publishedYear)
                    .bind("source", "${format.source} dc:date").mapTo(Long::class.javaObjectType).one()
                records.save(db, format.source, originalId, item.record, articleId, "ojs_number")
            }
        }

    /**
     * Links the records of other sources to the articles, in the order of the plan. Each step only looks at
     * what the previous ones left. Matching by title is left out: it needs a person to confirm it.
     */
    fun match(): Map<String, Int> = jdbi.inTransaction<Map<String, Int>, Exception> { db ->
        STEPS.mapValues { (method, sql) -> db.createUpdate(sql).bind("method", method).execute() }
    }

    fun unmatched(): Map<String, Int> = jdbi.withHandle<Map<String, Int>, Exception> { db ->
        db.createQuery("select source, count(*) as total from source_record where article_id is null group by source order by source")
            .map { row, _ -> row.getString("source") to row.getInt("total") }.list().toMap()
    }

    private companion object {
        fun values(information: String) = """
            select v.source_record_id, v.value, r.journal_id
            from field_value v
            join field f on f.id = v.field_id and f.information = '$information'
            join source_record s on s.id = v.source_record_id and s.article_id is null
            join raw_document d on d.id = s.raw_document_id
            join request r on r.id = d.request_id
        """

        fun link(pairs: String) = """
            update source_record s set article_id = m.article_id, matched_by = :method
            from (
                select source_record_id, min(article_id) as article_id from ($pairs) p
                group by source_record_id having count(distinct article_id) = 1
            ) m
            where s.id = m.source_record_id
        """

        val STEPS = linkedMapOf(
            "landing_address" to link(
                """
                select u.source_record_id, a.id as article_id from (${values("article address")}) u
                join article a on a.ojs_number = cast(substring(u.value from 'periodicos\.ufpe\.br/.*/article/view/(\d{1,18})') as bigint)
                """
            ),
            "doi" to link(
                """
                select u.source_record_id, known.article_id from (${values("DOI")}) u
                join (
                    select lower(v.value) as doi, s.article_id from field_value v
                    join field f on f.id = v.field_id and f.information = 'DOI' and f.source in ('marcxml', 'oai_dc')
                    join source_record s on s.id = v.source_record_id
                ) known on known.doi = lower(u.value)
                """
            ),
            // Only within the same journal, because a DOI may end in a short number that means something else.
            "doi_suffix" to link(
                """
                select u.source_record_id, a.id as article_id from (${values("DOI")}) u
                join article a on a.journal_id = u.journal_id
                              and a.ojs_number = cast(substring(u.value from '\.(\d{4,18})$') as bigint)
                """
            ),
        )
    }
}
