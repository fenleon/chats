package com.lightphone.chats

/** Pure typing-indicator filtering and display-label formatting. */
object TypingIndicator {

    /** Removes [ownUserId] from [typerIds]. */
    fun otherTypers(typerIds: Set<String>, ownUserId: String?): Set<String> =
        if (ownUserId == null) typerIds else typerIds - ownUserId

    /** Sorts non-blank display names stably so multi-typer labels do not flicker across sync rounds. */
    fun sortDisplayNames(names: Collection<String>): List<String> =
        names.filter { it.isNotBlank() }
            .sortedWith(compareBy<String>({ it.lowercase() }, { it }))

    /**
     * Formats the thread typing line for [typerNames] (already excluding the local user),
     * or returns null when nobody else is typing.
     */
    fun formatLabel(isDirect: Boolean, typerNames: List<String>): String? {
        val sorted = sortDisplayNames(typerNames)
        if (sorted.isEmpty()) return null
        if (isDirect) return "typing\u2026"
        return when (sorted.size) {
            1 -> "${sorted[0]} typing\u2026"
            2 -> "${sorted[0]} and ${sorted[1]} typing\u2026"
            else -> "${sorted[0]} and ${sorted.size - 1} others typing\u2026"
        }
    }
}
