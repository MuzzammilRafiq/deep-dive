package com.deep.dive

import android.app.Application
import com.deep.dive.app.AppGraph
import com.deep.dive.i18n.Lang
import com.deep.dive.log.AppLog
import com.deep.dive.log.LogSetup

class PhoneUseApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Before anything else, so that a failure in the rest of the start is logged.
        LogSetup.start(this)
        updateLanguage(resources.configuration)
        AppGraph.init(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        AppLog.d("app") { "the system asked to free memory (level $level)" }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        AppLog.d("app") { "configuration changed: $newConfig" }
        updateLanguage(newConfig)
    }

    /** A per-app language (Android 13+) wins: a configuration change can carry the system's languages instead. */
    private fun updateLanguage(config: android.content.res.Configuration) {
        val perApp = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            getSystemService(android.app.LocaleManager::class.java).applicationLocales
        } else {
            android.os.LocaleList.getEmptyLocaleList()
        }
        Lang.update(if (perApp.isEmpty) config.locales else perApp)
        com.deep.dive.i18n.Region.update(android.content.res.Resources.getSystem().configuration.locales)
    }
}
