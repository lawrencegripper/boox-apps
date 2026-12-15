package xyz.gripdev.reader

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import com.onyx.android.sdk.utils.ResManager
import org.lsposed.hiddenapibypass.HiddenApiBypass

val isOnyx: Boolean = Build.MANUFACTURER.equals("onyx", true) || Build.BRAND.equals("onyx", true)

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Trace.init(this)
        ReaderPrefs.init(this)
        Fonts.init(this)
        Todos.init(this)
        Hub.start(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) { Hub.foreground = a }
            override fun onActivityPaused(a: Activity) { if (Hub.foreground === a) Hub.foreground = null }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        if (isOnyx) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
            runCatching { ResManager.init(this) }
        }
    }
}
