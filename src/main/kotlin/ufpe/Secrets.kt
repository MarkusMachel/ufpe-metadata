package ufpe

/** Removes keys and email from anything that will be saved or shown. */
class Secrets(private val values: List<String> = emptyList()) {

    fun cleanUrl(url: String): String {
        val query = url.substringAfter('?', "")
        if (query.isEmpty()) return url
        val kept = query.split('&').filter { it.substringBefore('=').lowercase() !in PARAMETERS }
        return url.substringBefore('?') + if (kept.isEmpty()) "" else kept.joinToString("&", "?")
    }

    /** For error messages, which may quote the address that failed. */
    fun cleanText(text: String): String {
        val withoutParameters = IN_TEXT.replace(text) { "${it.groupValues[1]}=***" }
        return values.filter { it.isNotBlank() }.fold(withoutParameters) { result, secret -> result.replace(secret, "***") }
    }

    private companion object {
        val PARAMETERS = setOf("api_key", "mailto", "email")
        val IN_TEXT = Regex("""\b(api_key|mailto|email)=[^&\s"']*""", RegexOption.IGNORE_CASE)
    }
}
