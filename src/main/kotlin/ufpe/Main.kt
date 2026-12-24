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
import kotlinx.coroutines.runBlocking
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

class Crossref : CliktCommand() {
    override fun help(context: Context) = "Collects what was deposited in Crossref. Run it again to continue after a stop."
    private val prefix by option(help = "Also search by this DOI prefix, such as 10.51359. It brings every journal of the prefix.")
    private val acceptFailures by option(help = "Finish the run even if some requests failed.").flag()

    override fun run() = withSettings { settings ->
        val jdbi = Database.from(settings).jdbi
        val journals = Journals(jdbi).inStudy()
        if (journals.isEmpty()) throw PrintMessage("No journals yet. Run the journals command first.", 1, printError = true)

        val email = settings.contactEmail
        if (email == null) echo("CONTACT_EMAIL is not set, so Crossref allows fewer requests per second.")
        val runs = Runs(jdbi)
        val runId = runs.continueOrStart(Source.CROSSREF)
        echo("Run $runId")

        val result = Fetcher.httpClient(email).use { client ->
            // Crossref allows 3 lists or 10 articles per second with an email, and 1 or 5 without.
            fun fetcher(interval: Duration) = Fetcher(
                jdbi, client, Originals(settings.dataDir), RateLimiter(interval), Secrets(listOfNotNull(email)), runId,
            )
            val collector = CrossrefCollector(
                fetcher(if (email == null) 1100.milliseconds else 400.milliseconds),
                fetcher(if (email == null) 250.milliseconds else 125.milliseconds),
                Records(jdbi), ::echo,
            )
            runBlocking { collector.collect(journals, prefix) }
        }

        echo("${result.articles} articles, ${result.failures} failures")
        result.unknown.forEach { (path, count) -> echo("Not in the field list: $path ($count times)") }
        if (result.failures == 0 || acceptFailures) {
            runs.finish(runId)
            echo("Run $runId finished")
        } else {
            throw PrintMessage("Run $runId is not finished. Run the same command to try the failures again.", 1, printError = true)
        }
    }
}

private fun withSettings(action: (Settings) -> Unit) = try {
    action(Settings.load())
} catch (e: MissingSetting) {
    throw PrintMessage(e.message!!, statusCode = 1, printError = true)
} catch (e: StopForNow) {
    throw PrintMessage(e.message!!, statusCode = 1, printError = true)
}

fun main(args: Array<String>) = App().subcommands(Migrate(), LoadJournals(), Crossref(), Status()).main(args)
