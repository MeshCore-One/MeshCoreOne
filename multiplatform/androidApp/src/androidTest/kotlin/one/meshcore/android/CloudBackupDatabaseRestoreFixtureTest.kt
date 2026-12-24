package one.meshcore.android

import android.content.pm.ApplicationInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CloudBackupDatabaseRestoreFixtureTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun debugPackageDisablesSystemBackupWithoutABackupAgent() {
        val target = instrumentation.targetContext
        assertEquals(DEBUG_PACKAGE, target.packageName)
        assertSystemBackupDisabled(target.applicationInfo)
    }

    private fun assertSystemBackupDisabled(info: ApplicationInfo) {
        assertFalse(info.flags and ApplicationInfo.FLAG_ALLOW_BACKUP != 0)
        assertNull(info.backupAgentName)
    }

    private companion object {
        const val DEBUG_PACKAGE = "one.meshcore.app.debug"
    }
}
