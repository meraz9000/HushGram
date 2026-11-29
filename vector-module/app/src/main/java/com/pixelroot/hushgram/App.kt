package com.pixelroot.hushgram

import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import android.util.Log
import com.google.android.material.color.DynamicColors
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet

class App : Application(), XposedServiceHelper.OnServiceListener {

    interface ServiceStateListener {
        fun onServiceStateChanged(service: XposedService?)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        DynamicColors.applyToActivitiesIfAvailable(this)
        XposedServiceHelper.registerListener(this)
    }

    override fun onServiceBind(service: XposedService) {
        xposedService = service
        Log.i(
            TAG,
            "Connected to ${service.frameworkName} ${service.frameworkVersion} (API ${service.apiVersion})",
        )
        val pending = pendingConfig
        if (pending != null) {
            pendingConfig = null
            persistConfig(this, pending)
        }
        for (listener in serviceListeners) {
            listener.onServiceStateChanged(service)
        }
    }

    override fun onServiceDied(service: XposedService) {
        if (xposedService == service) {
            xposedService = null
        }
        for (listener in serviceListeners) {
            listener.onServiceStateChanged(null)
        }
    }

    companion object {
        private const val TAG = "HushGramVectorApp"
        private const val LOCAL_MIRROR_PREFS = "hushgram_companion_mirror"

        @Volatile
        var instance: App? = null
            private set

        @Volatile
        var xposedService: XposedService? = null
            private set

        @Volatile
        private var pendingConfig: HushGramVectorConfig? = null

        private val serviceListeners = CopyOnWriteArraySet<ServiceStateListener>()

        fun addServiceStateListener(listener: ServiceStateListener, notifyImmediately: Boolean) {
            serviceListeners.add(listener)
            if (notifyImmediately) {
                listener.onServiceStateChanged(xposedService)
            }
        }

        fun removeServiceStateListener(listener: ServiceStateListener) {
            serviceListeners.remove(listener)
        }

        fun getInstagramPackageInfo(context: Context): PackageInfo? =
            runCatching { context.packageManager.getPackageInfo(HushGramVectorConfig.TARGET_PACKAGE, 0) }.getOrNull()

        fun loadConfig(context: Context): HushGramVectorConfig {
            val svc = xposedService
            if (svc != null && (svc.frameworkProperties and XposedService.PROP_CAP_REMOTE) != 0L) {
                val remote = runCatching {
                    HushGramVectorConfig.readFrom(svc.getRemotePreferences(HushGramVectorConfig.PREFS_GROUP))
                }.getOrNull()
                if (remote != null) return remote
            }
            val local = context.getSharedPreferences(LOCAL_MIRROR_PREFS, Context.MODE_PRIVATE)
            return HushGramVectorConfig.readFrom(local)
        }

        fun persistConfig(context: Context, config: HushGramVectorConfig): Boolean {
            val local = context.getSharedPreferences(LOCAL_MIRROR_PREFS, Context.MODE_PRIVATE)
            config.writeTo(local, commitSync = true)

            val svc = xposedService
            if (svc != null && (svc.frameworkProperties and XposedService.PROP_CAP_REMOTE) != 0L) {
                return runCatching {
                    val remote = svc.getRemotePreferences(HushGramVectorConfig.PREFS_GROUP)
                    config.writeTo(remote, commitSync = true)
                    true
                }.onFailure { t ->
                    Log.w(TAG, "Failed writing remote preferences", t)
                }.getOrDefault(false)
            } else {
                pendingConfig = config
                return false
            }
        }
    }
}
