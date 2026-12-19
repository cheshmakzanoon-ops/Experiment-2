package com.artflow.studio.presentation.ui.screens.gallery

import com.artflow.studio.domain.model.Project
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryLayoutTest {
    private fun project(
        id: Long,
        stack: String? = null,
    ) = Project(id, "Art $id", "", null, 8, 8, 72, 1L, 1L, stack = stack)

    private val projects = listOf(project(1), project(2, "Sketches"), project(3, "Sketches"), project(4, "Comics"))

    @Test fun mainGalleryShowsStacksThenLooseArtworks() {
        val layout = GalleryLayout.of(projects, openStack = null, searching = false)
        assertEquals(listOf("Sketches", "Comics"), layout.stacks.map { it.first })
        val sketches = layout.stacks.first().second
        assertEquals(listOf(2L, 3L), sketches.map { it.id })
        assertEquals(listOf(1L), layout.projects.map { it.id })
    }

    @Test fun openStackAndSearchShowArtworksOnly() {
        assertEquals(listOf(2L, 3L), GalleryLayout.of(projects, "Sketches", searching = false).projects.map { it.id })
        val search = GalleryLayout.of(projects, null, searching = true)
        assertEquals(4, search.projects.size)
        assertEquals(0, search.stacks.size)
    }

    @Test fun hiddenSelectionsNeverBecomeBatchActionTargets() {
        val stale = setOf(1L, 2L, 4L, 99L)
        assertEquals(listOf(1L), GalleryLayout.of(projects, null, searching = false).selected(stale).map(Project::id))
        assertEquals(listOf(2L), GalleryLayout.of(projects, "Sketches", searching = false).selected(stale).map(Project::id))
        val hits = GalleryLayout.of(projects.takeLast(2), "Sketches", searching = true)
        assertEquals(listOf(4L), hits.selected(stale).map(Project::id))
        assertEquals(emptyList<Project>(), hits.selected(null))
    }

    @Test fun onlyThePendingPickerCanHandOffAnImportAndOnlyOnce() {
        val request = GalleryPickerRequest()
        assertFalse(request.finish(GalleryPicker.PHOTO))
        assertTrue(request.begin(GalleryPicker.PSD))
        assertFalse(request.begin(GalleryPicker.PSD))
        assertFalse(request.begin(GalleryPicker.PHOTO))
        val restored = GalleryPickerRequest(request.pending)
        assertFalse(restored.finish(GalleryPicker.PHOTO))
        assertTrue(restored.finish(GalleryPicker.PSD))
        assertFalse(restored.finish(GalleryPicker.PSD))
        assertTrue(restored.begin(GalleryPicker.PHOTO))
    }

    @Test fun newStacksGetTheFirstFreeName() {
        assertEquals("Stack", newStackName(emptyList()))
        assertEquals("Stack 2", newStackName(listOf("Stack")))
        assertEquals("Stack 3", newStackName(listOf("Stack", "Stack 2", "Sketches")))
    }
}
