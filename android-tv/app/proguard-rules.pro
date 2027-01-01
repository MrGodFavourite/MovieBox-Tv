# Keep Android entry points
-keep class com.moviebox.tv.ui.MainActivity { *; }
-keep class com.moviebox.tv.ui.details.DetailsActivity { *; }
-keep class com.moviebox.tv.ui.livetv.LiveTvActivity { *; }
-keep class com.moviebox.tv.playback.Media3PlayerActivity { *; }
-keep class com.moviebox.tv.playback.KeepAliveService { *; }

# Keep reflective StorageVolume path getters used on API 24-29
-keepclassmembers class android.os.storage.StorageVolume {
    public java.io.File getPathFile();
    public java.lang.String getPath();
}

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.moviebox.tv.**$$serializer { *; }
-keepclassmembers class com.moviebox.tv.** {
    *** Companion;
}
-keepclasseswithmembers class com.moviebox.tv.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Room
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-dontwarn androidx.room.paging.**

# OkHttp / DoH optional platform integrations
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Media3 / ExoPlayer / ClearKey / OkHttpDataSource
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# Jsoup
-dontwarn org.jsoup.**
