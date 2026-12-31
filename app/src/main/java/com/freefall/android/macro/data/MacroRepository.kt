package com.freefall.android.macro.data

import android.content.Context
import com.freefall.android.macro.model.AnchorRegion
import com.freefall.android.macro.model.DetectionConfig
import com.freefall.android.macro.model.GameMacroProfile
import com.freefall.android.macro.model.MacroAiSettings
import com.freefall.android.macro.model.MacroExecutionLog
import com.freefall.android.macro.model.MacroStoreSnapshot
import com.freefall.android.macro.model.MacroTapStep
import com.freefall.android.macro.model.PopupCacheEntry
import com.freefall.android.macro.model.TokenUsage
import com.freefall.android.macro.model.UsagePeriodBucket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Local JSON-file-backed repository for multi-game macro profiles, anchors,
 * self-learning popup caches, usage/cost statistics, and bounded ring-buffer logs.
 *
 * Uses atomic temp-file + rename writes so state is never corrupted on background kills,
 * and caps logs & caches for low memory overhead on 4GB RAM Android 14 devices.
 */
class MacroRepository(
    private val storageFile: File
) {
    constructor(context: Context) : this(File(context.filesDir, "freefall_hybrid_macro_v1.json"))

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val lock = Any()
    private val _snapshot = MutableStateFlow(loadOrCreateDefault())
    val snapshot: StateFlow<MacroStoreSnapshot> = _snapshot.asStateFlow()

    val activeProfile: GameMacroProfile
        get() {
            val s = _snapshot.value
            return s.profiles.firstOrNull { it.id == s.activeProfileId }
                ?: s.profiles.firstOrNull()
                ?: defaultProfile()
        }

    fun selectProfile(profileId: String) = mutate { s ->
        if (s.profiles.any { it.id == profileId }) s.copy(activeProfileId = profileId) else s
    }

    fun createProfile(name: String, packageName: String = ""): GameMacroProfile {
        val created = GameMacroProfile(
            id = UUID.randomUUID().toString().take(8),
            name = name.trim().ifEmpty { "Game Profile" },
            packageName = packageName.trim()
        )
        mutate { s ->
            s.copy(
                activeProfileId = created.id,
                profiles = s.profiles + created
            )
        }
        return created
    }

    fun deleteProfile(profileId: String) = mutate { s ->
        if (s.profiles.size <= 1) return@mutate s
        val remaining = s.profiles.filterNot { it.id == profileId }
        val nextActive = if (s.activeProfileId == profileId) remaining.first().id else s.activeProfileId
        s.copy(activeProfileId = nextActive, profiles = remaining)
    }

    fun updateActiveProfile(transform: (GameMacroProfile) -> GameMacroProfile) = mutate { s ->
        val targetId = s.activeProfileId
        val updatedList = s.profiles.map { p ->
            if (p.id == targetId) transform(p).copy(updatedAtMs = System.currentTimeMillis()) else p
        }
        s.copy(profiles = updatedList)
    }

    fun replaceSteps(steps: List<MacroTapStep>) = updateActiveProfile { it.copy(steps = steps) }

    fun addOrUpdateStep(step: MacroTapStep) = updateActiveProfile { profile ->
        val idx = profile.steps.indexOfFirst { it.id == step.id }
        val next = if (idx >= 0) {
            profile.steps.toMutableList().apply { set(idx, step) }
        } else {
            profile.steps + step
        }
        profile.copy(steps = next)
    }

    fun removeStep(stepId: String) = updateActiveProfile { p ->
        p.copy(steps = p.steps.filterNot { it.id == stepId })
    }

    fun moveStep(stepId: String, delta: Int) = updateActiveProfile { p ->
        val list = p.steps.toMutableList()
        val idx = list.indexOfFirst { it.id == stepId }
        if (idx < 0) return@updateActiveProfile p
        val target = (idx + delta).coerceIn(0, list.lastIndex)
        if (target == idx) return@updateActiveProfile p
        val item = list.removeAt(idx)
        list.add(target, item)
        p.copy(steps = list)
    }

    fun setAnchors(anchors: List<AnchorRegion>, baselineLuminance: Double) = updateActiveProfile { p ->
        p.copy(anchors = anchors, baselineLuminance = baselineLuminance)
    }

    fun addAnchor(anchor: AnchorRegion, baselineLuminance: Double? = null) = updateActiveProfile { p ->
        val next = (p.anchors.filterNot { it.id == anchor.id } + anchor).take(MAX_ANCHORS_PER_PROFILE)
        p.copy(anchors = next, baselineLuminance = baselineLuminance ?: p.baselineLuminance)
    }

    fun removeAnchor(anchorId: String) = updateActiveProfile { p ->
        p.copy(anchors = p.anchors.filterNot { it.id == anchorId })
    }

    fun updateDetection(transform: (DetectionConfig) -> DetectionConfig) = updateActiveProfile { p ->
        p.copy(detection = transform(p.detection))
    }

    fun savePopupCacheEntry(entry: PopupCacheEntry) = updateActiveProfile { p ->
        val merged = (listOf(entry) + p.popupCache.filterNot { it.id == entry.id })
            .take(MAX_POPUP_CACHE_PER_PROFILE)
        p.copy(popupCache = merged)
    }

    fun updatePopupCacheList(entries: List<PopupCacheEntry>) = updateActiveProfile { p ->
        p.copy(popupCache = entries.take(MAX_POPUP_CACHE_PER_PROFILE))
    }

    fun clearPopupCache() = updateActiveProfile { p -> p.copy(popupCache = emptyList()) }

    fun updateAiSettings(transform: (MacroAiSettings) -> MacroAiSettings) = mutate { s ->
        s.copy(aiSettings = transform(s.aiSettings))
    }

    fun recordCacheHit(nowDate: LocalDate = LocalDate.now()) = mutate { s ->
        val dayKey = nowDate.format(DateTimeFormatter.ISO_LOCAL_DATE)
        val monthKey = dayKey.substring(0, 7)
        val today = rollBucket(s.usage.today, dayKey).let { it.copy(cacheHits = it.cacheHits + 1) }
        val month = rollBucket(s.usage.month, monthKey).let { it.copy(cacheHits = it.cacheHits + 1) }
        s.copy(
            usage = s.usage.copy(
                today = today,
                month = month,
                lifetimeCacheHits = s.usage.lifetimeCacheHits + 1
            )
        )
    }

    fun recordAiUsage(
        usage: TokenUsage,
        costUsd: Double,
        nowDate: LocalDate = LocalDate.now()
    ) = mutate { s ->
        val dayKey = nowDate.format(DateTimeFormatter.ISO_LOCAL_DATE)
        val monthKey = dayKey.substring(0, 7)
        val today = rollBucket(s.usage.today, dayKey).let {
            it.copy(
                aiCalls = it.aiCalls + 1,
                promptTokens = it.promptTokens + usage.promptTokens,
                cachedTokens = it.cachedTokens + usage.cachedTokens,
                completionTokens = it.completionTokens + usage.completionTokens,
                estimatedCostUsd = it.estimatedCostUsd + costUsd
            )
        }
        val month = rollBucket(s.usage.month, monthKey).let {
            it.copy(
                aiCalls = it.aiCalls + 1,
                promptTokens = it.promptTokens + usage.promptTokens,
                cachedTokens = it.cachedTokens + usage.cachedTokens,
                completionTokens = it.completionTokens + usage.completionTokens,
                estimatedCostUsd = it.estimatedCostUsd + costUsd
            )
        }
        s.copy(
            usage = s.usage.copy(
                today = today,
                month = month,
                lifetimeAiCalls = s.usage.lifetimeAiCalls + 1
            )
        )
    }

    fun appendLog(log: MacroExecutionLog) = mutate { s ->
        s.copy(logs = (listOf(log) + s.logs).take(MAX_LOGS))
    }

    fun clearLogs() = mutate { s -> s.copy(logs = emptyList()) }

    fun exportLogsText(): String = buildString {
        appendLine("Freefall Hybrid Macro Execution Logs")
        for (log in _snapshot.value.logs) {
            append("[${log.timestampMs}] [${log.state.name}] ${log.message}")
            log.anchorHammingSummary?.let { append(" | anchor=$it") }
            log.luminanceDeltaPct?.let { append(" | lumDelta=${"%.1f".format(it)}%") }
            if (log.cacheHit) append(" | CACHE_HIT(0원)")
            log.modelUsed?.let { append(" | model=$it") }
            log.thinkingEnabled?.let { append(" | thinking=$it") }
            log.latencyMs?.let { append(" | ${it}ms") }
            log.usage?.let { append(" | tok=${it.promptTokens}/${it.cachedTokens}c/${it.completionTokens}") }
            log.recoverySucceeded?.let { append(" | recovered=$it") }
            appendLine()
            log.rawOrParsedJson?.let { appendLine("   json: ${it.take(300)}") }
        }
    }

    private fun rollBucket(existing: UsagePeriodBucket, periodKey: String): UsagePeriodBucket =
        if (existing.periodKey == periodKey) existing else UsagePeriodBucket(periodKey = periodKey)

    private fun mutate(transform: (MacroStoreSnapshot) -> MacroStoreSnapshot) {
        synchronized(lock) {
            val next = transform(_snapshot.value)
            _snapshot.value = next
            persist(next)
        }
    }

    private fun loadOrCreateDefault(): MacroStoreSnapshot {
        if (storageFile.exists()) {
            val parsed = runCatching {
                json.decodeFromString<MacroStoreSnapshot>(storageFile.readText(Charsets.UTF_8))
            }.getOrNull()
            if (parsed != null && parsed.profiles.isNotEmpty()) {
                return parsed
            }
        }
        val def = defaultProfile()
        return MacroStoreSnapshot(
            activeProfileId = def.id,
            profiles = listOf(def)
        ).also { persist(it) }
    }

    private fun persist(snapshot: MacroStoreSnapshot) {
        runCatching {
            storageFile.parentFile?.mkdirs()
            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            tmp.writeText(json.encodeToString(snapshot), Charsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun defaultProfile(): GameMacroProfile = GameMacroProfile(
        id = "default_game",
        name = "Default Idle Game"
    )

    companion object {
        const val MAX_ANCHORS_PER_PROFILE = 12
        const val MAX_POPUP_CACHE_PER_PROFILE = 64
        const val MAX_LOGS = 200
    }
}
