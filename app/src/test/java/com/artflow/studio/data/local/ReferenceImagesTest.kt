package com.artflow.studio.data.local

import android.content.ContentResolver
import android.content.Context
import android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
import android.content.SharedPreferences
import android.net.Uri
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.isNull
import org.mockito.MockedStatic
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.mockito.stubbing.Answer

class ReferenceImagesTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val context = mock(Context::class.java)
    private val resolver = mock(ContentResolver::class.java)
    private val first = document("content://documents/art/first")
    private val second = document("content://documents/art/second")
    private val saved = mutableMapOf<String, String>()
    private lateinit var parsing: MockedStatic<Uri>

    @Before
    fun setUp() {
        val preferences = mock(SharedPreferences::class.java)
        val editor = mock(SharedPreferences.Editor::class.java)
        `when`(context.applicationContext).thenReturn(context)
        `when`(context.contentResolver).thenReturn(resolver)
        `when`(context.filesDir).thenReturn(temporary.root)
        `when`(context.getSharedPreferences("reference_images", Context.MODE_PRIVATE)).thenReturn(preferences)
        `when`(preferences.all).thenAnswer { saved.toMap() }
        `when`(preferences.getString(anyString(), isNull())).thenAnswer { saved[it.getArgument<String>(0)] }
        `when`(preferences.edit()).thenReturn(editor)
        `when`(editor.remove(anyString())).thenAnswer {
            saved.remove(it.getArgument<String>(0))
            editor
        }
        `when`(editor.putString(anyString(), anyString())).thenAnswer {
            saved[it.getArgument<String>(0)] = it.getArgument<String>(1)
            editor
        }
        parsing =
            mockStatic(
                Uri::class.java,
                Answer { call ->
                    check(call.method.name == "parse")
                    listOf(first, second).single { it.toString() == call.getArgument<String>(0) }
                },
            )
    }

    @After
    fun tearDown() = parsing.close()

    @Test
    fun replacingOneReferenceKeepsTheSharedGrantUntilTheOtherArtworkIsDeleted() {
        saved["project.1"] = first.toString()
        saved["project.2"] = first.toString()
        ReferenceImages.set(context, 1, second)
        verify(resolver).takePersistableUriPermission(second, FLAG_GRANT_READ_URI_PERMISSION)
        verify(resolver, never()).releasePersistableUriPermission(first, FLAG_GRANT_READ_URI_PERMISSION)
        assertEquals(first.toString(), ReferenceImages.get(context, 2))

        ProjectStorage(context).deleteProjectFiles(2)
        assertNull(ReferenceImages.get(context, 2))
        assertEquals(second.toString(), ReferenceImages.get(context, 1))
        verify(resolver).releasePersistableUriPermission(first, FLAG_GRANT_READ_URI_PERMISSION)
        verify(resolver, never()).releasePersistableUriPermission(second, FLAG_GRANT_READ_URI_PERMISSION)
    }

    @Test
    fun reselectingRestoresAccessAndOnlyReplacingReleasesTheOldImage() {
        saved["project.1"] = first.toString()
        ReferenceImages.set(context, 1, first)
        verify(resolver).takePersistableUriPermission(first, FLAG_GRANT_READ_URI_PERMISSION)
        verify(resolver, never()).releasePersistableUriPermission(first, FLAG_GRANT_READ_URI_PERMISSION)
        ReferenceImages.set(context, 1, second)
        verify(resolver).releasePersistableUriPermission(first, FLAG_GRANT_READ_URI_PERMISSION)
        assertEquals(second.toString(), ReferenceImages.get(context, 1))
    }

    @Test
    fun deletingRestoredProjectsKeepsSharedLinksUntilTheFinalDeletionEvenIfTheDocumentIsGone() {
        saved["project.1"] = first.toString()
        saved["project.2"] = first.toString()
        val storage = ProjectStorage(context)
        storage.deleteProjectFiles(1)
        assertNull(ReferenceImages.get(context, 1))
        assertEquals(first.toString(), ReferenceImages.get(context, 2))
        verify(resolver, never()).releasePersistableUriPermission(first, FLAG_GRANT_READ_URI_PERMISSION)

        doThrow(IllegalArgumentException()).`when`(resolver).releasePersistableUriPermission(first, FLAG_GRANT_READ_URI_PERMISSION)
        storage.deleteProjectFiles(2)
        assertNull(ReferenceImages.get(context, 2))
        verify(resolver).releasePersistableUriPermission(first, FLAG_GRANT_READ_URI_PERMISSION)
    }

    @Test
    fun temporaryOrRevokedAccessDoesNotBlockSelectionOrFileDeletion() {
        doThrow(SecurityException()).`when`(resolver).takePersistableUriPermission(first, FLAG_GRANT_READ_URI_PERMISSION)
        doThrow(SecurityException()).`when`(resolver).releasePersistableUriPermission(first, FLAG_GRANT_READ_URI_PERMISSION)
        ReferenceImages.set(context, 1, first)
        assertEquals(first.toString(), ReferenceImages.get(context, 1))
        val storage = ProjectStorage(context)
        val directory = storage.projectDir(1)
        storage.deleteProjectFiles(1)
        assertFalse(directory.exists())
        assertNull(ReferenceImages.get(context, 1))
        storage.deleteProjectFiles(1)
        verify(resolver).releasePersistableUriPermission(first, FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun document(address: String): Uri = mock(Uri::class.java).also { `when`(it.toString()).thenReturn(address) }
}
