package dev.handtrace.app.core

import android.content.Context
import android.os.Build
import dev.handtrace.app.BuildConfig
import dev.handtrace.app.calibration.CalibrationStorage
import dev.handtrace.app.data.SessionDatabase
import dev.handtrace.app.data.SessionRepository
import java.util.UUID

/**
 * Manual dependency container. Small, explicit and cheap: no reflection, no annotation processing,
 * and the ownership of every long-lived object is obvious.
 */
class AppContainer(context: Context) {

    val appContext: Context = context.applicationContext

    val settings = AppSettings(appContext)
    val calibrationStorage = CalibrationStorage(appContext)

    private val database = SessionDatabase.get(appContext)
    val sessionRepository = SessionRepository(appContext, database.sessionDao())
    val sessionDao = database.sessionDao()

    val appVersion: String = BuildConfig.VERSION_NAME
    val androidVersion: String = BuildConfig.VERSION_NAME.let { "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})" }

    /** Stable per-install identifier used in the protocol and in datasets. */
    val deviceId: String = loadOrCreateDeviceId()

    val deviceName: String = listOfNotNull(Build.MANUFACTURER, Build.MODEL)
        .joinToString(" ")
        .replaceFirstChar { it.uppercase() }

    private fun loadOrCreateDeviceId(): String {
        val prefs = appContext.getSharedPreferences("handtrace_identity", Context.MODE_PRIVATE)
        val existing = prefs.getString("device_id", null)
        if (existing != null) return existing
        val created = "ht-" + UUID.randomUUID().toString().take(8)
        prefs.edit().putString("device_id", created).apply()
        return created
    }
}
