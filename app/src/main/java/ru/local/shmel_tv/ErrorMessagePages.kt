package ru.local.shmel_tv

internal fun paginateErrorMessage(message: String, maxCharacters: Int = 100): List<String> {
    require(maxCharacters > 0)
    val words = message.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
    if (words.isEmpty()) return listOf("")

    return buildList {
        var page = StringBuilder()
        for (word in words) {
            val parts = word.chunked(maxCharacters)
            for (part in parts) {
                val separator = if (page.isEmpty()) "" else " "
                if (page.length + separator.length + part.length > maxCharacters) {
                    add(page.toString())
                    page = StringBuilder()
                }
                if (page.isNotEmpty()) page.append(' ')
                page.append(part)
            }
        }
        if (page.isNotEmpty()) add(page.toString())
    }
}
