package ufpe

import org.flywaydb.core.Flyway
import org.jdbi.v3.core.Jdbi
import org.postgresql.ds.PGSimpleDataSource
import javax.sql.DataSource

class Database(url: String, user: String, password: String) {
    private val dataSource: DataSource = PGSimpleDataSource().apply {
        setURL(url)
        this.user = user
        this.password = password
    }

    val jdbi: Jdbi = Jdbi.create(dataSource)

    /** Creates or updates the tables. Returns how many migrations were applied. */
    fun migrate(): Int = Flyway.configure().dataSource(dataSource).load().migrate().migrationsExecuted

    companion object {
        fun from(settings: Settings) =
            Database(settings.databaseUrl, settings.databaseUser, settings.databasePassword)
    }
}
