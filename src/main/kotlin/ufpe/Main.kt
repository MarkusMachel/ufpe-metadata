package ufpe

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import io.ktor.client.HttpClient
import kotlinx.coroutines.runBlocking
import org.jdbi.v3.core.Jdbi
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class App : CliktCommand(name = "ufpe-metadata") {
    override fun help(context: Context) = "Collects the metadata of UFPE's journals from six official APIs."
    override fun run() = Unit
}

class Migrate : CliktCommand() {
    override fun help(context: Context) = "Creates or updates the database tables."
    override fun run() = withSettings {
        echo("Migrations applied: ${Database.from(it).migrate()}")
    }
}

class Status : CliktCommand() {
    override fun help(context: Context) = "Lists every run and how many of its requests are done, pending or failed."
    override fun run() = withSettings { settings ->
        val runs = Runs(Database.from(settings).jdbi).list()
        if (runs.isEmpty()) echo("No runs yet.")
        runs.forEach {
            val state = if (it.finished) "finished" else "unfinished"
            echo("#${it.id}  ${it.source}  ${it.startedAt}  $state  done ${it.done}, pending ${it.pending}, failed ${it.failed}")
        }
    }
}

class LoadJournals : CliktCommand(name = "journals") {
    override fun help(context: Context) = "Adds or updates the journals listed in journals.json."
    private val file by argument().path(mustExist = true, canBeDir = false).default(Path.of("journals.json"))
    override fun run() = withSettings {
        echo("Journals saved: ${Journals(Database.from(it).jdbi).load(file)}")
    }
}

/** What every collector shares: continue or start a run, collect, and finish it if nothing failed. */
abstract class Collect(private val source: Source) : CliktCommand() {
    private val acceptFailures by option(help = "Finish the run even if some requests failed.").flag()

    protected class Tools(
        val jdbi: Jdbi, val runId: Long, val hasEmail: Boolean, val say: (String) -> Unit,
        private val client: HttpClient, private val originals: Originals, private val secrets: Secrets,
    ) {
        val records = Records(jdbi)

        fun fetcher(interval: Duration) = Fetcher(jdbi, client, originals, RateLimiter(interval), secrets, runId)
    }

    protected abstract suspend fun collect(journals: List<Journal>, tools: Tools): CollectionResult

    override fun run() = withSettings { settings ->
        val jdbi = Database.from(settings).jdbi
        val journals = Journals(jdbi).inStudy()
        if (journals.isEmpty()) throw PrintMessage("No journals yet. Run the journals command first.", 1, printError = true)

        val email = settings.contactEmail
        if (email == null) echo("CONTACT_EMAIL is not set. Some services allow fewer requests without it.")
        val runs = Runs(jdbi)
        val runId = runs.continueOrStart(source)
        echo("Run $runId")

        val result = Fetcher.httpClient(email).use { client ->
            val tools = Tools(
                jdbi, runId, email != null, ::echo, client, Originals(settings.dataDir), Secrets(listOfNotNull(email)),
            )
            runBlocking { collect(journals, tools) }
        }

        echo("${result.articles} articles, ${result.failures} failures")
        result.unknown.forEach { (path, count) -> echo("Not in the field list: $path ($count times)") }
        if (result.failures > 0 && !acceptFailures) {
            throw PrintMessage("Run $runId is not finished. Run the same command to try the failures again.", 1, printError = true)
        }
        runs.finish(runId)
        echo("Run $runId finished")
    }
}

class Harvest : Collect(Source.OAI) {
    override fun help(context: Context) = "Harvests every article from UFPE's portal, in MARCXML and Dublin Core. Run it again to continue after a stop."

    // No limit is published. One request every 2 seconds is our choice, to be gentle with the portal.
    override suspend fun collect(journals: List<Journal>, tools: Tools) = OaiCollector(
        tools.fetcher(2000.milliseconds), tools.records, Articles(tools.jdbi),
        ojsVersion = { Runs(tools.jdbi).setOjsVersion(tools.runId, it) }, tools.say,
    ).collect(journals)
}

class Match : CliktCommand() {
    override fun help(context: Context) = "Links the records of Crossref and DOAJ to the harvested articles."
    override fun run() = withSettings { settings ->
        val articles = Articles(Database.from(settings).jdbi)
        articles.match().forEach { (method, count) -> echo("Matched by $method: $count") }
        articles.unmatched().forEach { (source, count) -> echo("Still without an article: $count from $source") }
    }
}

class Crossref : Collect(Source.CROSSREF) {
    override fun help(context: Context) = "Collects what was deposited in Crossref. Run it again to continue after a stop."
    private val prefix by option(help = "Also search by this DOI prefix, such as 10.51359. It brings every journal of the prefix.")

    // Crossref allows 3 lists or 10 articles per second with an email, and 1 or 5 without.
    override suspend fun collect(journals: List<Journal>, tools: Tools) = CrossrefCollector(
        lists = tools.fetcher(if (tools.hasEmail) 400.milliseconds else 1100.milliseconds),
        articles = tools.fetcher(if (tools.hasEmail) 125.milliseconds else 250.milliseconds),
        tools.records, tools.say,
    ).collect(journals, prefix)
}

class Doaj : Collect(Source.DOAJ) {
    override fun help(context: Context) = "Collects which journals DOAJ lists, and their articles. Run it again to continue after a stop."

    // DOAJ allows 2 requests per second.
    override suspend fun collect(journals: List<Journal>, tools: Tools) = DoajCollector(
        tools.fetcher(550.milliseconds), tools.records, Listings(tools.jdbi, tools.runId), tools.say,
    ).collect(journals)
}

private fun withSettings(action: (Settings) -> Unit) = try {
    action(Settings.load())
} catch (e: MissingSetting) {
    throw PrintMessage(e.message!!, statusCode = 1, printError = true)
} catch (e: StopForNow) {
    throw PrintMessage(e.message!!, statusCode = 1, printError = true)
}

fun main(args: Array<String>) = App().subcommands(Migrate(), LoadJournals(), Harvest(), Crossref(), Doaj(), Match(), Status()).main(args)
