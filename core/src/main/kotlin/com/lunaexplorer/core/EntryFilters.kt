package com.lunaexplorer.core

enum class FilterMode(val label: String) {
    ALL("All"), ANY("Any"), NONE("None");

    /** Missing index data stays unknown, even under NONE, unless another rule decides the group. */
    inline fun <T> evaluate(rules: List<T>, test: (T) -> Boolean?): Boolean? {
        var unknown = false
        for (rule in rules) {
            when (test(rule)) {
                null -> unknown = true
                false -> if (this == ALL) return false
                true -> if (this != ALL) return this == ANY
            }
        }
        return if (unknown) null else this != ANY
    }
}

enum class FilterOperator(val label: String) {
    CONTAINS("Contains"), EQUALS("Equals"), STARTS_WITH("Starts with"), ENDS_WITH("Ends with"),
    PATTERN("Matches pattern"), REGEX("Matches regex"), AT_LEAST("At least"), AT_MOST("At most"),
    WITHIN_DAYS("Within days"), OLDER_THAN_DAYS("Older than days"), EXACT_TAG("Exact tag");

    companion object {
        val text = listOf(CONTAINS, EQUALS, STARTS_WITH, ENDS_WITH, PATTERN, REGEX)
        val numbers = listOf(AT_LEAST, AT_MOST, EQUALS)
        val dates = listOf(WITHIN_DAYS, OLDER_THAN_DAYS)
    }
}

/** A tag identifies one exact label. Free-text rules on tag names may separately ignore case. */
fun FileAnnotation?.hasTag(tag: String): Boolean = this?.tags?.contains(tag) == true

class TextFilter(private val operator: FilterOperator, private val value: String, matchCase: Boolean = false) {
    private val ignoreCase = !matchCase
    internal val pattern = if (operator == FilterOperator.REGEX) {
        Regex(value, if (matchCase) emptySet() else setOf(RegexOption.IGNORE_CASE))
    } else null

    fun matches(text: String): Boolean = when (operator) {
        FilterOperator.CONTAINS -> text.contains(value, ignoreCase)
        FilterOperator.EQUALS -> text.equals(value, ignoreCase)
        FilterOperator.STARTS_WITH -> text.startsWith(value, ignoreCase)
        FilterOperator.ENDS_WITH -> text.endsWith(value, ignoreCase)
        FilterOperator.PATTERN -> matchesProcedurePattern(value, text, ignoreCase)
        FilterOperator.REGEX -> checkNotNull(pattern).containsMatchIn(text)
        FilterOperator.EXACT_TAG -> text == value
        else -> error("Invalid text filter")
    }
}

internal const val DAY_MILLIS = 86_400_000L

class NumberFilter(private val operator: FilterOperator, value: Long, now: Long? = null) {
    private val threshold = when {
        operator !in FilterOperator.dates -> value
        value > Long.MAX_VALUE / DAY_MILLIS -> Long.MIN_VALUE
        else -> requireNotNull(now) - value * DAY_MILLIS
    }

    fun matches(number: Long): Boolean = when (operator) {
        FilterOperator.EQUALS -> number == threshold
        FilterOperator.AT_LEAST, FilterOperator.WITHIN_DAYS -> number >= threshold
        FilterOperator.AT_MOST -> number <= threshold
        FilterOperator.OLDER_THAN_DAYS -> number < threshold
        else -> error("Invalid number filter")
    }
}
