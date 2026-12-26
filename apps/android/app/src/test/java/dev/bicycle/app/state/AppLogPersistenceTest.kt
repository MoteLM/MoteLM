package dev.bicycle.app.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLogPersistenceTest {
    @Test
    fun encodesAndDecodesAllLevels() {
        val entries = listOf(
            AppLog.Entry(1L, 1_000L, AppLog.Level.INFO, "worker", "已启动"),
            AppLog.Entry(2L, 2_000L, AppLog.Level.WARN, "模型", "已暂停"),
            AppLog.Entry(3L, 3_000L, AppLog.Level.ERROR, "存储", "迁移失败"),
        )

        val decoded = AppLog.decodeEntries(AppLog.encodeEntries(entries))

        assertEquals(entries, decoded)
    }

    @Test
    fun malformedPersistedLogReturnsEmpty() {
        assertTrue(AppLog.decodeEntries("not-json").isEmpty())
        assertTrue(AppLog.decodeEntries("{}").isEmpty())
        assertTrue(AppLog.decodeEntries("[]").isEmpty())
    }
}
