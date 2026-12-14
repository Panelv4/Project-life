package dev.handtrace.app.calibration

import android.content.Context
import android.util.Log
import dev.handtrace.core.calibration.CalibrationBundle
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Persists calibration bundles as JSON files in the app's private storage.
 *
 * A calibration is never modified in place: a new bundle gets a new id (derived from its numbers),
 * so every recorded dataset can be traced back to the exact parameters that produced it.
 */
class CalibrationStorage(context: Context) {

    private val directory = File(context.filesDir, "calibrations").apply { mkdirs() }
    private val preferences = context.getSharedPreferences("handtrace_calibration", Context.MODE_PRIVATE)
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
        namingStrategy = kotlinx.serialization.json.JsonNamingStrategy.SnakeCase
    }

    fun save(bundle: CalibrationBundle): File? = try {
        val file = File(directory, "${bundle.id}.json")
        file.writeText(json.encodeToString(CalibrationBundle.serializer(), bundle))
        if (activeId() == null) setActiveId(bundle.id)
        file
    } catch (t: Throwable) {
        Log.e(TAG, "could not save calibration", t)
        null
    }

    fun list(): List<CalibrationBundle> {
        val files = directory.listFiles { file -> file.extension == "json" } ?: return emptyList()
        return files.mapNotNull { file ->
            runCatching {
                json.decodeFromString(CalibrationBundle.serializer(), file.readText())
            }.getOrNull()
        }.sortedByDescending { it.createdAtEpochMs }
    }

    fun load(id: String): CalibrationBundle? {
        val file = File(directory, "$id.json")
        if (!file.exists()) return null
        return runCatching { json.decodeFromString(CalibrationBundle.serializer(), file.readText()) }.getOrNull()
    }

    fun activeId(): String? = preferences.getString(KEY_ACTIVE, null)

    fun active(): CalibrationBundle? = activeId()?.let { load(it) }

    fun setActiveId(id: String) {
        preferences.edit().putString(KEY_ACTIVE, id).apply()
    }

    fun clearActive() {
        preferences.edit().remove(KEY_ACTIVE).apply()
    }

    fun delete(id: String): Boolean {
        val deleted = File(directory, "$id.json").delete()
        if (activeId() == id) clearActive()
        return deleted
    }

    /** Export a calibration next to a dataset so the dataset is self-describing. */
    fun bundleJson(bundle: CalibrationBundle): String =
        json.encodeToString(CalibrationBundle.serializer(), bundle)

    companion object {
        private const val TAG = "CalibrationStorage"
        private const val KEY_ACTIVE = "active_calibration_id"
    }
}
