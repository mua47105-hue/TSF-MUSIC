package com.tsf.music

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** Settings.Global animation scales that express Android's Reduce Motion state. */
internal val REDUCE_MOTION_SETTINGS: List<String> = listOf(
    Settings.Global.ANIMATOR_DURATION_SCALE,
    Settings.Global.TRANSITION_ANIMATION_SCALE,
    Settings.Global.WINDOW_ANIMATION_SCALE,
)

/**
 * #109 / F16: Android's "Remove animations" accessibility setting zeroes the
 * system animation scales. Treat a disabled animator scale (or all transition
 * scales disabled together) as Reduce Motion so Aura/Parallax freeze gates can
 * actually fire in production.
 */
internal fun systemReduceMotionEnabled(context: Context): Boolean {
    val resolver = context.contentResolver
    val animator = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    if (animator <= 0f) return true
    val transition = Settings.Global.getFloat(resolver, Settings.Global.TRANSITION_ANIMATION_SCALE, 1f)
    val window = Settings.Global.getFloat(resolver, Settings.Global.WINDOW_ANIMATION_SCALE, 1f)
    return transition <= 0f && window <= 0f
}

/**
 * Live Reduce Motion state for the shipped app: reads the platform setting on
 * entry, observes Settings.Global changes while composed, and re-reads on
 * ON_RESUME so a change made while backgrounded is picked up.
 */
@Composable
internal fun rememberSystemReduceMotion(): Boolean {
    val context = LocalContext.current.applicationContext
    var reduceMotion by remember(context) { mutableStateOf(systemReduceMotionEnabled(context)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(context, lifecycleOwner) {
        fun refresh() {
            reduceMotion = systemReduceMotionEnabled(context)
        }
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                refresh()
            }
        }
        val resolver = context.contentResolver
        for (key in REDUCE_MOTION_SETTINGS) {
            resolver.registerContentObserver(Settings.Global.getUriFor(key), false, observer)
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        refresh()
        onDispose {
            resolver.unregisterContentObserver(observer)
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
        }
    }
    return reduceMotion
}
