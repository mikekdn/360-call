package app.x6call

import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.os.Bundle
import com.arashivision.sdk.camera.InstaCameraSDK
import com.arashivision.sdk.media.InstaMediaSDK

class CallApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashReports.install(this)
        val cache = externalCacheDir?.absolutePath
        InstaCameraSDK.init(this) {
            cacheDir = cache
        }
        InstaMediaSDK.init(this)

        // Whether any screen of the app can be seen (the floating call window counts): there are
        // no notifications then, and those already shown are cleared when the app comes back.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var showing = 0
            override fun onActivityStarted(activity: Activity) {
                showing++
                onScreen = true
                val manager = getSystemService(NotificationManager::class.java)
                manager.activeNotifications.filter { !it.isOngoing }.forEach { manager.cancel(it.id) }
            }
            override fun onActivityStopped(activity: Activity) {
                showing = (showing - 1).coerceAtLeast(0)
                onScreen = showing > 0
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    companion object {
        @Volatile
        var onScreen = false
            private set
    }
}
