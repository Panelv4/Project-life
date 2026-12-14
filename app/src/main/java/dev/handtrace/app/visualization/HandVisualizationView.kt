package dev.handtrace.app.visualization

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLSurfaceView
import android.view.MotionEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/**
 * GLSurfaceView with orbit/zoom gestures. The renderer is exposed so a controller can push frames
 * from the measurement thread; the view itself only owns interaction state.
 */
@SuppressLint("ViewConstructor")
class HandVisualizationView(context: Context) : GLSurfaceView(context) {

    val renderer = HandRenderer()

    private var lastX = 0f
    private var lastY = 0f
    private var activePointerId = -1
    private var previousPinchDistance = 0f

    init {
        setEGLContextClientVersion(2)
        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    fun submit(frame: RenderFrame) {
        queueEvent { renderer.update(frame) }
    }

    fun resetCamera() {
        queueEvent {
            renderer.yawDeg = -35f
            renderer.pitchDeg = 18f
            renderer.distanceMm = 420f
        }
    }

    /**
     * Camera pose for the virtual scene: looking at the keyboard from the user's side.
     *
     * In environment coordinates the camera is at z = 0 and the scene is further away, so the orbit has to
     * start on the −z side (yaw 145°) — otherwise the first thing a user sees is the back of the keyboard.
     */
    fun resetCameraForEnvironment() {
        queueEvent {
            renderer.yawDeg = 145f
            renderer.pitchDeg = 8f
            renderer.distanceMm = 620f
        }
    }

    /** Measured render rate of the GL surface, for the performance panel. */
    val renderFps: Double get() = renderer.renderFps

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                activePointerId = event.getPointerId(0)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    previousPinchDistance = spacing(event)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    val distance = spacing(event)
                    if (previousPinchDistance > 0f) {
                        val scale = previousPinchDistance / distance
                        queueEvent { renderer.distanceMm = (renderer.distanceMm * scale).coerceIn(120f, 2500f) }
                    }
                    previousPinchDistance = distance
                } else {
                    val index = event.findPointerIndex(activePointerId)
                    if (index >= 0) {
                        val dx = event.getX(index) - lastX
                        val dy = event.getY(index) - lastY
                        lastX = event.getX(index)
                        lastY = event.getY(index)
                        queueEvent {
                            renderer.yawDeg += dx * 0.4f
                            renderer.pitchDeg = (renderer.pitchDeg + dy * 0.4f).coerceIn(-85f, 85f)
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activePointerId = -1
                previousPinchDistance = 0f
            }
        }
        performClick()
        return true
    }

    private fun spacing(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        val dx = event.getX(0) - event.getX(1)
        val dy = event.getY(0) - event.getY(1)
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }
}

/** Compose wrapper; [onReady] receives the view so the owner can push frames into it. */
@Composable
fun HandVisualization(
    modifier: Modifier = Modifier,
    onReady: (HandVisualizationView) -> Unit,
) {
    Box(modifier = modifier) {
        AndroidView(
            factory = { context ->
                HandVisualizationView(context).also(onReady)
            },
            modifier = modifier,
        )
    }
}
