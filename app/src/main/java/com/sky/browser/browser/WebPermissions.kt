package com.sky.browser.browser

import android.Manifest
import android.webkit.PermissionRequest

/**
 * Mapping between WebView [PermissionRequest] resources and the Android
 * runtime permissions the app itself must hold before Chromium can honour
 * a grant. Granting a resource whose Android permission the app does not
 * hold is silently useless: the site dialog says Allow, then
 * getUserMedia fails because the app has no camera/mic permission.
 */
object WebPermissions {

    /** Android runtime permission required for a WebView resource, or null. */
    fun androidPermissionFor(resource: String): String? = when (resource) {
        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Manifest.permission.CAMERA
        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Manifest.permission.RECORD_AUDIO
        // Protected media ID and MIDI sysex need no Android runtime permission.
        else -> null
    }

    fun labelFor(resource: String): String? = when (resource) {
        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> "Camera"
        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> "Microphone"
        PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> "Protected Media (DRM)"
        PermissionRequest.RESOURCE_MIDI_SYSEX -> "MIDI"
        else -> null
    }

    /** Android permissions that must be requested before granting [resources]. */
    fun androidPermissionsFor(resources: Array<String>): List<String> =
        resources.mapNotNull { androidPermissionFor(it) }.distinct()

    /**
     * Subset of [resources] that may be granted given the set of Android
     * permissions currently granted to the app. Resources with no Android
     * permission requirement are always grantable.
     */
    fun grantableResources(resources: Array<String>, grantedAndroidPermissions: Set<String>): Array<String> =
        resources.filter { resource ->
            val needed = androidPermissionFor(resource)
            needed == null || needed in grantedAndroidPermissions
        }.toTypedArray()

    /** Location permissions requested for a geolocation prompt. */
    val locationPermissions: List<String> = listOf(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION
    )

    /** Geolocation may proceed when either precise or approximate is granted. */
    fun locationGranted(grantedAndroidPermissions: Set<String>): Boolean =
        locationPermissions.any { it in grantedAndroidPermissions }
}
