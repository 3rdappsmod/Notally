package com.omgodse.notally

import android.app.Application
import android.os.Looper
import com.omgodse.notally.miscellaneous.IO
import com.omgodse.notally.room.Attachment
import com.omgodse.notally.room.Audio
import com.omgodse.notally.room.BaseNote
import com.omgodse.notally.room.Color
import com.omgodse.notally.room.Folder
import com.omgodse.notally.room.Image
import com.omgodse.notally.room.NotallyDatabase
import com.omgodse.notally.room.Type
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = AttachmentDeleteServiceTest.TestApplication::class, sdk = [28, 37])
class AttachmentDeleteServiceTest {
    class TestApplication : Application() {
        override fun getExternalMediaDirs(): Array<File> = arrayOf(cacheDir)
    }

    @Test
    fun filesStillUsedByAnotherNoteAreKept() {
        val app = RuntimeEnvironment.getApplication()
        val dao = NotallyDatabase.getDatabase(app).apply { clearAllTables() }.getBaseNoteDao()
        val sharedImage = Image("shared.png", "image/png")
        val sharedAudio = Audio("shared.m4a", 1000, 1)
        // The copy of this note has just been deleted; the original keeps its attachments.
        runBlocking {
            dao.insert(BaseNote(0, Type.NOTE, Folder.NOTES, Color.DEFAULT, "original", false, 1, emptyList(), "",
                emptyList(), emptyList(), listOf(sharedImage), listOf(sharedAudio), null))
        }
        val images = requireNotNull(IO.getExternalImagesDirectory(app))
        val audios = requireNotNull(IO.getExternalAudioDirectory(app))
        val kept = listOf(File(images, sharedImage.name), File(audios, sharedAudio.name))
        val unused = listOf(File(images, "unused.png"), File(audios, "unused.m4a"))
        (kept + unused).forEach { file -> file.writeText("content") }

        AttachmentDeleteService.start(app, arrayListOf<Attachment>(sharedImage, sharedAudio,
            Image("unused.png", "image/png"), Audio("unused.m4a", 1000, 1)))
        val intent = shadowOf(app).nextStartedService
        val controller = Robolectric.buildService(AttachmentDeleteService::class.java, intent).create().startCommand(0, 1)
        val deadline = System.currentTimeMillis() + 10_000
        while (!shadowOf(controller.get()).isStoppedBySelf && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        assertTrue(kept.all { file -> file.exists() })
        assertTrue(unused.none { file -> file.exists() })
        controller.destroy()
    }
}
