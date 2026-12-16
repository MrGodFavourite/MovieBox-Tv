# Keep Termux terminal emulator & JNI native hooks
-keep class com.termux.** { *; }
-dontwarn com.termux.**

# Keep Android entry points
-keep class com.moviebox.tv.MainActivity { *; }
-keep class com.moviebox.tv.LiveTvActivity { *; }
-keep class com.moviebox.tv.KeepAliveService { *; }

# Keep reflective StorageVolume path getters used on API 24-29
-keepclassmembers class android.os.storage.StorageVolume {
    public java.io.File getPathFile();
    public java.lang.String getPath();
}

# Keep Live TV Moshi models and Kotlin reflection metadata for R8 release builds
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-keep class kotlin.Metadata { *; }
-keep class com.moviebox.tv.livetv.UnifiedChannel { *; }
-keep class com.moviebox.tv.livetv.ClearKeyPair { *; }
-keep class com.moviebox.tv.livetv.FallbackChannelKey { *; }
-keep class com.moviebox.tv.livetv.CountryItem { *; }
-keep class com.moviebox.tv.livetv.ManishWorkerChannelItem { *; }
-keep class com.moviebox.tv.livetv.LiveChannelItem { *; }
-keep class com.squareup.moshi.** { *; }
-dontwarn com.squareup.moshi.**

# OkHttp / DoH optional platform integrations
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
