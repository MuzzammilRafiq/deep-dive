package com.phoneuse.i18n

/**
 * Arabic text for [tr]. Every key is the exact English string the code passes to [tr]; a string with no entry
 * stays English, so the app never shows a blank. Text with a changing part (a number, a name) goes through
 * [templates]. Names and identifiers the app or the model rely on are left in English on purpose.
 */
object ArabicStrings {
    private val exact: Map<String, String> by lazy {
        HashMap<String, String>().apply {
            putAll(arabicErrors)
            putAll(arabicPermissions)
            putAll(arabicChat)
            putAll(arabicHome)
            putAll(arabicSettings)
        }
    }

    private class Template(val regex: Regex, val build: (MatchResult) -> String)

    /** A captured part of a template: its Arabic text when it has an entry, otherwise as written. */
    private fun part(text: String): String = exact[text] ?: text

    /** Arabic number agreement: 1 and 2 have their own forms, 3 to 10 take the plural, 11 and up the singular. */
    private fun plural(n: Int, one: String, two: String, few: String, many: String): String = when {
        n == 1 -> one
        n == 2 -> two
        n in 3..10 -> "$n $few"
        else -> "$n $many"
    }

    private val templates: List<Template> = listOf(
        Template(Regex("(.+) permission needed")) { "صلاحية «${part(it.groupValues[1])}» مطلوبة" },
        Template(Regex("(\\d{1,9}) seconds")) {
            plural(it.groupValues[1].toInt(), "ثانية واحدة", "ثانيتان", "ثوانٍ", "ثانية")
        },
    )

    fun translate(en: String): String {
        exact[en]?.let { return it }
        for (template in templates) {
            template.regex.matchEntire(en)?.let { return template.build(it) }
        }
        return en
    }
}
