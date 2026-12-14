package dev.handtrace.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.remember
import dev.handtrace.app.core.AppContainer
import dev.handtrace.app.ui.HandTraceApp
import dev.handtrace.app.ui.HandTraceTheme

class MainActivity : ComponentActivity() {

    private lateinit var container: AppContainer

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        container = AppContainer(this)
        // Capture sessions are long: the screen must not sleep while streaming landmark observations.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            HandTraceTheme {
                val appContainer = remember { container }
                HandTraceApp(
                    container = appContainer,
                    activity = this,
                    lifecycleOwner = this,
                )
            }
        }
    }
}
