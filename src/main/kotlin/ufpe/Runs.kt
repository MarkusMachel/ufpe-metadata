package ufpe

import org.jdbi.v3.core.Handle
import org.jdbi.v3.core.Jdbi

enum class Source(val code: String) {
    OAI("oai"), CROSSREF("crossref"), OPENALEX("openalex"), DOAJ("doaj"), ORCID("orcid"), DOI("doi")
}

data class RunSummary(
    val id: Long, val source: String, val startedAt: String, val finished: Boolean,
    val done: Int, val pending: Int, val failed: Int,
)

/** The run table: one row per collection of one source. */
class Runs(private val jdbi: Jdbi) {

    /** Continues the latest run of the source if it did not finish; otherwise starts a new one. */
    fun continueOrStart(source: Source): Long = jdbi.inTransaction<Long, Exception> { db ->
        unfinished(db, source) ?: db.createQuery(
            "insert into run (source, code_version) values (:source, :version) returning id"
        ).bind("source", source.code).bind("version", codeVersion)
            .mapTo(Long::class.javaObjectType).one()
    }

    private fun unfinished(db: Handle, source: Source): Long? = db.createQuery(
        "select id from (select * from run where source = :source order by id desc limit 1) r where finished_at is null"
    ).bind("source", source.code).mapTo(Long::class.javaObjectType).findOne().orElse(null)

    fun setOjsVersion(runId: Long, version: String) = jdbi.useHandle<Exception> { db ->
        db.createUpdate("update run set ojs_version = :version where id = :id").bind("version", version).bind("id", runId).execute()
    }

    /** Refuses while requests are still pending, so a finished run always means everything was tried. */
    fun finish(runId: Long) {
        val updated = jdbi.withHandle<Int, Exception> { db ->
            db.createUpdate(
                """
                update run set finished_at = now()
                where id = :id and finished_at is null
                  and not exists (select 1 from request where run_id = :id and status = 'pending')
                """
            ).bind("id", runId).execute()
        }
        check(updated == 1) { "Run $runId is already finished or still has pending requests" }
    }

    fun list(): List<RunSummary> = jdbi.withHandle<List<RunSummary>, Exception> { db ->
        db.createQuery(
            """
            select r.id, r.source, to_char(r.started_at, 'YYYY-MM-DD HH24:MI') as started, r.finished_at is not null as finished,
                   count(*) filter (where f.status = 'done') as done,
                   count(*) filter (where f.status = 'pending') as pending,
                   count(*) filter (where f.status = 'failed') as failed
            from run r left join request f on f.run_id = r.id
            group by r.id order by r.id
            """
        ).map { row, _ ->
            RunSummary(
                row.getLong("id"), row.getString("source"), row.getString("started"), row.getBoolean("finished"),
                row.getInt("done"), row.getInt("pending"), row.getInt("failed"),
            )
        }.list()
    }
}
