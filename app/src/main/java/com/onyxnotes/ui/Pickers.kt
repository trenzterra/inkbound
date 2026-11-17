package com.onyxnotes.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts

/**
 * File pickers that list cloud storage.
 *
 * Android's standard picker ("Files", DocumentsUI) shows every storage provider, including the
 * Google Drive and OneDrive apps, in its ☰ menu. Some e-readers route file-picker requests to their
 * own picker, which only shows local storage. So when the standard picker is installed we ask for
 * it by name, and we ask it to show all storage locations.
 */
object Pickers {
    /** Package names of Android's standard picker (Google builds / AOSP builds). */
    private val STANDARD_PICKERS = listOf("com.google.android.documentsui", "com.android.documentsui")

    const val DRIVE_PACKAGE = "com.google.android.apps.docs"
    const val ONEDRIVE_PACKAGE = "com.microsoft.skydrive"

    /** Points [intent] at the standard picker if this device has one that can handle it. */
    fun preferStandard(c: Context, intent: Intent): Intent {
        intent.putExtra("android.content.extra.SHOW_ADVANCED", true) // show internal storage too
        intent.putExtra("android.provider.extra.SHOW_ADVANCED", true)
        for (pkg in STANDARD_PICKERS) {
            val targeted = Intent(intent).setPackage(pkg)
            if (targeted.resolveActivity(c.packageManager) != null) return targeted
        }
        return intent
    }

    fun isInstalled(c: Context, pkg: String) = runCatching { c.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    class CreateDocument(mime: String) : ActivityResultContracts.CreateDocument(mime) {
        override fun createIntent(context: Context, input: String): Intent =
            preferStandard(context, super.createIntent(context, input))
    }

    class OpenDocument : ActivityResultContracts.OpenDocument() {
        override fun createIntent(context: Context, input: Array<String>): Intent =
            preferStandard(context, super.createIntent(context, input))
    }

    class OpenDocumentTree : ActivityResultContracts.OpenDocumentTree() {
        override fun createIntent(context: Context, input: Uri?): Intent =
            preferStandard(context, super.createIntent(context, input))
    }
}
