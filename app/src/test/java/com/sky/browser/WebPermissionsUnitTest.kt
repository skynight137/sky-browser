package com.sky.browser

import android.Manifest
import android.webkit.PermissionRequest
import com.sky.browser.browser.WebPermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebPermissionsUnitTest {

    @Test
    fun cameraAndMicMapToAndroidPermissions() {
        assertEquals(
            listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
            WebPermissions.androidPermissionsFor(
                arrayOf(
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE,
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE
                )
            )
        )
    }

    @Test
    fun protectedMediaAndMidiNeedNoAndroidPermission() {
        assertTrue(
            WebPermissions.androidPermissionsFor(
                arrayOf(
                    PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID,
                    PermissionRequest.RESOURCE_MIDI_SYSEX
                )
            ).isEmpty()
        )
    }

    @Test
    fun grantableIsOnlyCoveredSubset() {
        val resources = arrayOf(
            PermissionRequest.RESOURCE_VIDEO_CAPTURE,
            PermissionRequest.RESOURCE_AUDIO_CAPTURE,
            PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
        )
        assertEquals(
            listOf(
                PermissionRequest.RESOURCE_VIDEO_CAPTURE,
                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
            ),
            WebPermissions.grantableResources(resources, setOf(Manifest.permission.CAMERA)).toList()
        )
        // No Android permission held: hardware resources are not grantable.
        assertEquals(
            listOf(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID),
            WebPermissions.grantableResources(resources, emptySet()).toList()
        )
    }

    @Test
    fun locationGrantedByEitherPrecision() {
        assertTrue(WebPermissions.locationGranted(setOf(Manifest.permission.ACCESS_COARSE_LOCATION)))
        assertTrue(WebPermissions.locationGranted(setOf(Manifest.permission.ACCESS_FINE_LOCATION)))
        assertFalse(WebPermissions.locationGranted(emptySet()))
        assertFalse(WebPermissions.locationGranted(setOf(Manifest.permission.CAMERA)))
    }
}
