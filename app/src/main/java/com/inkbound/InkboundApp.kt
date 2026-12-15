package com.inkbound

import android.app.Application
import android.os.Build
import com.inkbound.backup.AutoBackup
import org.lsposed.hiddenapibypass.HiddenApiBypass

class InkboundApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // The Onyx pen SDK talks to hidden framework APIs on Boox firmware; allow that (P+).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
        }
        AutoBackup.schedule(this)
    }
}
