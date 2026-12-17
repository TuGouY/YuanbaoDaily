package me.codex.yuanbaodaily

import android.app.Application
import me.codex.yuanbaodaily.config.ModeStore

class YbApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ModeStore.init(this)
    }
}
