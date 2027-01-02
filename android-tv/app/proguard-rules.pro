# Keep Android entry points
-keep class com.moviebox.tv.MainActivity { *; }
-keep class com.moviebox.tv.LiveTvActivity { *; }
-keep class com.moviebox.tv.KeepAliveService { *; }
-keep class com.moviebox.tv.BuiltInPlayerActivity { *; }

# Keep CloudStream 3 runtime compatibility shim and dependencies accessed by .cs3 DEX plugins
-keep class com.lagradost.cloudstream3.** { *; }
-keep interface com.lagradost.cloudstream3.** { *; }
-keep @interface com.lagradost.cloudstream3.** { *; }
-keep class com.lagradost.nicehttp.** { *; }
-keep class com.google.gson.** { *; }
-keep class org.jsoup.** { *; }
-keep class okhttp3.** { *; }
# Plugins call the Kotlin stdlib directly, so none of it may be removed or renamed
-keep class kotlin.** { *; }
-keep class okio.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-dontwarn com.fasterxml.jackson.**
-dontwarn java.beans.**
-keep class kotlinx.coroutines.** { *; }
-keepattributes Signature,RuntimeVisibleAnnotations,AnnotationDefault,InnerClasses,EnclosingMethod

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
-dontwarn com.lagradost.cloudstream3.**
-dontwarn com.lagradost.nicehttp.**

# Media3 / ExoPlayer / ClearKey / OkHttpDataSource
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# Compile-only annotations referenced by Jsoup / Gson
-dontwarn org.jspecify.**
-dontwarn javax.annotation.**
-dontwarn com.google.errorprone.**
