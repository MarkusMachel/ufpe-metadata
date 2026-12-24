package ufpe

import org.testcontainers.postgresql.PostgreSQLContainer

/** One temporary PostgreSQL for all tests. */
object TestDatabase {
    private val container = PostgreSQLContainer("postgres:16-alpine").apply { start() }
    val jdbi = Database(container.jdbcUrl, container.username, container.password).also { it.migrate() }.jdbi
}
