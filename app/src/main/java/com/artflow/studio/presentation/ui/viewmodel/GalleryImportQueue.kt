package com.artflow.studio.presentation.ui.viewmodel

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/** Committed artwork IDs awaiting an editor. The gallery back-stack entry owns this queue. */
internal class GalleryImportQueue {
    private val ids = MutableStateFlow<List<Long>>(emptyList())

    val hasPending: Boolean get() = ids.value.isNotEmpty()

    fun enqueue(id: Long) {
        ids.update { it + id }
    }

    /** Waiting is cancellable. Only a successful navigation, manual open or deletion removes an ID. */
    suspend fun next(): Long = ids.first { it.isNotEmpty() }.first()

    fun remove(id: Long) {
        ids.update { it - id }
    }
}
