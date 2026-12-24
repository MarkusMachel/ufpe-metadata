package ufpe

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jdbi.v3.core.Jdbi
import java.nio.file.Files
import java.nio.file.Path

@Serializable
data class JournalEntry(
    val portalPath: String,
    val name: String,
    val issns: List<String>,
    val portalStatus: String,
    val inStudy: Boolean,
    val checkedOn: String,
    val knowledgeArea: String? = null,
    val exclusionReason: String? = null,
)

data class Journal(val id: Long, val portalPath: String, val issns: List<String>)

class Journals(private val jdbi: Jdbi) {

    /** Adds the journals of the file, or updates those already there. */
    fun load(file: Path): Int = save(Json.decodeFromString<List<JournalEntry>>(Files.readString(file)))

    fun save(entries: List<JournalEntry>): Int = jdbi.inTransaction<Int, Exception> { db ->
        entries.sumOf {
            db.createUpdate(
                """
                insert into journal (portal_path, name, issns, knowledge_area, portal_status, in_study, exclusion_reason, checked_on)
                values (:path, :name, string_to_array(:issns, ','), :area, :status, :inStudy, :reason, cast(:checkedOn as date))
                on conflict (portal_path) do update set
                    name = excluded.name, issns = excluded.issns, knowledge_area = excluded.knowledge_area,
                    portal_status = excluded.portal_status, in_study = excluded.in_study,
                    exclusion_reason = excluded.exclusion_reason, checked_on = excluded.checked_on
                """
            ).bind("path", it.portalPath).bind("name", it.name).bind("issns", it.issns.joinToString(","))
                .bind("area", it.knowledgeArea).bind("status", it.portalStatus).bind("inStudy", it.inStudy)
                .bind("reason", it.exclusionReason).bind("checkedOn", it.checkedOn).execute()
        }
    }

    fun inStudy(): List<Journal> = jdbi.withHandle<List<Journal>, Exception> { db ->
        db.createQuery("select id, portal_path, array_to_string(issns, ',') as issns from journal where in_study order by portal_path")
            .map { row, _ ->
                Journal(row.getLong("id"), row.getString("portal_path"), row.getString("issns").split(',').filter { it.isNotEmpty() })
            }.list()
    }
}
