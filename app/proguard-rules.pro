# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

-optimizations

# Community patch bundles are dex files loaded at runtime. R8 cannot see the classes they
# reference, so class and member names have to stay as they were compiled, exactly as Morphe
# Manager's own build keeps them.
-dontobfuscate
-dontoptimize

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

-keep class * extends com.google.protobuf.GeneratedMessageLite { *; }
-keepnames class * extends io.github.nexalloy.morphe.Fingerprint
-keepclassmembers class **.* {
    public <init>(android.content.Context, android.util.AttributeSet);
}
-keep public class * extends android.graphics.drawable.Drawable { public <init>(...); }

# Xposed sets this before ShortsFilter caches whether to hide action button labels.
-keepclassmembers class app.morphe.extension.youtube.patches.components.ShortsFilter {
    public static boolean isPatchIncluded();
}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

-assumenosideeffects class app.morphe.extension.shared.settings.* {
    public <init>(...);
}

#
# Community patch bundles are dex files loaded at runtime and compiled against these APIs.
# Their class and member names have to survive R8 unchanged, and so does the Kotlin runtime they
# call into, as R8 cannot see the references inside a downloaded bundle.
-keep class app.morphe.patcher.** { *; }
-keep class com.android.tools.smali.** { *; }
-keep class kotlin.** { *; }
# Patch bundles read their settings as JSON through the app's Gson.
-keep class com.google.gson.** { *; }
# Community bundles have been seen using these HTTP and flow types at patch time.
-keep class okhttp3.HttpUrl { *; }
-keep class okhttp3.HttpUrl$Companion { *; }
-keep class okhttp3.ResponseBody { *; }
-keep class kotlinx.coroutines.flow.** { *; }

# The patcher signs the patched APK in this process. BouncyCastle's provider registers most of
# its algorithms by class name, which R8 cannot see, so shrinking them would break signing.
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
# The kept crypto classes have optional providers this app never loads.
-dontwarn org.bouncycastle.**
-dontwarn com.android.apksig.**
# Optional annotations and code generators of the kept patcher toolchain.
-dontwarn com.google.auto.**
-dontwarn org.antlr.tool.**
-dontwarn org.antlr.codegen.**
-dontwarn java.lang.invoke.VarHandle
-dontwarn java.lang.invoke.MethodHandle

-dontwarn io.github.libxposed.annotation.**
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}

# Shared types referenced from the separately dexed Piko extension.
-keep class app.morphe.extension.shared.Utils { public *; }
-keep class app.morphe.extension.shared.Logger { public *; }
-keep class app.morphe.extension.shared.Logger$LogMessage { *; }
-keep class app.morphe.extension.shared.ResourceType { *; }
-keep class app.morphe.extension.shared.ResourceUtils { public *; }
-keep class app.morphe.extension.shared.StringRef { public *; }
-keep class app.morphe.extension.shared.settings.Setting { public *; protected *; }
-keep class app.morphe.extension.shared.settings.Setting$ImportExportCallback { *; }
-keep class app.morphe.extension.shared.settings.BooleanSetting { public *; }
-keep class app.morphe.extension.shared.settings.StringSetting { public *; }
-keep class app.morphe.extension.shared.settings.preference.SharedPrefCategory { public *; protected *; }
-keep interface kotlin.jvm.functions.Function0 { *; }
-keep interface kotlin.jvm.functions.Function1 { *; }
