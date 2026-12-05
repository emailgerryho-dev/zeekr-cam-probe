package com.zeekrprobe.camprobe

import android.app.Application
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val dir = getExternalFilesDir(null) ?: filesDir
                dir.mkdirs()
                val f = File(dir, "camprobe_crash.txt")
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                f.appendText("=== $ts  thread=${t.name} ===\n${Log.getStackTraceString(e)}\n\n")
            } catch (_: Throwable) {
            }
            try {
                prev?.uncaughtException(t, e) ?: android.os.Process.killProcess(android.os.Process.myPid())
            } catch (_: Throwable) {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }
}
