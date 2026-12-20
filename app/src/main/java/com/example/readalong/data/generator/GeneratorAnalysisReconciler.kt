package com.example.readalong.data.generator

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import java.security.MessageDigest

/**
 * Deterministic comparison of two structured chapter-analysis proposals.
 *
 * This class deliberately does not choose a winner. A disagreement is evidence for review,
 * not permission to replace the canonical cast or a user-confirmed speaker assignment.
 */
object GeneratorAnalysisReconciler {
    fun compare(cloudJson: String, localJson: String): JSONObject {
        val cloud = JSONObject(cloudJson)
        val local = JSONObject(localJson)
        val cloudChapter = cloud.optString("chapter_id")
        val localChapter = local.optString("chapter_id")
        require(cloudChapter.isNotBlank() && cloudChapter == localChapter) {
            "Provider results must refer to the same chapter."
        }

        val discrepancies = JSONArray()
        val cloudEntities = cloud.optJSONArray("entities")
        val localEntities = local.optJSONArray("entities")
        val cloudDialogue = cloud.optJSONArray("dialogue")
        val localDialogue = local.optJSONArray("dialogue")
        duplicateKeys(cloudEntities) { normalize(it.optString("canonical_name").ifBlank { it.optString("name") }) }
            .forEach { (key, count) -> discrepancies.put(discrepancy("duplicate_entity_cloud", key, count.toString(), "")) }
        duplicateKeys(localEntities) { normalize(it.optString("canonical_name").ifBlank { it.optString("name") }) }
            .forEach { (key, count) -> discrepancies.put(discrepancy("duplicate_entity_local", key, "", count.toString())) }
        duplicateKeys(cloudDialogue) { normalize(it.optString("quote")) }
            .forEach { (key, count) -> discrepancies.put(discrepancy("duplicate_dialogue_cloud", key, count.toString(), "")) }
        duplicateKeys(localDialogue) { normalize(it.optString("quote")) }
            .forEach { (key, count) -> discrepancies.put(discrepancy("duplicate_dialogue_local", key, "", count.toString())) }
        compareEntities(cloudEntities, localEntities, discrepancies)
        compareDialogue(cloudDialogue, localDialogue, discrepancies)

        return JSONObject()
            .put("schema_version", 1)
            .put("chapter_id", cloudChapter)
            .put("status", if (discrepancies.length() == 0) "agreement" else "needs_review")
            .put("cloud_provider", providerLabel(cloud, "cloud"))
            .put("local_provider", providerLabel(local, "local"))
            .put("discrepancy_count", discrepancies.length())
            .put("discrepancies", discrepancies)
            .put("cloud_result", cloud)
            .put("local_result", local)
    }

    private fun compareEntities(cloud: JSONArray?, local: JSONArray?, out: JSONArray) {
        val cloudEntities = entityIndex(cloud)
        val localEntities = entityIndex(local)
        (cloudEntities.keys + localEntities.keys).toSortedSet().forEach { key ->
            val c = cloudEntities[key]
            val l = localEntities[key]
            when {
                c == null -> out.put(discrepancy("entity_only_local", key, "", l?.optString("canonical_name").orEmpty()))
                l == null -> out.put(discrepancy("entity_only_cloud", key, c?.optString("canonical_name").orEmpty(), ""))
                else -> {
                    val cloudKind = c.optBoolean("is_character") || c.optBoolean("is_possible_speaker")
                    val localKind = l.optBoolean("is_character") || l.optBoolean("is_possible_speaker")
                    if (cloudKind != localKind) {
                        out.put(discrepancy("entity_role_conflict", key, cloudKind.toString(), localKind.toString()))
                    }
                    val cloudAliases = stringSet(c.optJSONArray("aliases"))
                    val localAliases = stringSet(l.optJSONArray("aliases"))
                    if (cloudAliases != localAliases) {
                        out.put(discrepancy("alias_conflict", key, cloudAliases.sorted().joinToString(", "), localAliases.sorted().joinToString(", ")))
                    }
                    if (c.has("confidence") && l.has("confidence") &&
                        kotlin.math.abs(c.optDouble("confidence") - l.optDouble("confidence")) >= 0.30
                    ) {
                        out.put(discrepancy("entity_confidence_conflict", key, c.optDouble("confidence").toString(), l.optDouble("confidence").toString()))
                    }
                }
            }
        }
    }

    private fun compareDialogue(cloud: JSONArray?, local: JSONArray?, out: JSONArray) {
        val cloudDialogue = dialogueIndex(cloud)
        val localDialogue = dialogueIndex(local)
        (cloudDialogue.keys + localDialogue.keys).toSortedSet().forEach { quoteKey ->
            val c = cloudDialogue[quoteKey]
            val l = localDialogue[quoteKey]
            when {
                c == null -> out.put(discrepancy("dialogue_only_local", quoteKey, "", l?.optString("speaker_name").orEmpty()))
                l == null -> out.put(discrepancy("dialogue_only_cloud", quoteKey, c?.optString("speaker_name").orEmpty(), ""))
                else -> {
                    val cloudSpeaker = normalize(c.optString("speaker_name"))
                    val localSpeaker = normalize(l.optString("speaker_name"))
                    if (cloudSpeaker != localSpeaker) {
                        out.put(discrepancy("speaker_conflict", quoteKey, c.optString("speaker_name"), l.optString("speaker_name")))
                    }
                    if (c.has("confidence") && l.has("confidence") &&
                        kotlin.math.abs(c.optDouble("confidence") - l.optDouble("confidence")) >= 0.30
                    ) {
                        out.put(discrepancy("dialogue_confidence_conflict", quoteKey, c.optDouble("confidence").toString(), l.optDouble("confidence").toString()))
                    }
                }
            }
        }
    }

    private fun duplicateKeys(array: JSONArray?, keyOf: (JSONObject) -> String): Map<String, Int> {
        if (array == null) return emptyMap()
        val counts = mutableMapOf<String, Int>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val key = keyOf(item)
            if (key.isNotBlank()) counts[key] = (counts[key] ?: 0) + 1
        }
        return counts.filterValues { it > 1 }
    }

    private fun entityIndex(array: JSONArray?): Map<String, JSONObject> = buildMap {
        if (array == null) return@buildMap
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val name = normalize(item.optString("canonical_name").ifBlank { item.optString("name") })
            if (name.isNotBlank()) putIfAbsent(name, item)
        }
    }

    /** Indexes identical utterances by their occurrence order instead of collapsing them by quote. */
    private fun dialogueIndex(array: JSONArray?): Map<String, JSONObject> = buildMap {
        if (array == null) return@buildMap
        val occurrences = mutableMapOf<String, Int>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val quote = normalize(item.optString("quote"))
            if (quote.isBlank()) continue
            val occurrence = occurrences.getOrDefault(quote, 0) + 1
            occurrences[quote] = occurrence
            put("$quote#occurrence:$occurrence", item)
        }
    }

    private fun stringSet(array: JSONArray?): Set<String> {
        if (array == null) return emptySet()
        return buildSet {
            for (index in 0 until array.length()) {
                val value = normalize(array.optString(index))
                if (value.isNotBlank()) add(value)
            }
        }
    }

    private fun discrepancy(type: String, key: String, cloudValue: String, localValue: String): JSONObject {
        val stable = "$type|$key|$cloudValue|$localValue"
        val id = MessageDigest.getInstance("SHA-256").digest(stable.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return JSONObject()
            .put("id", id)
            .put("type", type)
            .put("key", key)
            .put("cloud_value", cloudValue)
            .put("local_value", localValue)
            .put("resolution", "needs_review")
    }

    private fun providerLabel(result: JSONObject, fallback: String): String =
        result.optJSONObject("provenance")?.optString("provider")?.takeIf { !it.isNullOrBlank() } ?: fallback

    private fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .trim()
        .lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), " ")
}
