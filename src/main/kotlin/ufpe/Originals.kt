package ufpe

import org.jdbi.v3.core.Handle
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest

enum class ContentType(val code: String) { XML("xml"), JSON("json") }

class Original(val id: Long, val body: ByteArray) {
    val text: String get() = body.toString(Charsets.UTF_8)
}

/** The raw_document table: every answer exactly as it was received. */
class Originals(private val dataDir: Path) {

    fun save(db: Handle, requestId: Long, type: ContentType, body: ByteArray): Long {
        val sha256 = sha256(body)
        val text = asExactText(body)
        val file = if (text == null) writeFile(sha256, type, body) else null
        return db.createQuery(
            """
            insert into raw_document (request_id, content_type, content, file_path, sha256)
            values (:request, :type, :content, :file, :sha256) returning id
            """
        ).bind("request", requestId).bind("type", type.code).bind("content", text).bind("file", file)
            .bind("sha256", sha256).mapTo(Long::class.javaObjectType).one()
    }

    fun latest(db: Handle, requestId: Long): Original? = db.createQuery(
        "select id, content, file_path, sha256 from raw_document where request_id = :request order by id desc limit 1"
    ).bind("request", requestId).map { row, _ ->
        val body = row.getString("content")?.toByteArray() ?: Files.readAllBytes(dataDir.resolve(row.getString("file_path")))
        check(sha256(body) == row.getString("sha256")) { "Original ${row.getLong("id")} was changed after it was saved" }
        Original(row.getLong("id"), body)
    }.findOne().orElse(null)

    /** Null when a text column could not give back the same bytes: invalid UTF-8, or a NUL character. */
    private fun asExactText(body: ByteArray): String? {
        if (body.any { it == 0.toByte() }) return null
        return try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun writeFile(sha256: String, type: ContentType, body: ByteArray): String {
        val name = "${sha256.take(2)}/$sha256.${type.code}"
        val target = dataDir.resolve(name)
        if (!Files.exists(target)) {
            Files.createDirectories(target.parent)
            val temporary = Files.createTempFile(target.parent, "part", null)
            Files.write(temporary, body)
            Files.move(temporary, target, ATOMIC_MOVE)
        }
        return name
    }

    private fun sha256(body: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
}
