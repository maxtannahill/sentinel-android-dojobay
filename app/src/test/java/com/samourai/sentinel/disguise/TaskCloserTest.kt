package com.samourai.sentinel.disguise

import android.app.Activity
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Closing Sentinel must take the whole task, not just the screen the call
 * is made from.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TaskCloserTest {

    private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    @Test
    fun `it asks the system to remove the app's tasks and finishes the screen`() {
        val activity = activity()
        val seen = mutableListOf<Context>()
        TaskCloser.closeWholeTask(activity) { seen += it }
        assertEquals(1, seen.size)
        assertSame(activity, seen[0])
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `the screen still finishes when removing the tasks throws`() {
        val activity = activity()
        TaskCloser.closeWholeTask(activity) { throw SecurityException("denied") }
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `the default remover runs without error`() {
        val activity = activity()
        TaskCloser.removeAppTasks(ApplicationProvider.getApplicationContext<Application>())
        assertFalse(activity.isFinishing)
        TaskCloser.closeWholeTask(activity)
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `the closer takes the task through AppTask and finishes the affinity`() {
        // The source must take the task through AppTask as well as finishing the screen.
        val source = listOf(
            java.io.File("app/src/main/java/com/samourai/sentinel/disguise/TaskCloser.kt"),
            java.io.File("src/main/java/com/samourai/sentinel/disguise/TaskCloser.kt"),
        ).first { it.isFile }.readText()
        assertTrue(Regex("""appTasks""").containsMatchIn(source))
        assertTrue(Regex("""finishAffinity\s*\(""").containsMatchIn(source))
    }
}
