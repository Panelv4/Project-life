package dev.handtrace.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import dev.handtrace.app.core.AppContainer
import dev.handtrace.app.master.MasterController
import dev.handtrace.app.secondary.SecondaryController

private enum class Screen { HOME, MASTER, SECONDARY, CALIBRATION, SESSIONS, SETTINGS, VALIDATION, DOCS }

@Composable
fun HandTraceApp(container: AppContainer, activity: ComponentActivity, lifecycleOwner: LifecycleOwner) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var screen by remember { mutableStateOf(Screen.HOME) }
    val history = remember { mutableStateListOf<Screen>() }

    var masterController by remember { mutableStateOf<MasterController?>(null) }
    var secondaryController by remember { mutableStateOf<SecondaryController?>(null) }

    var cameraGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    var pendingRole by remember { mutableStateOf<Screen?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraGranted = granted
    }

    val sessions by container.sessionRepository.sessions.collectAsState(initial = emptyList())
    val activeCalibration = remember(screen, masterController?.state?.value?.calibrationId) { container.calibrationStorage.active() }

    val goBack: () -> Unit = back@{
        val previous = history.removeLastOrNull() ?: Screen.HOME
        when (screen) {
            Screen.MASTER -> {
                masterController?.stop()
                masterController = null
            }
            Screen.SECONDARY -> {
                secondaryController?.stop()
                secondaryController = null
            }
            else -> Unit
        }
        screen = previous
    }

    val navigate: (Screen) -> Unit = { next ->
        if (next != screen) {
            history.add(screen)
            screen = next
        }
    }

    val enterRole: (Screen) -> Unit = { role ->
        if (!cameraGranted) {
            pendingRole = role
            permissionLauncher.launch(Manifest.permission.CAMERA)
        } else {
            when (role) {
                Screen.MASTER -> if (masterController == null) {
                    masterController = MasterController(
                        context = context,
                        lifecycleOwner = lifecycleOwner,
                        settings = container.settings,
                        calibrationStorage = container.calibrationStorage,
                        sessionDao = container.sessionDao,
                        scope = scope,
                        deviceId = container.deviceId,
                        deviceName = container.deviceName,
                        appVersion = container.appVersion,
                        androidVersion = container.androidVersion,
                    )
                }
                Screen.SECONDARY -> if (secondaryController == null) {
                    secondaryController = SecondaryController(
                        context = context,
                        lifecycleOwner = lifecycleOwner,
                        settings = container.settings,
                        scope = scope,
                        deviceId = container.deviceId,
                        deviceName = container.deviceName,
                        appVersion = container.appVersion,
                        androidVersion = container.androidVersion,
                    )
                }
                else -> Unit
            }
            history.clear()
            screen = role
        }
    }

    LaunchedEffect(cameraGranted, pendingRole) {
        val role = pendingRole
        if (cameraGranted && role != null) {
            pendingRole = null
            enterRole(role)
        }
    }

    LaunchedEffect(masterController) {
        masterController?.start()
    }
    LaunchedEffect(secondaryController) {
        secondaryController?.start()
    }

    DisposableEffect(Unit) {
        onDispose {
            masterController?.stop()
            secondaryController?.stop()
        }
    }

    // Background/foreground is a lifecycle event, not an accident: while backgrounded the camera
    // session is released by the system and the watchdog stands down; on return the pipeline is
    // re-verified and rebuilt if frames do not resume.
    DisposableEffect(lifecycleOwner, masterController, secondaryController) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_START -> {
                    masterController?.onAppForeground()
                    secondaryController?.onAppForeground()
                }
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                    masterController?.onAppBackground()
                    secondaryController?.onAppBackground()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    BackHandler(enabled = history.isNotEmpty()) { goBack() }

    Surface(modifier = Modifier.padding(0.dp)) {
        when (screen) {
            Screen.HOME -> HomeScreen(
                deviceName = container.deviceName,
                deviceId = container.deviceId,
                appVersion = container.appVersion,
                calibrationSummary = activeCalibration?.let { bundle ->
                    "active calibration ${bundle.id}: ${bundle.target.columns}×${bundle.target.rows} corners, " +
                        "${bundle.target.squareSizeMm} mm squares"
                } ?: "No active calibration. 3D measurement is disabled until both cameras are calibrated together.",
                calibrationGrade = masterController?.state?.value?.calibrationGrade,
                sessionCount = sessions.size,
                lastSessionSummary = sessions.firstOrNull()?.let { "last: ${it.name} · ${it.frameCount} frames · ${it.validMeasurements} measurements" },
                onStartMaster = { enterRole(Screen.MASTER) },
                onStartSecondary = { enterRole(Screen.SECONDARY) },
                onOpenCalibration = { if (masterController == null) enterRole(Screen.MASTER) else navigate(Screen.CALIBRATION) },
                onOpenSessions = { navigate(Screen.SESSIONS) },
                onOpenSettings = { navigate(Screen.SETTINGS) },
                onOpenValidation = { navigate(Screen.VALIDATION) },
                onOpenDocs = { navigate(Screen.DOCS) },
            )

            Screen.MASTER -> {
                val controller = masterController
                if (controller == null) {
                    Placeholder("MASTER is not running", "Return to Home and start MASTER mode.")
                } else {
                    MasterScreen(
                        controller = controller,
                        settings = container.settings,
                        onBack = goBack,
                        onOpenCalibration = { navigate(Screen.CALIBRATION) },
                        onOpenSessions = { navigate(Screen.SESSIONS) },
                        onOpenSettings = { navigate(Screen.SETTINGS) },
                    )
                }
            }

            Screen.SECONDARY -> {
                val controller = secondaryController
                if (controller == null) {
                    Placeholder("SECONDARY is not running", "Return to Home and start SECONDARY camera mode.")
                } else {
                    SecondaryScreen(
                        controller = controller,
                        settings = container.settings,
                        onBack = goBack,
                        onOpenSettings = { navigate(Screen.SETTINGS) },
                    )
                }
            }

            Screen.CALIBRATION -> {
                val controller = masterController
                if (controller == null) {
                    Placeholder("Calibration needs MASTER mode", "Calibration uses the tablet camera and the phone link.")
                } else {
                    CalibrationScreen(
                        controller = controller,
                        settings = container.settings,
                        onBack = goBack,
                        onOpenSettings = { navigate(Screen.SETTINGS) },
                    )
                }
            }

            Screen.SESSIONS -> SessionsScreen(repository = container.sessionRepository, onBack = goBack)
            Screen.SETTINGS -> SettingsScreen(
                settings = container.settings,
                onBack = goBack,
                onReapply = { masterController?.applySettings() },
            )
            Screen.VALIDATION -> ValidationScreen(repository = container.sessionRepository, onBack = goBack)
            Screen.DOCS -> DocsScreen(onBack = goBack)
        }
    }

}

@Composable
private fun Placeholder(title: String, subtitle: String) {
    Column(modifier = Modifier.padding(16.dp)) {
        Text(title, style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
        Text(subtitle, style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
    }
}
