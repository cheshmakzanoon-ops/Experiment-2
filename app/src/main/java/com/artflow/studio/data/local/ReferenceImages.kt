package com.artflow.studio.data.local

import android.content.Context
import android.content.Intent
import android.net.Uri

/** One saved document URI per artwork. Android grants read access to the application as a whole. */
object ReferenceImages {
    private const val PREFERENCES = "reference_images"
    private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION

    fun get(
        context: Context,
        projectId: Long,
    ): String? = preferences(context).getString(key(projectId), null)

    // Serialize acquisition, preference changes and release with background gallery deletions.
    // Otherwise another artwork could take the grant between our last-use check and release.
    @Synchronized
    fun set(
        context: Context,
        projectId: Long,
        uri: Uri?,
    ) {
        val references = preferences(context)
        val name = key(projectId)
        val previous = references.getString(name, null)
        val replacement = uri?.toString()
        if (uri != null) {
            // Re-selecting the same document can restore access after a backup or revocation.
            updateGrant { context.contentResolver.takePersistableUriPermission(uri, READ) }
        }
        if (previous == replacement) return
        val editor = references.edit()
        if (replacement == null) editor.remove(name) else editor.putString(name, replacement)
        editor.apply()
        if (previous != null && previous !in references.all.values) {
            updateGrant { context.contentResolver.releasePersistableUriPermission(Uri.parse(previous), READ) }
        }
    }

    private inline fun updateGrant(action: () -> Unit) {
        try {
            action()
        } catch (_: SecurityException) {
            // A provider can grant temporary access only, or the user may already have revoked it.
        } catch (_: IllegalArgumentException) {
            // Android may no longer recognise a document identifier restored on a different device.
        }
    }

    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private fun key(projectId: Long) = "project.$projectId"
}
