# Aggressive R8 runtime optimizations (inlining & devirtualization)
-optimizationpasses 5
-allowaccessmodification

# Keep Android entry points
-keep class com.moviebox.tv.MainActivity { *; }
-keep class com.moviebox.tv.LiveTvActivity { *; }
-keep class com.moviebox.tv.KeepAliveService { *; }
-keep class com.moviebox.tv.BuiltInPlayerActivity { *; }

# Keep reflective StorageVolume path getters used on API 24-29
-keepclassmembers class android.os.storage.StorageVolume {
    public java.io.File getPathFile();
    public java.lang.String getPath();
}

# OkHttp / DoH optional platform integrations
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Media3 / ExoPlayer / ClearKey / OkHttpDataSource
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# Compile-only annotations referenced by Jsoup
-dontwarn org.jspecify.**
-dontwarn javax.annotation.**
-dontwarn com.google.errorprone.**
