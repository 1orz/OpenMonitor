package com.cloudorz.openmonitor.core.data.floatpreset

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** Saved top-left of a draggable overlay window, in px (same space as FloatWindowManager's posPrefs). */
@Serializable
data class FloatWindowPosition(val x: Int, val y: Int)

/**
 * A named floating-overlay layout: which monitors are shown plus, optionally,
 * how they look and where they sit. Nullable appearance fields mean "leave the
 * user's current value alone" — the built-ins only pick monitors, so applying
 * "Gaming" doesn't clobber a carefully tuned alpha.
 *
 * The overlay has no per-window scale setting, so a preset carries none.
 */
@Serializable
data class FloatPreset(
    val id: String,
    /** User-given name. Empty for built-ins; the UI localizes those by [id]. */
    val name: String = "",
    /** Monitor type names (FloatMonitorService.TYPE_* / FloatMonitorType.name). */
    val monitors: Set<String>,
    val alphaNormal: Float? = null,
    val alphaPinned: Float? = null,
    val miniAnchorBottom: Boolean? = null,
    val miniYOffsetDp: Int? = null,
    /** Draggable-window positions keyed by monitor type. Missing = keep current. */
    val positions: Map<String, FloatWindowPosition> = emptyMap(),
) {
    val isBuiltIn: Boolean get() = id.startsWith(FloatPresets.BUILTIN_PREFIX)
}

/** Built-in presets plus the (pure) persistence codec for user presets and app mappings. */
object FloatPresets {
    const val BUILTIN_PREFIX = "builtin_"
    const val USER_PREFIX = "user_"

    const val ID_GAMING = "builtin_gaming"
    const val ID_BENCHMARK = "builtin_benchmark"
    const val ID_STATUS_BAR = "builtin_status_bar"

    // Must stay in sync with FloatMonitorService.TYPE_* (= FloatMonitorType names).
    // Duplicated because core-data can't depend on the service module.
    const val TYPE_LOAD = "LOAD_MONITOR"
    const val TYPE_PROCESS = "PROCESS_MONITOR"
    const val TYPE_THREAD = "THREAD_MONITOR"
    const val TYPE_MINI = "MINI_MONITOR"
    const val TYPE_FPS = "FPS_RECORDER"
    const val TYPE_TEMPERATURE = "TEMPERATURE_MONITOR"

    val MONITOR_TYPES: Set<String> = linkedSetOf(
        TYPE_LOAD, TYPE_PROCESS, TYPE_THREAD, TYPE_MINI, TYPE_FPS, TYPE_TEMPERATURE,
    )

    /** Monitors whose window is draggable and therefore has a saved position. */
    val DRAGGABLE_TYPES: Set<String> = linkedSetOf(
        TYPE_LOAD, TYPE_PROCESS, TYPE_THREAD, TYPE_FPS, TYPE_TEMPERATURE,
    )

    val BUILT_INS: List<FloatPreset> = listOf(
        FloatPreset(id = ID_GAMING, monitors = setOf(TYPE_FPS)),
        // Load monitor = CPU + GPU load/freq; temperature overlay = thermal.
        FloatPreset(id = ID_BENCHMARK, monitors = setOf(TYPE_LOAD, TYPE_TEMPERATURE)),
        FloatPreset(id = ID_STATUS_BAR, monitors = setOf(TYPE_MINI)),
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val presetListSerializer = ListSerializer(FloatPreset.serializer())
    private val mappingSerializer = MapSerializer(String.serializer(), String.serializer())

    /** Drop unknown monitor types / positions so a stale or hand-edited entry can't add a bogus window. */
    fun sanitize(preset: FloatPreset): FloatPreset = preset.copy(
        monitors = preset.monitors.filterTo(linkedSetOf()) { it in MONITOR_TYPES },
        alphaNormal = preset.alphaNormal?.takeIf { it.isFinite() }?.coerceIn(MIN_ALPHA, 1f),
        alphaPinned = preset.alphaPinned?.takeIf { it.isFinite() }?.coerceIn(MIN_ALPHA, 1f),
        miniYOffsetDp = preset.miniYOffsetDp?.coerceIn(0, MAX_MINI_OFFSET_DP),
        positions = preset.positions.filterKeys { it in DRAGGABLE_TYPES },
    )

    fun encodeUserPresets(presets: List<FloatPreset>): String =
        json.encodeToString(presetListSerializer, presets)

    /**
     * Tolerant decode: corrupt JSON yields an empty list rather than a crash,
     * entries posing as built-ins or with no usable monitor are dropped, and
     * duplicate ids keep the first occurrence.
     */
    fun decodeUserPresets(raw: String?): List<FloatPreset> {
        if (raw.isNullOrBlank()) return emptyList()
        val decoded = try {
            json.decodeFromString(presetListSerializer, raw)
        } catch (_: Exception) {
            return emptyList()
        }
        return decoded.asSequence()
            .filter { it.id.isNotBlank() && !it.isBuiltIn }
            .map(::sanitize)
            .filter { it.monitors.isNotEmpty() }
            .distinctBy { it.id }
            .toList()
    }

    /** Single-preset codec (the auto-switch baseline); no built-in / id filtering. */
    fun encodePreset(preset: FloatPreset): String =
        json.encodeToString(FloatPreset.serializer(), preset)

    /** Tolerant decode of [encodePreset]: corrupt JSON or no usable monitor yields null. */
    fun decodePreset(raw: String?): FloatPreset? {
        if (raw.isNullOrBlank()) return null
        val decoded = try {
            json.decodeFromString(FloatPreset.serializer(), raw)
        } catch (_: Exception) {
            return null
        }
        return sanitize(decoded).takeIf { it.monitors.isNotEmpty() }
    }

    fun encodeMappings(mappings: Map<String, String>): String =
        json.encodeToString(mappingSerializer, mappings)

    fun decodeMappings(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return try {
            json.decodeFromString(mappingSerializer, raw)
                .filter { (pkg, id) -> pkg.isNotBlank() && id.isNotBlank() }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /** A fresh user-preset id that collides with none of [existingIds]. */
    fun newUserPresetId(existingIds: Set<String>, nowMs: Long): String {
        var n = nowMs
        while ("$USER_PREFIX$n" in existingIds) n++
        return "$USER_PREFIX$n"
    }

    /** Preset for [packageName] under [mappings], or null when unmapped / mapped to a preset that no longer exists. */
    fun resolveForPackage(
        packageName: String,
        mappings: Map<String, String>,
        availablePresetIds: Set<String>,
    ): String? = mappings[packageName]?.takeIf { it in availablePresetIds }

    // Same bounds as the float settings sliders (FloatAlphaSettingsScreen).
    private const val MIN_ALPHA = 0.2f
    private const val MAX_MINI_OFFSET_DP = 160
}
