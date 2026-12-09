package com.noop.biohack

data class StackRecipe(val name: String, val signature: String) {
    init { require(name.isNotBlank() && signature.isNotBlank()) }
}

/** The ordered IDs are those accepted together, including any member subsequently removed. */
data class DoseStack(val recipe: StackRecipe, val version: Int, val memberIds: List<String>) {
    init { require(version > 0 && memberIds.isNotEmpty() && memberIds.distinct().size == memberIds.size) }
    val id: String get() = memberIds.first()
}
