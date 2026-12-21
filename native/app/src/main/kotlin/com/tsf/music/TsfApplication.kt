package com.tsf.music

import android.app.Application
import com.tsf.music.core.audio.PlaybackMindbeatProvider
import com.tsf.music.core.database.AndroidSqliteDriver

/** Installs the real SQLite driver + MINDBEAT provider for every process entry point (#32). */
class TsfApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AndroidSqliteDriver.install()
        PlaybackMindbeatProvider.install { context -> TsfMindbeat.get(context).playback }
    }
}
