package com.tsf.music

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.tsf.music.core.audio.PlaybackService
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * #37 — real foreground MediaSessionService lifecycle for the shipped app.
 *
 * The activity (1) starts `PlaybackService` (declared in the manifest as an
 * exported `MediaSessionService` with `FOREGROUND_SERVICE_MEDIA_PLAYBACK`)
 * so the shared engine's session owns the media notification and lock-screen
 * transport, (2) binds a real Media3 [MediaController] against the service
 * session token for the activity's lifetime, and (3) installs the
 * POST_NOTIFICATIONS runtime request (Android 13+) used by the playback
 * controller's platform seam exactly once before the first foreground
 * notification.
 */
class MainActivity : ComponentActivity() {
    private var sessionController: DeferredHandle<MediaController>? = null
    private val containerReady = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // P0 #3 / A47: install the real network+persistence graph and fetch the
        // true network kind exactly once at setup (TS PlayerProvider.tsx:260).
        // #126: database open + persisted store hydration run off Main; the
        // shell waits for the boot gate instead of composing against a
        // half-built graph or stalling the main looper on disk I/O.
        TsfContainer.postNotificationsRequester = {
            requestPostNotificationsOnce()
        }
        containerReady.value = TsfContainer.isInitialized()
        lifecycleScope.launch {
            if (!TsfContainer.isInitialized()) {
                withContext(Dispatchers.IO) {
                    TsfContainer.init(applicationContext)
                }
            }
            // #37/#81 — the service + its session exist before the first note.
            // Plain startService (foreground-app context): Media3 promotes the
            // service to the foreground itself once playback starts and the
            // media notification must show — a startForegroundService here would
            // arm the FGS start timeout that an idle player never discharges.
            // Started only after the graph exists so the service adopts the
            // same MINDBEAT runtime instead of opening SQLite on Main.
            startPlaybackService(applicationContext)
            bindSessionController()
            TsfContainer.refreshAtBoot()
            containerReady.value = true
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
        )
        setContent {
            PulseTheme {
                if (containerReady.value || TsfContainer.isInitialized()) {
                    TsfApp()
                } else {
                    Box(Modifier.fillMaxSize().background(PulseColors.paper))
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        TsfContainer.onAppState("active")
    }

    override fun onStop() {
        super.onStop()
        TsfContainer.onAppState("background")
    }

    override fun onDestroy() {
        // #88 — close the deferred bind before the activity dies; a controller
        // that completes afterwards is released by DeferredHandle, never
        // assigned to a destroyed activity.
        sessionController?.close()
        sessionController = null
        if (TsfContainer.postNotificationsRequester != null) {
            TsfContainer.postNotificationsRequester = null
        }
        super.onDestroy()
    }

    /** True when the real Media3 session controller is bound (#37). */
    fun isSessionControllerBound(): Boolean = sessionController?.current()?.isConnected == true

    /**
     * #37 — binds a real Media3 session controller against the
     * `PlaybackService` session token. The controller keeps the app-side
     * handle to the service session alive for the activity lifetime and is
     * the system-facing proof the service is bound, not merely started.
     * The Robolectric sandbox cannot deliver a real binder connection
     * (its shadowed bindService hands media3 a null ComponentName), so the
     * binding is skipped there; the API-36 emulator suite binds for real.
     */
    private fun bindSessionController() {
        if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) return
        val token = SessionToken(applicationContext, ComponentName(this, PlaybackService::class.java))
        sessionController = DeferredHandle(
            build = { MediaController.Builder(applicationContext, token).buildAsync() },
            release = { controller -> controller.release() },
            onFailure = { t ->
                com.tsf.music.core.network.NetworkRuntime
                    .bestEffortFailure("app.session.controller.bind", t)
            },
        ).also { it.start() }
    }

    /** #37 — Android 13+ runtime notification permission, requested once. */
    private fun requestPostNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            REQUEST_POST_NOTIFICATIONS,
        )
    }

    companion object {
        private const val REQUEST_POST_NOTIFICATIONS = 4101
    }
}
