package dev.bicycle.app.state

import org.junit.Assert.assertEquals
import org.junit.Test

class DeleteModelResultTest {
    @Test
    fun successMapsToDeleted() {
        assertEquals(DeleteModelMessage.Deleted, DeleteModelResult(ok = true).messageKind())
    }

    @Test
    fun mapsKnownFailureCodesToActionableMessages() {
        assertEquals(
            DeleteModelMessage.Active,
            DeleteModelResult(ok = false, code = "model_active").messageKind(),
        )
        assertEquals(
            DeleteModelMessage.Syncing,
            DeleteModelResult(ok = false, code = "model_syncing").messageKind(),
        )
        assertEquals(
            DeleteModelMessage.NoStore,
            DeleteModelResult(ok = false, code = "no_store").messageKind(),
        )
        assertEquals(
            DeleteModelMessage.NotRunning,
            DeleteModelResult(ok = false, code = "not_running").messageKind(),
        )
        assertEquals(
            DeleteModelMessage.InvalidId,
            DeleteModelResult(ok = false, code = "invalid_id").messageKind(),
        )
    }

    @Test
    fun fallsBackToRustMessageOrGenericText() {
        val ioError = DeleteModelResult(ok = false, code = "io_error", message = "denied")
        assertEquals(DeleteModelMessage.IoError, ioError.messageKind())
        assertEquals("denied", ioError.message)

        val internal = DeleteModelResult(ok = false, code = "internal", message = "something broke")
        assertEquals(DeleteModelMessage.Raw, internal.messageKind())
        assertEquals("something broke", internal.message)

        assertEquals(DeleteModelMessage.Failed, DeleteModelResult(ok = false).messageKind())
    }
}
