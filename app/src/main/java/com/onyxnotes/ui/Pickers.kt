package com.onyxnotes.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract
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

    /** Which app handles file pickers here: null means the standard one. */
    fun defaultPickerIfNotStandard(c: Context): String? {
        val pm = c.packageManager
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
        val standard = STANDARD_PICKERS.any { Intent(i).setPackage(it).resolveActivity(pm) != null }
        if (standard) return null
        val info = pm.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY) ?: return "none"
        return info.activityInfo.applicationInfo.loadLabel(pm).toString()
    }

    fun isInstalled(c: Context, pkg: String) = runCatching { c.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    /** Names of every storage provider the picker can show (e.g. "Drive", "OneDrive", "Downloads"). */
    fun storageProviders(c: Context): List<Pair<String, String>> =
        c.packageManager.queryIntentContentProviders(Intent(DocumentsContract.PROVIDER_INTERFACE), 0)
            .map { it.providerInfo.loadLabel(c.packageManager).toString() to it.providerInfo.packageName }
            .distinct()

    class CreateDocument(mime: String) : ActivityResultContracts.CreateDocument(mime) {
        override fun createIntent(context: Context, input: String): Intent =
            preferStandard(context, super.createIntent(context, input))
    }

    class OpenDocument : ActivityResultContracts.OpenDocument() {
        override fun createIntent(context: Context, input: Array<String>): Intent =
            preferStandard(context, super.createIntent(context, input))
    }

    /**
     * Pick an *existing* file to keep updating (asks for lasting read + write access). OneDrive only
     * appears in pickers for existing files, never for saving new ones.
     */
    class OpenDocumentForWriting : ActivityResultContracts.OpenDocument() {
        override fun createIntent(context: Context, input: Array<String>): Intent =
            preferStandard(context, super.createIntent(context, input)).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
    }

    class OpenDocumentTree : ActivityResultContracts.OpenDocumentTree() {
        override fun createIntent(context: Context, input: Uri?): Intent =
            preferStandard(context, super.createIntent(context, input))
    }
}
