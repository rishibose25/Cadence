# R8 / ProGuard rules for Cadence (UniFFI / JNA / Kotlinx Serialization / Media3 / Retrofit / OkHttp / Room)

-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Strip verbose/debug Android logs in release builds while preserving crash diagnostics ring buffer
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

# JNA & UniFFI native bindings
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.Structure {
    public *;
}
-keepclassmembers class * implements com.sun.jna.Library {
    public *;
}
-keep class uniffi.** { *; }
-keepclassmembers class uniffi.** { *; }
-dontwarn java.awt.**
-dontwarn com.sun.jna.**

# Kotlinx Serialization (Contracts, Navigation routes, Backup, Security, Diagnostics, Updater, Scrobble)
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.example.data.contract.**$$serializer { *; }
-keep,includedescriptorclasses class com.example.data.local.**$$serializer { *; }
-keep,includedescriptorclasses class com.example.data.local.db.**$$serializer { *; }
-keep,includedescriptorclasses class com.example.ui.navigation.**$$serializer { *; }
-keep,includedescriptorclasses class com.example.security.**$$serializer { *; }
-keep,includedescriptorclasses class com.example.diagnostics.**$$serializer { *; }
-keep,includedescriptorclasses class com.example.updater.**$$serializer { *; }
-keep,includedescriptorclasses class com.example.scrobble.**$$serializer { *; }
-keepclassmembers class com.example.** {
    *** Companion;
}
-keepclasseswithmembers class com.example.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Retrofit & OkHttp
-keepattributes RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations
-keepclassmembers,allowshrinking,allowobfuscation interface * {
    @retrofit2.http.* <methods>;
}
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn retrofit2.**

# Media3 / ExoPlayer / Android Auto
-keep class androidx.media3.exoplayer.** { *; }
-keep class androidx.media3.session.** { *; }
-keep class androidx.media3.datasource.okhttp.** { *; }
-keep class com.example.playback.CadencePlaybackService { *; }
-keep class com.example.widget.CadenceWidgetProvider { *; }

# Room Database
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-dontwarn androidx.room.paging.**
