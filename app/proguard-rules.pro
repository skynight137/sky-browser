# Add project specific ProGuard rules here.

# Keep Room entity and DAO implementations
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**
-keep class com.sky.browser.data.model.** { *; }
-keep class com.sky.browser.browser.** { *; }

# WebKit / JavaScript Interfaces
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Preserve Line Numbers for Crash Reports
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile


# ML Kit unbundled OCR (play-services-mlkit-text-recognition): AGP 9 R8
# full mode strips the Firebase ComponentRegistrar classes ML Kit loads
# by reflection, so TextRecognition.getClient() NPEs in release builds
# (Xi host dev-86) while debug works. Keep ML Kit + GMS internal ML Kit
# pipeline + registrars.
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_text.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_common.** { *; }
-keep class * implements com.google.firebase.components.ComponentRegistrar { void <init>(); }
-dontwarn com.google.mlkit.**
