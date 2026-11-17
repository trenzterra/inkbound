package com.onyxnotes.cloud

import android.content.Context

/**
 * The IDs from your own app registrations with Google and Microsoft (see README → "Automatic
 * backup to Google Drive and OneDrive"). Entered once in the app; no rebuild needed.
 */
object CloudSetup {
    private fun p(c: Context) = c.getSharedPreferences("cloud_setup", Context.MODE_PRIVATE)

    fun oneDriveClientId(c: Context) = p(c).getString("onedrive_client_id", null)
    fun googleClientId(c: Context) = p(c).getString("google_client_id", null)
    fun googleClientSecret(c: Context) = p(c).getString("google_client_secret", null)

    fun setOneDrive(c: Context, clientId: String) = p(c).edit().putString("onedrive_client_id", clientId.trim()).apply()
    fun setGoogle(c: Context, clientId: String, secret: String) =
        p(c).edit().putString("google_client_id", clientId.trim()).putString("google_client_secret", secret.trim()).apply()

    fun accounts(c: Context): List<CloudAccount> = listOf(GoogleDriveAccount(c), OneDriveAccount(c))
}
