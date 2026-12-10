package com.lagradost.desktop.ui.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.FluentTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ProfilesIoTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var tempDir: File
    private var prevDataDir: File? = null

    @Before
    fun setUp() {
        prevDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        tempDir = File.createTempFile("profiles-io", "").also { it.delete(); it.mkdirs() }
        AndroidRuntime.init(tempDir)
    }

    @After
    fun tearDown() {
        onMyPicturesReadForTest = null
        prevDataDir?.let { AndroidRuntime.init(it) }
        tempDir.deleteRecursively()
    }

    @Test
    fun myPicturesTabListsAvatarsOffComposeUiThread() {
        val avatarsDir = File(tempDir, "avatars").also { it.mkdirs() }
        File(avatarsDir, "hero.png").writeBytes(byteArrayOf(1, 2, 3))

        val uiThreadName = Thread.currentThread().name
        val uiThreadReads = AtomicInteger(0)
        val readDone = CountDownLatch(1)

        onMyPicturesReadForTest = {
            if (Thread.currentThread().name == uiThreadName) {
                uiThreadReads.incrementAndGet()
            }
            readDone.countDown()
        }

        val account = DataStoreHelper.Account(keyIndex = 0, name = "Tester", customImage = null, defaultImageIndex = 0)
        val draft = ProfileDraft(account)

        compose.setContent {
            FluentTheme {
                Box(Modifier.width(692.dp).height(480.dp)) {
                    ProfileEditorBody(account, draft, initialCategory = "📁 My Pictures")
                }
            }
        }
        compose.waitForIdle()

        assertTrue("Expected myPictures() to run asynchronously", readDone.await(3, TimeUnit.SECONDS))
        assertEquals("myPictures() must not execute on the Compose UI thread", 0, uiThreadReads.get())
    }

    @Test
    fun profilePictureCopyCleanupAndDeleteManageOnlyTargetProfileFiles() {
        val source = File(tempDir, "picked.png").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        val otherProfilePic = File(File(tempDir, "files").also { it.mkdirs() }, "profile-2-100.png").apply { writeBytes(byteArrayOf(1)) }

        val firstCopyPath = copyProfilePicture(keyIndex = 1, file = source, keep = null)
        val firstCopy = File(firstCopyPath)
        assertTrue(firstCopy.isFile)
        assertTrue(firstCopy.name.startsWith("profile-1-"))

        Thread.sleep(5)
        val secondCopyPath = copyProfilePicture(keyIndex = 1, file = source, keep = firstCopyPath)
        val secondCopy = File(secondCopyPath)
        assertTrue(secondCopy.isFile)
        assertTrue("Kept saved picture must remain until Save", firstCopy.isFile)

        // Saving with secondCopyPath removes firstCopy but keeps secondCopy and otherProfilePic
        removeOldProfilePictures(keyIndex = 1, inUse = secondCopyPath)
        assertFalse(firstCopy.exists())
        assertTrue(secondCopy.isFile)
        assertTrue(otherProfilePic.isFile)

        // Deleting profile 1 removes secondCopy but leaves profile 2 intact
        deleteProfilePictures(keyIndex = 1)
        assertFalse(secondCopy.exists())
        assertTrue(otherProfilePic.isFile)
    }

    @Test
    fun copyToMyPicturesCopiesValidImagesAndSkipsDuplicatesAndNonImages() {
        val valid = File(tempDir, "avatar.jpg").apply { writeBytes(byteArrayOf(1, 2)) }
        val ignored = File(tempDir, "notes.txt").apply { writeText("not an image") }

        assertEquals(1, copyToMyPictures(listOf(valid, ignored)))
        assertEquals("Duplicate file name should not be copied again", 0, copyToMyPictures(listOf(valid)))
        assertEquals(listOf("avatar.jpg"), myPictures().map { it.name })
    }
}
