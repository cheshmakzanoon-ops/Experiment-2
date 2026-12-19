package com.artflow.studio.domain.repository

import com.artflow.studio.domain.model.Project
import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * Repository interface for Project operations
 * Defines the contract for project data access
 */
interface ProjectRepository {
    /** Result of importing an `.artflow` package, including referenced assets missing on this device. */
    data class ImportedPackage(
        val projectId: Long,
        val missingFonts: List<String> = emptyList(),
        val missingGrains: List<String> = emptyList(),
    )

    /**
     * Get all projects ordered by modification date
     */
    fun getAllProjects(): Flow<List<Project>>

    /**
     * Get a specific project by ID
     */
    suspend fun getProjectById(projectId: Long): Project?

    /**
     * Get favorite projects only
     */
    fun getFavoriteProjects(): Flow<List<Project>>

    /**
     * Search projects by name
     */
    fun searchProjects(query: String): Flow<List<Project>>

    /**
     * Insert or update a project
     * Returns the project ID
     */
    suspend fun saveProject(project: Project): Long

    /** Copies the saved artwork and recovery snapshot before exposing the new gallery entry. */
    suspend fun duplicateProject(projectId: Long): Long

    /** Publishes the autosave as a separate saved artwork. The original remains protected until verified. */
    suspend fun copyRecovery(projectId: Long): Long

    /** Adds the artwork in an `.artflow` package to the gallery and returns its new id. */
    suspend fun importPackage(bytes: ByteArray): Long = error("Importing artworks is not supported here")

    /** Streams the artwork in an `.artflow` file on disk into the gallery and reports missing dependencies. */
    suspend fun importPackageFile(file: File): ImportedPackage = error("Importing artworks is not supported here")

    /**
     * Update an existing project
     */
    suspend fun updateProject(project: Project)

    /** Changes only the name and modification time, without replaying a stale gallery snapshot. */
    suspend fun renameProject(
        projectId: Long,
        name: String,
        modifiedAt: Long,
    )

    /**
     * Publishes saved image metadata while preserving the current name, favorite, stack and identity.
     * Returns the actual updated row; an artwork deleted while the editor was open is not recreated.
     */
    suspend fun updateSavedArtwork(project: Project): Project

    /**
     * Delete a project
     */
    suspend fun deleteProject(project: Project)

    /**
     * Delete a project by ID
     */
    suspend fun deleteProjectById(projectId: Long)

    /**
     * Toggle favorite status for a project
     */
    suspend fun toggleFavorite(
        projectId: Long,
        isFavorite: Boolean,
    )

    /** Moves artworks into the gallery stack [stack], or back to the main gallery for null. */
    suspend fun setStack(
        projectIds: List<Long>,
        stack: String?,
    )

    /** Renames the stack [from], merging it into [to] if there is one by that name, or dissolves it when [to] is null. */
    suspend fun renameStack(
        from: String,
        to: String?,
    )

    /**
     * Get total count of projects
     */
    fun getProjectCount(): Flow<Int>
}
