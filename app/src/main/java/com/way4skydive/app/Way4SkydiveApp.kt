package com.way4skydive.app

import android.app.Application
import com.way4skydive.app.data.SettingsRepository

class Way4SkydiveApp : Application() {
    lateinit var settingsRepository: SettingsRepository
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        settingsRepository = SettingsRepository(this)
    }

    companion object {
        lateinit var instance: Way4SkydiveApp
            private set
    }
}
