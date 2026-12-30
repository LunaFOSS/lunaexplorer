package com.lunaexplorer.core

import kotlinx.serialization.Serializable

typealias ProcedureFilterMode = FilterMode
typealias ProcedureOperator = FilterOperator

enum class ProcedureField(
    val label: String,
    val operators: List<ProcedureOperator> = ProcedureOperator.text,
    val choices: List<String> = emptyList(),
) {
    NAME("Name"),
    EXTENSION("Extension", listOf(ProcedureOperator.EQUALS) + ProcedureOperator.text.filterNot { it == ProcedureOperator.EQUALS }),
    FILE_TYPE("File type", listOf(ProcedureOperator.EQUALS), ProcedureEntryKind.entries.map { it.label }),
    MIME_TYPE("MIME type"), RELATIVE_PATH("Relative path"),
    TAG("Tag", listOf(ProcedureOperator.EXACT_TAG) + ProcedureOperator.text), COMMENT("Comment"),
    SIZE("Size (bytes)", ProcedureOperator.numbers),
    MODIFIED("Modified", ProcedureOperator.dates),
    HIDDEN("Hidden", listOf(ProcedureOperator.EQUALS), listOf("Yes", "No")),
}

@Serializable
data class ProcedureRule(
    val field: ProcedureField = ProcedureField.NAME,
    val operator: ProcedureOperator = ProcedureOperator.CONTAINS,
    val value: String = "",
) {
    internal fun validate() {
        require(operator in field.operators) { "Invalid filter operator" }
        require(value.isNotEmpty()) { "Enter a filter value" }
        require(field.choices.isEmpty() || value in field.choices) { "Choose a filter value" }
        if (field == ProcedureField.SIZE || field == ProcedureField.MODIFIED) {
            val limit = if (field == ProcedureField.SIZE) Long.MAX_VALUE else Long.MAX_VALUE / DAY_MILLIS
            require(value.toLongOrNull()?.let { it in 0..limit } == true) { "Enter a nonnegative whole number" }
        }
        if (operator == ProcedureOperator.REGEX) Regex(value)
    }
}

@Serializable
data class ProcedureFilters(
    val mode: ProcedureFilterMode = ProcedureFilterMode.ALL,
    val rules: List<ProcedureRule> = emptyList(),
    val matchCase: Boolean = false,
) {
    fun validate() = rules.forEach { it.validate() }

    internal val needsAnnotations get() = rules.any { it.field == ProcedureField.TAG || it.field == ProcedureField.COMMENT }
    internal val needsPath get() = rules.any { it.field == ProcedureField.RELATIVE_PATH }

    internal fun tagPredicates(names: ProcedureNames) = rules.filter { it.field == ProcedureField.TAG }
        .map { RuleTest(it, names, matchCase)::text }

    internal fun matcher(names: ProcedureNames): (Entry, String, FileAnnotation?) -> Boolean {
        val tests = rules.map { RuleTest(it, names, matchCase) }
        return { entry, path, annotation ->
            mode.evaluate(tests) { it.matches(entry, path, annotation) } == true
        }
    }
}

private class RuleTest(rule: ProcedureRule, names: ProcedureNames, matchCase: Boolean) {
    private val field = rule.field
    private val operator = rule.operator
    private val value = if (operator == ProcedureOperator.PATTERN) names.expand(rule.value) else rule.value
    private val textFilter = TextFilter(operator, value, matchCase)
    private val kind = if (field == ProcedureField.FILE_TYPE) ProcedureEntryKind.entries.first { it.label == value } else null
    private val number = when (field) {
        ProcedureField.SIZE, ProcedureField.MODIFIED -> NumberFilter(operator, value.toLong(), names.timeMillis)
        else -> null
    }

    fun matches(entry: Entry, path: String, annotation: FileAnnotation?): Boolean = when (field) {
        ProcedureField.NAME -> text(entry.name)
        ProcedureField.EXTENSION -> !entry.directory && text(entry.name.substringAfterLast('.', ""))
        ProcedureField.MIME_TYPE -> !entry.directory && text(entry.mimeType)
        ProcedureField.FILE_TYPE -> checkNotNull(kind).matches(entry)
        ProcedureField.RELATIVE_PATH -> text(path)
        ProcedureField.COMMENT -> annotation?.comment?.let(::text) == true
        ProcedureField.TAG -> if (operator == ProcedureOperator.EXACT_TAG) annotation.hasTag(value)
            else annotation?.tags?.any(::text) == true
        ProcedureField.HIDDEN -> entry.hidden == (value == "Yes")
        ProcedureField.SIZE -> entry.size?.let { number?.matches(it) } == true
        ProcedureField.MODIFIED -> entry.modified?.let { number?.matches(it) } == true
    }

    fun text(text: String): Boolean = textFilter.matches(text)
}
