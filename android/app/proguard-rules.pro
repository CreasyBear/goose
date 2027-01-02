# NOOP — R8 / ProGuard rules.
#
# The app is offline and reflection-light. Room generates its own keep rules, and
# Compose ships consumer rules, so this file is mostly empty by design. Add keeps
# here only if a release build strips something the BLE/protocol layer needs at runtime.
#
# Fork (DX23876), Android plan D24: release is minified again (build.gradle.kts). The crash
# that kept it off was lifecycle-runtime-compose 2.8.2 under R8, fixed by Lifecycle 2.8.3.

# Keep Room-generated database implementation classes (Room embeds its own rules too,
# but this is an explicit safety net for the *_Impl classes it generates).
-keep class com.noop.data.** { *; }

# Protocol enums are matched by Int rawValue via fromRaw(...); keep their members so a
# future reflective/serialized path can't be broken by minification. They are small.
-keep class com.noop.protocol.** { *; }

# Keep the single JNI owner class and all 33 native exports in :ble-native unchanged under R8.
-keep class com.noop.core.SwiftCore {
    public static final com.noop.core.SwiftCore INSTANCE;
    native <methods>;
}

# R5-06 reflection audit (R8 full mode). Glance builds an ActionCallback by class name from the widget's
# action parameters (`actionRunCallback<T>()`), so its implementations keep their no-arg constructor. The other
# reflection targets carry their own consumer rules and need nothing here: ViewModels (lifecycle-viewmodel),
# WorkManager workers (work-runtime), Health Connect (connect-client), Compose's LocalLifecycleOwner (fixed by
# lifecycle 2.8.3, see build.gradle.kts), manifest components (AAPT). The only JNI entry point is SwiftCore above;
# the native side calls no Java method by name.
-keep class * implements androidx.glance.appwidget.action.ActionCallback { <init>(); }

# Tink (pulled in by androidx.security:security-crypto for the encrypted AI-key store)
# references errorprone annotations that aren't on the runtime classpath. They're
# compile-time only and safe to ignore under R8.
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue
-dontwarn com.google.errorprone.annotations.CheckReturnValue
-dontwarn com.google.errorprone.annotations.Immutable
-dontwarn com.google.errorprone.annotations.RestrictedApi

# Preserve line numbers for readable stack traces, then hide the original source file name.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
