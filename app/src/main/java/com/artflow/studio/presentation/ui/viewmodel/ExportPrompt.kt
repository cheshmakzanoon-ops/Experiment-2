package com.artflow.studio.presentation.ui.viewmodel

import android.net.Uri
import com.artflow.studio.core.export.ExportResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.util.UUID

/** One system interaction. Only the ViewModel retaining this exact export can consume its answer. */
internal sealed class ExportPrompt<T>(
    val result: ExportResult,
) {
    class Document(
        result: ExportResult,
    ) : ExportPrompt<Uri?>(result)

    class Gallery(
        result: ExportResult,
        val needsPermission: Boolean,
    ) : ExportPrompt<Boolean>(result)

    // Keep the same registration across activity recreation. A retry or a new process gets a new key.
    val id: String = UUID.randomUUID().toString()
    private val response = CompletableDeferred<T>()
    private var launched = false

    /** Called on Main, including when a recreated activity reattaches to an already launched picker. */
    fun launchOnce(launch: () -> Unit) {
        if (launched || response.isCompleted) return
        launched = true
        guarded(launch)
    }

    fun respond(read: () -> T) {
        if (!response.isCompleted) guarded { response.complete(read()) }
    }

    fun cancel() = response.cancel()

    suspend fun await(): T = response.await()

    private fun guarded(action: () -> Unit) {
        runCatching(action).onFailure { failure ->
            response.completeExceptionally(failure)
            if (failure is CancellationException || failure !is Exception) throw failure
        }
    }
}
