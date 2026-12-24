package ufpe

import java.nio.file.Files
import java.nio.file.Path

/** Values from the environment, or from the .env file when the environment does not have them. */
class Settings(private val values: Map<String, String>) {
    val databaseUrl get() = require("DATABASE_URL")
    val databaseUser get() = require("DATABASE_USER")
    val databasePassword get() = require("DATABASE_PASSWORD")
    /** Optional: without it, services such as Crossref answer more slowly. */
    val contactEmail: String? get() = values["CONTACT_EMAIL"]?.ifBlank { null }
    val dataDir: Path get() = Path.of(values["DATA_DIR"]?.ifBlank { null } ?: "data")

    fun require(name: String): String =
        values[name]?.ifBlank { null } ?: throw MissingSetting(name)

    companion object {
        fun load(file: Path = Path.of(".env"), environment: Map<String, String> = System.getenv()): Settings {
            val fromFile = if (Files.exists(file)) parse(Files.readAllLines(file)) else emptyMap()
            return Settings(fromFile + environment)
        }

        internal fun parse(lines: List<String>): Map<String, String> = lines
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && '=' in it }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
    }
}

class MissingSetting(name: String) : Exception("$name is not set. Add it to .env (see .env.example).")

val codeVersion: String by lazy {
    Settings::class.java.getResource("/version.txt")!!.readText().trim()
}
