# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# ---- kotlinx.serialization ----
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class com.aitv.app.model.**$$serializer { *; }
-keepclassmembers class com.aitv.app.model.** {
    *** Companion;
}
-keepclasseswithmembers class com.aitv.app.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# 弹幕源 DTO（service.danmaku 包内的 @Serializable，JS 桥接反序列化用）
-keep,includedescriptorclasses class com.aitv.app.service.danmaku.**$$serializer { *; }
-keepclassmembers class com.aitv.app.service.danmaku.** {
    *** Companion;
}
-keepclasseswithmembers class com.aitv.app.service.danmaku.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ---- OkHttp ----
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ---- Coil ----
-dontwarn coil.**

# ---- Coroutines ----
-dontwarn kotlinx.coroutines.**

# libmpv JNI 绑定：native 方法所在类不可裁剪/混淆
-keep class dev.jdtech.mpv.** { *; }

# ---- Rhino 脚本引擎 ----
-keep class org.mozilla.javascript.** { *; }
-dontwarn org.mozilla.javascript.**
# 宿主桥接：方法经 Rhino LiveConnect 反射调用，不可混淆/裁剪
-keep class com.aitv.app.service.danmaku.DanmakuHostBridge { *; }
