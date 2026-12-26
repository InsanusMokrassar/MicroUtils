package dev.inmo.micro_utils.repos

import android.content.Context
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.rules.ExternalResource
import java.util.UUID

/** Isolates each test from preference data and cached stores created by earlier tests. */
class AndroidPreferencesRule : ExternalResource() {
    /** Application that owns the private preferences. */
    val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    /** The store factory caches by name, so each cache mode needs its own file. */
    val name = "prefs-${UUID.randomUUID()}"

    /** Flush pending edits and remove the test file where the Android version supports it. */
    override fun after() {
        context.getSharedPreferences(
            name,
            Context.MODE_PRIVATE
        ).edit().clear().commit()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.deleteSharedPreferences(name)
        }
    }
}
