package com.onyxnotes.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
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
    const val DRIVE_PACKAGE = "com.google.android.apps.docs"
    const val ONEDRIVE_PACKAGE = "com.microsoft.skydrive"

    /**
     * Points [intent] at Android's "Files" picker (the one with the ☰ sidebar listing Drive,
     * OneDrive, network places, …) if this device has it, even when the device's default is its
     * own simpler picker. Looks at every app that can handle the request and prefers, in order:
     * Android's DocumentsUI (whatever the device maker named its package), then an app called
     * "Files". Otherwise leaves the choice to the device.
     */
    fun preferStandard(c: Context, intent: Intent): Intent {
        intent.putExtra("android.content.extra.SHOW_ADVANCED", true) // show internal storage too
        intent.putExtra("android.provider.extra.SHOW_ADVANCED", true)
        val target = filesPicker(c, intent) ?: return intent
        return Intent(intent).setComponent(target)
    }

    /** The Files picker's component for [intent], or null if there isn't one. */
    fun filesPicker(c: Context, intent: Intent): ComponentName? {
        val pm = c.packageManager
        val handlers = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            .filter { it.activityInfo.exported && it.activityInfo.enabled }
        fun label(r: ResolveInfo) = runCatching { r.activityInfo.applicationInfo.loadLabel(pm).toString() }.getOrDefault("")
        val best = handlers.firstOrNull { it.activityInfo.packageName.contains("documentsui", ignoreCase = true) }
            ?: handlers.firstOrNull { label(it).equals("Files", ignoreCase = true) }
            ?: return null
        return ComponentName(best.activityInfo.packageName, best.activityInfo.name)
    }

    fun isInstalled(c: Context, pkg: String) = runCatching { c.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    class CreateDocument(mime: String) : ActivityResultContracts.CreateDocument(mime) {
        override fun createIntent(context: Context, input: String): Intent =
            preferStandard(context, super.createIntent(context, input))
    }

    /** Save a file whose type is chosen at launch time. Input: (file name, MIME type). */
    class CreateTypedDocument : androidx.activity.result.contract.ActivityResultContract<Pair<String, String>, Uri?>() {
        override fun createIntent(context: Context, input: Pair<String, String>): Intent =
            preferStandard(context, Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(input.second).putExtra(Intent.EXTRA_TITLE, input.first))
        override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
            if (resultCode == android.app.Activity.RESULT_OK) intent?.data else null
    }

    /**
     * Pick a file to read once (import a PDF, restore a backup). Uses "get content", for which
     * Android's Files picker also lists other apps in its sidebar — file managers, OneDrive,
     * Google Drive, Photos… — not only storage locations. Input: the MIME type, e.g.
     * "application/pdf", or any type.
     */
    class GetFile : ActivityResultContracts.GetContent() {
        override fun createIntent(context: Context, input: String): Intent =
            preferStandard(context, super.createIntent(context, input)
                .addCategory(Intent.CATEGORY_OPENABLE) // only files that can be read as a stream
                .putExtra(Intent.EXTRA_LOCAL_ONLY, false)) // cloud files are fine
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
