package com.boxvpn.tv

import android.content.Context
import android.os.Build
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions
import java.io.File

/** Thin wrapper around the sing-box core (libbox) process-wide setup. */
object Core {

    @Volatile
    private var setupDone = false

    /** libbox needs its directories and options once per process, before any other call. */
    fun setup(context: Context) {
        if (setupDone) return
        synchronized(this) {
            if (setupDone) return
            val app = context.applicationContext
            val base = app.filesDir
            val working = File(base, "core").apply { mkdirs() }
            val temp = File(app.cacheDir, "core").apply { mkdirs() }
            Libbox.setup(
                SetupOptions().apply {
                    basePath = base.path
                    workingPath = working.path
                    tempPath = temp.path
                    // Workaround for https://github.com/golang/go/issues/68760 (same rule as sing-box-for-android).
                    fixAndroidStack = Build.VERSION.SDK_INT in 24..25 || Build.VERSION.SDK_INT >= 28
                    logMaxLines = 300
                    debug = false
                    crashReportSource = "Application"
                    appVersion = BuildConfig.VERSION_CODE.toString()
                    appMarketingVersion = BuildConfig.VERSION_NAME
                },
            )
            setupDone = true
        }
    }

    fun version(): String = try {
        Libbox.version()
    } catch (_: Throwable) {
        "unknown"
    }

    /** Validates a config with the core itself. Returns null when it is valid, else the error text. */
    fun checkConfig(config: String): String? = try {
        Libbox.checkConfig(config)
        null
    } catch (e: Exception) {
        e.message ?: e.javaClass.simpleName
    }
}
