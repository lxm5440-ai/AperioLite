package com.xlm.aperiolite.tools

private val httpCommandHeaderRegex = Regex(
    """([A-Za-z][A-Za-z0-9-]{1,40})[:：]\\s*(.*?)(?=\\s+[A-Za-z][A-Za-z0-9-]{1,40}[:：]|\\s*\\{|[\\r\\n，。；;]|$)"""
)

/** Parse header values without truncating multi-word values such as "Bearer abc". */
internal fun parseHttpHeaderPairs(raw: String): List<Pair<String, String>> =
    httpCommandHeaderRegex.findAll(raw).mapNotNull { match ->
        val name = match.groupValues[1].trim()
        val value = match.groupValues[2].trim()
        if (name.isBlank() || value.isBlank()) null else name to value
    }.toList()
