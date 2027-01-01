package com.omgodse.notally.activities

import android.app.Application
import android.content.Intent
import com.omgodse.notally.miscellaneous.Constants
import com.omgodse.notally.room.NotallyDatabase
import com.omgodse.notally.viewmodels.NotallyModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Widgets and reminders deliver their note to an editor that is already at the top. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28, 37])
class ReopenedEditorTest {
    @Before fun setUp() { Dispatchers.setMain(StandardTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun sameNoteStaysInThisEditorAndOtherNotesOpenTheirOwn() = runTest {
        val app = RuntimeEnvironment.getApplication()
        NotallyDatabase.getDatabase(app).clearAllTables()
        val seed = NotallyModel(app)
        seed.setState(0)
        seed.title = "Existing note"
        val id = seed.saveNote()

        fun open(noteId: Long) = Intent(app, TakeNote::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(Constants.SelectedBaseNote, noteId)
        val controller = Robolectric.buildActivity(TakeNote::class.java, open(id)).create().start().resume()
        val activity = controller.get()
        ReflectionHelpers.getField<Job>(activity, "initialization").join()
        testScheduler.runCurrent()

        controller.newIntent(open(id))
        testScheduler.runCurrent()
        assertNull(shadowOf(activity).nextStartedActivity)

        controller.newIntent(open(id + 1))
        testScheduler.runCurrent()
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(id + 1, started.getLongExtra(Constants.SelectedBaseNote, 0))
        assertEquals(0, started.flags)
        assertEquals(id, activity.model.id)
        controller.pause().stop().destroy()
    }
}
