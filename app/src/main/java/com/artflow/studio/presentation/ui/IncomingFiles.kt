package com.artflow.studio.presentation.ui

import android.content.Intent
import android.net.Uri
import android.os.BadParcelableException
import android.os.Parcelable
import androidx.core.content.IntentCompat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate

/**
 * Files other apps hand to ArtFlow (Open with, Edit with, Share to). The activity queues them here and the
 * gallery imports them one by one, so a file that arrives while an artwork is open waits until it is closed.
 */
object IncomingFiles {
    // The gallery deliberately stops receiving while an artwork is open. External callers can
    // keep sending intents during that time, so pending work must have a fixed upper bound.
    internal const val MAX_PENDING_FILES = 32
    private val queue = IncomingFileQueue()
    val files: Flow<Uri> = queue.files

    /** Accepted files remain in FIFO order; callers must tell the artist about rejected files. */
    data class Receipt(
        val accepted: Int,
        val rejected: Int,
    )

    fun offer(intent: Intent?): Receipt = queue.offer(intent)

    internal fun uris(intent: Intent?): List<Uri> {
        intent ?: return emptyList()
        return try {
            when (intent.action) {
                Intent.ACTION_VIEW, Intent.ACTION_EDIT -> listOfNotNull(intent.data)
                Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
                Intent.ACTION_SEND_MULTIPLE ->
                    // IntentCompat does not check individual list elements on Android 13 and below.
                    IntentCompat
                        .getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Parcelable::class.java)
                        .orEmpty()
                        .filterIsInstance<Uri>()
                else -> emptyList()
            }
        } catch (_: BadParcelableException) {
            // Malformed external extras must not crash an open artwork or disturb queued files.
            emptyList()
        }
    }
}

/** Bounded, non-dropping intake shared by the activity and the gallery's suspending collector. */
internal class IncomingFileQueue(
    private val capacity: Int = IncomingFiles.MAX_PENDING_FILES,
) {
    init {
        require(capacity in 1..IncomingFiles.MAX_PENDING_FILES)
    }

    // A channel can transfer ownership to a suspended receiver that is then cancelled before
    // dispatch. Keep the URI queued until an active gallery collector actually runs.
    private val pending = MutableStateFlow<List<Uri>>(emptyList())
    val files: Flow<Uri> =
        flow {
            while (true) {
                val batch = pending.first { it.isNotEmpty() }
                currentCoroutineContext().ensureActive()
                if (pending.compareAndSet(batch, batch.drop(1))) emit(batch.first())
            }
        }

    fun offer(intent: Intent?): IncomingFiles.Receipt = offer(IncomingFiles.uris(intent))

    fun offer(uris: List<Uri>): IncomingFiles.Receipt {
        val before = pending.getAndUpdate { queued -> queued + uris.take(capacity - queued.size) }
        val accepted = minOf(uris.size, capacity - before.size)
        return IncomingFiles.Receipt(accepted = accepted, rejected = uris.size - accepted)
    }
}
