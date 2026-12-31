package ufpe

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlainTest {
    @Test
    fun `keys and email leave the address, the rest stays as it was`() {
        val secrets = Secrets()
        assertEquals(
            "https://api.openalex.org/works?filter=doi:10.1/a%2Fb&cursor=*",
            secrets.cleanUrl("https://api.openalex.org/works?filter=doi:10.1/a%2Fb&api_key=k1&cursor=*&mailto=a@b.c"),
        )
        assertEquals("https://x.org/w", secrets.cleanUrl("https://x.org/w?mailto=a@b.c"))
        assertEquals("https://x.org/w", secrets.cleanUrl("https://x.org/w"))
    }

    @Test
    fun `keys and email leave error messages`() {
        val cleaned = Secrets(listOf("s3cret")).cleanText("timeout [url=https://x.org/w?api_key=k1&a=1] token s3cret")
        assertEquals("timeout [url=https://x.org/w?api_key=***&a=1] token ***", cleaned)
    }

    @Test
    fun `requests keep their distance and slow down when asked`() = runTest {
        val limiter = RateLimiter(500.milliseconds, testTimeSource)
        val start = testTimeSource.markNow()
        repeat(3) { limiter.waitTurn() }
        assertEquals(1.seconds, start.elapsedNow())
        limiter.slowDown()
        limiter.waitTurn()
        assertEquals(2.seconds, start.elapsedNow())
    }

    @Test
    fun `the environment wins over the file, and a blank value counts as missing`() {
        val file = kotlin.io.path.createTempFile()
        file.toFile().writeText("# comment\nDATABASE_URL=from-file\nDATABASE_USER=me\nCONTACT_EMAIL=\n")
        val settings = Settings.load(file, mapOf("DATABASE_URL" to "from-env"))
        assertEquals("from-env", settings.databaseUrl)
        assertEquals("me", settings.databaseUser)
        assertEquals(null, settings.contactEmail)
        assertFailsWith<MissingSetting> { settings.databasePassword }
    }
}
