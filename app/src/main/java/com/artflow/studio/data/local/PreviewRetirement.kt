package com.artflow.studio.data.local

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * A thumbnail and gallery PNG belong to exactly one manifest. Vacate their public names after
 * syncing the new manifest, immediately before its atomic rename. If the process dies between
 * publishing the document and rendering the new previews, Share must never offer the old pixels.
 * Existing open descriptors (for instance an earlier export) keep their original contents.
 */
internal class PreviewRetirement(
    private val manifest: File,
    private val previews: List<File>,
    private val boundary: File,
) {
    fun duringCommit(commit: (retire: () -> Unit) -> Unit) {
        val previous = manifest.lastModified()
        val retired = mutableMapOf<File, File>()
        try {
            commit {
                previews.forEach { preview ->
                    if (preview.exists()) {
                        check(preview.isFile) { "Invalid artwork preview" }
                        val backup = File(preview.parentFile, ".${preview.name}.retired")
                        StorageFileTree.requireUnlinked(backup, boundary)
                        move(preview, backup)
                        retired[preview] = backup
                    }
                }
            }
        } finally {
            // A directory sync error can occur *after* rename. Only restore old images if the
            // original primary still owns these paths. A missing cache is safer than a stale one.
            val unchanged = manifest.lastModified() == previous
            retired.forEach { (original, backup) ->
                if (unchanged) move(backup, original) else backup.delete()
            }
        }
    }

    private fun move(
        from: File,
        to: File,
    ) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
