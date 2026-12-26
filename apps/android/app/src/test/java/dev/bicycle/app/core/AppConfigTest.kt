package dev.bicycle.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class AppConfigTest {
    @Test
    fun extractsSharedVolumeRootFromExternalFilesDir() {
        assertEquals(
            File("storage/1A2B-3C4D"),
            AppConfig.rootFromExternalFilesDir(
                File("storage/1A2B-3C4D/Android/data/dev.bicycle.app/files"),
            ),
        )
        assertEquals(
            File("storage/emulated/0"),
            AppConfig.rootFromExternalFilesDir(
                File("storage/emulated/0/Android/data/dev.bicycle.app/files"),
            ),
        )
    }

    @Test
    fun nonExternalPathHasNoVolumeRoot() {
        assertNull(
            AppConfig.rootFromExternalFilesDir(
                File("data/user/0/dev.bicycle.app/files"),
            ),
        )
    }
}
