package dev.bicycle.app.permissions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionActionsTest {
    @Test
    fun startPlanRequestsStorageBeforeNotification() {
        assertEquals(
            listOf(AppPermission.Storage, AppPermission.Notification),
            PermissionActions.missingStartPermissions(hasStorage = false, hasNotifications = false),
        )
        assertEquals(
            listOf(AppPermission.Storage),
            PermissionActions.missingStartPermissions(hasStorage = false, hasNotifications = true),
        )
        assertEquals(
            listOf(AppPermission.Notification),
            PermissionActions.missingStartPermissions(hasStorage = true, hasNotifications = false),
        )
        assertTrue(
            PermissionActions.missingStartPermissions(hasStorage = true, hasNotifications = true)
                .isEmpty(),
        )
    }

    @Test
    fun storageDenialBlocksServiceStartButNotificationDenialDoesNot() {
        assertTrue(PermissionActions.blocksServiceStart(AppPermission.Storage))
        assertFalse(PermissionActions.blocksServiceStart(AppPermission.Notification))
    }

    @Test
    fun permanentlyDeniedNotificationIsSkippedButStorageStillRequested() {
        assertEquals(
            listOf(AppPermission.Storage),
            PermissionActions.requestableStartPermissions(
                missing = listOf(AppPermission.Storage, AppPermission.Notification),
                notificationPermanentlyDenied = true,
            ),
        )
        assertTrue(
            PermissionActions.requestableStartPermissions(
                missing = listOf(AppPermission.Notification),
                notificationPermanentlyDenied = true,
            ).isEmpty(),
        )
        assertEquals(
            listOf(AppPermission.Notification),
            PermissionActions.requestableStartPermissions(
                missing = listOf(AppPermission.Notification),
                notificationPermanentlyDenied = false,
            ),
        )
    }
}
