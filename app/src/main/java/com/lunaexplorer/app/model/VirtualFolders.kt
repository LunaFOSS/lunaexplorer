package com.lunaexplorer.app.model

import com.lunaexplorer.core.FilterMode
import com.lunaexplorer.core.FilterOperator
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.isVaultEntry
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class VirtualFolderConfig(
    val sources: List<VirtualFolderSource> = emptyList(),
    val folders: List<VirtualFolder> = emptyList(),
) {
    fun withoutSources(remove: (NodeRef) -> Boolean): VirtualFolderConfig = copy(
        sources = sources.filterNot { remove(it.ref) },
        folders = folders.mapNotNull { folder ->
            val roots = folder.roots.filterNot(remove)
            val exclusions = folder.exclusions.withIndex().filterNot { remove(it.value) }
            if (roots.isEmpty()) null else folder.copy(roots = roots, exclusions = exclusions.map { it.value },
                exclusionLabels = if (folder.exclusionLabels.isEmpty()) emptyList()
                    else exclusions.map { folder.exclusionLabels.getOrElse(it.index) { "Folder" } })
        },
    )

    fun persistent(): VirtualFolderConfig = withoutVaultDefinitions { it.isVaultEntry }

    fun withoutVaultDefinitions(remove: (NodeRef) -> Boolean): VirtualFolderConfig = copy(
        sources = sources.filterNot { remove(it.ref) },
        folders = folders.filterNot { folder -> folder.vaultRefs.any(remove) },
    )

    fun validate() {
        require(sources.map { it.ref }.distinct().size == sources.size) { "Duplicate sources" }
        require(folders.map { it.id }.distinct().size == folders.size) { "Duplicate virtual folders" }
        val refs = sources.mapTo(HashSet()) { it.ref }
        require(sources.all { it.title.isNotEmpty() && (!it.ocr || it.fullText) }) { "Invalid source options" }
        folders.forEach { folder ->
            require(folder.id.isNotEmpty() && folder.title.isNotEmpty()) { "Enter a name" }
            require(folder.roots.isNotEmpty() && folder.roots.all { it in refs }) { "Choose a source" }
            require(folder.roots.distinct().size == folder.roots.size && folder.exclusions.distinct().size == folder.exclusions.size) { "Duplicate folders" }
            folder.rule.validate()
        }
    }
}

@Serializable
data class VirtualFolderSource(
    val ref: NodeRef,
    val title: String,
    val fullText: Boolean = false,
    val ocr: Boolean = false,
    val periodic: Boolean = true,
)

@Serializable
data class VirtualFolder(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val roots: List<NodeRef>,
    val exclusions: List<NodeRef> = emptyList(),
    val exclusionLabels: List<String> = emptyList(),
    val rule: VirtualFolderRule.Group = VirtualFolderRule.Group(),
    val sort: SortOrder = SortOrder.NAME,
    val descending: Boolean = false,
    val sections: Boolean = false,
    val pinHome: Boolean = false,
    val pinSidebar: Boolean = false,
    @Transient val vaultDependencies: Set<NodeRef> = emptySet(),
) {
    val vaultRefs: List<NodeRef> get() = (roots + exclusions + vaultDependencies).filter { it.isVaultEntry }.distinct()
}

@Serializable
sealed interface VirtualFolderRule {
    @Serializable
    @SerialName("group")
    data class Group(val mode: VirtualRuleMode = VirtualRuleMode.ALL, val rules: List<VirtualFolderRule> = emptyList()) : VirtualFolderRule

    @Serializable
    @SerialName("predicate")
    data class Predicate(val field: VirtualRuleField, val operator: VirtualRuleOperator, val value: String) : VirtualFolderRule

    fun usesTags(): Boolean = when (this) {
        is Group -> rules.any(VirtualFolderRule::usesTags)
        is Predicate -> field == VirtualRuleField.TAG
    }

    fun validate(depth: Int = 0) {
        require(depth <= 12) { "Too many nested rules" }
        when (this) {
            is Group -> rules.forEach { it.validate(depth + 1) }
            is Predicate -> {
                require(operator in field.operators) { "Invalid rule operator" }
                require(value.isNotEmpty()) { "Enter a rule value" }
                when (operator) {
                    VirtualRuleOperator.AT_LEAST, VirtualRuleOperator.AT_MOST,
                    VirtualRuleOperator.WITHIN_DAYS, VirtualRuleOperator.OLDER_THAN_DAYS ->
                        require(value.toLongOrNull()?.let { it >= 0 } == true) { "Enter a nonnegative whole number" }
                    VirtualRuleOperator.REGEX -> Regex(value)
                    VirtualRuleOperator.EQUALS -> when (field) {
                        VirtualRuleField.KIND -> require(value == "file" || value == "folder") { "Choose a file or folder" }
                        VirtualRuleField.SIZE, VirtualRuleField.WIDTH, VirtualRuleField.HEIGHT, VirtualRuleField.DURATION ->
                            require(value.toLongOrNull()?.let { it >= 0 } == true) { "Enter a nonnegative whole number" }
                        else -> Unit
                    }
                    else -> Unit
                }
            }
        }
    }
}

typealias VirtualRuleMode = FilterMode
typealias VirtualRuleOperator = FilterOperator

private val indexedText = VirtualRuleOperator.text - VirtualRuleOperator.PATTERN

enum class VirtualRuleField(val label: String) {
    NAME("Name"), EXTENSION("Extension"), MIME_TYPE("File type"), KIND("Kind"), SIZE("Size"),
    MODIFIED("Modified"), WIDTH("Width"), HEIGHT("Height"), DURATION("Duration"),
    CAPTURED("Captured"), CONTENT("Contents"), TAG("Tag");

    val operators: List<VirtualRuleOperator> get() = when (this) {
        KIND, TAG -> listOf(VirtualRuleOperator.EQUALS)
        MODIFIED, CAPTURED -> VirtualRuleOperator.dates
        SIZE, WIDTH, HEIGHT, DURATION -> VirtualRuleOperator.numbers
        CONTENT -> listOf(VirtualRuleOperator.CONTAINS)
        else -> indexedText
    }
}
