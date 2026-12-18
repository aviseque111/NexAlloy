# R8 cannot see the classes referenced by the downloaded .mpp patch bundle at runtime.
# Keep the patcher, smali, Kotlin runtime and libraries that patch bundles call.
-dontobfuscate
-dontoptimize

-keep class app.morphe.patcher.** { *; }
-keep class com.android.tools.smali.** { *; }
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class com.google.gson.** { *; }
# The cached release metadata is read and written by Gson via reflection.
-keep class io.github.nexalloy.ondemand.PatchRelease { *; }
-keep class okhttp3.** { *; }
-keep class org.bouncycastle.** { *; }
-keep class com.android.apksig.** { *; }
-keepnames class com.android.apksig.internal.** { *; }
-keepclassmembers class com.android.apksig.internal.** {
    <init>();
    <fields>;
}
-keepnames class org.xmlpull.** { *; }
-dontwarn android.content.res.**
-dontwarn android.annotation.**
-dontwarn dalvik.system.**
-dontwarn com.google.j2objc.annotations.*
-dontwarn com.google.errorprone.annotations.**
-dontwarn java.awt.**
-dontwarn javax.**
-dontwarn java.lang.management.**
-dontwarn org.slf4j.**
# Kept crypto classes have optional providers this app never loads.
-dontwarn org.bouncycastle.**
-dontwarn com.android.apksig.**
# Optional annotations and code generators of the kept patcher toolchain.
-dontwarn com.google.auto.**
-dontwarn org.antlr.tool.**
-dontwarn org.antlr.codegen.**
-dontwarn java.lang.invoke.VarHandle
-dontwarn java.lang.invoke.MethodHandle
