package com.fenleon.chats

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.thelightphone.sdk.SealedLightContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Custom room labels (Networks panel): the user-made labels that sort between
 * "All" and the bridged networks, plus the one label assigned to each room.
 * Tool-local state only — plain DataStore, no server semantics.
 *
 * [labels] keeps the user's insertion order; [assignments] maps a room id to
 * one label (a room has at most one). Persisted as newline / tab separated
 * strings — labels are single-line by construction ([clean]).
 */
object ChatLabels {

    /** The label every fresh install starts with. */
    const val DEFAULT_LABEL = "Favourites"

    /** Singular seed written by pre-release builds; normalised on load. */
    private const val LEGACY_DEFAULT_LABEL = "Favourite"

    private val LABELS_KEY = stringPreferencesKey("chats.labels")
    private val ASSIGNMENTS_KEY = stringPreferencesKey("chats.label_assignments")

    /** Labels in the user's order; seeded with [DEFAULT_LABEL] on first run. */
    val labels = MutableStateFlow(listOf(DEFAULT_LABEL))

    /** roomId → label name. */
    val assignments = MutableStateFlow<Map<String, String>>(emptyMap())

    private var loaded = false

    // Writes are fire-and-forget on one lane (ordered, never concurrent):
    // callers are screen result callbacks whose composition scope may already
    // be gone when the write happens.
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    /** Loads once (idempotent); call from any screen's scope. */
    suspend fun load(lightContext: SealedLightContext) {
        if (loaded) return
        loaded = true
        runCatching {
            val prefs = lightContext.dataStore.data.first()
            val storedLabels = prefs[LABELS_KEY]
            labels.value = decodeLabels(storedLabels)
            assignments.value = decodeAssignments(prefs[ASSIGNMENTS_KEY])
            // The persistent first label used to seed as "Favourite"; carry
            // it (and its assignments) to the current default.
            val normalised = labels.value.firstOrNull() == LEGACY_DEFAULT_LABEL
            if (normalised) {
                labels.value = listOf(DEFAULT_LABEL) + labels.value.drop(1)
                assignments.value = assignments.value.mapValues { (_, label) ->
                    if (label == LEGACY_DEFAULT_LABEL) DEFAULT_LABEL else label
                }
            }
            // First run: persist the default so a later delete-all is not
            // mistaken for a fresh install on the next start.
            if (storedLabels == null || normalised) persist(lightContext)
        }
    }

    fun labelOf(roomId: String): String? = assignments.value[roomId]

    /** Assigns [label] to [roomId]; null clears it. */
    fun assign(lightContext: SealedLightContext, roomId: String, label: String?) {
        assignments.value = if (label == null) {
            assignments.value - roomId
        } else {
            assignments.value + (roomId to label)
        }
        persist(lightContext)
    }

    /**
     * Creates a label from [raw]. @return the stored name (the existing label
     * when the name already exists, case-insensitively), or null for a blank
     * name.
     */
    fun add(lightContext: SealedLightContext, raw: String): String? {
        val name = clean(raw) ?: return null
        labels.value.firstOrNull { it.equals(name, ignoreCase = true) }?.let { return it }
        labels.value = labels.value + name
        persist(lightContext)
        return name
    }

    /**
     * Renames [old] to [raw] (assignments follow). @return the stored name,
     * or null for a blank or already-used name.
     */
    fun rename(lightContext: SealedLightContext, old: String, raw: String): String? {
        val name = clean(raw) ?: return null
        if (name == old) return old
        if (labels.value.any { it.equals(name, ignoreCase = true) && it != old }) return null
        labels.value = labels.value.map { if (it == old) name else it }
        assignments.value = assignments.value.mapValues { (_, v) -> if (v == old) name else v }
        persist(lightContext)
        return name
    }

    /**
     * Deletes a label and clears it from every room. The first label (the
     * seeded Favourites, renamed or not) is persistent — never deleted.
     */
    fun delete(lightContext: SealedLightContext, name: String) {
        if (name == labels.value.firstOrNull()) return
        labels.value = labels.value - name
        assignments.value = assignments.value.filterValues { it != name }
        persist(lightContext)
    }

    private fun clean(raw: String): String? =
        raw.replace('\n', ' ').replace('\t', ' ').trim().takeIf { it.isNotEmpty() }

    private fun persist(lightContext: SealedLightContext) {
        val labelsValue = labels.value.joinToString("\n")
        val assignmentsValue = assignments.value.entries.joinToString("\n") { "${it.key}\t${it.value}" }
        persistScope.launch {
            runCatching {
                lightContext.dataStore.edit {
                    it[LABELS_KEY] = labelsValue
                    it[ASSIGNMENTS_KEY] = assignmentsValue
                }
            }
        }
    }
}

internal fun decodeLabels(raw: String?): List<String> =
    if (raw == null) listOf(ChatLabels.DEFAULT_LABEL)
    else raw.split('\n').filter { it.isNotBlank() }

internal fun decodeAssignments(raw: String?): Map<String, String> =
    raw.orEmpty().lineSequence()
        .filter { it.isNotBlank() }
        .mapNotNull { line ->
            val parts = line.split('\t', limit = 2)
            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                parts[0] to parts[1]
            } else {
                null
            }
        }
        .toMap()
