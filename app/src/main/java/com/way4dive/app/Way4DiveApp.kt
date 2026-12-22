package com.way4dive.app

import android.app.Application
import com.way4dive.app.data.SettingsRepository

class Way4DiveApp : Application() {
    lateinit var settingsRepository: SettingsRepository
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        settingsRepository = SettingsRepository(this)
    }

    companion object {
        lateinit var instance: Way4DiveApp
            private set
    }
}
