-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-keep class kotlinx.serialization.** { *; }
-keepclassmembers class * {
    @kotlinx.serialization.SerialName <fields>;
}
-keep,includedescriptorclasses class com.freefall.android.core.protocol.** { *; }
-keep,includedescriptorclasses class com.freefall.android.core.model.** { *; }
-keep,includedescriptorclasses class com.freefall.android.data.** { *; }
-keep,includedescriptorclasses class com.freefall.android.macro.model.** { *; }
-keepclassmembers class com.freefall.android.**$$serializer {
    static *** INSTANCE;
}
-keepclassmembers class com.freefall.android.**$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}
-dontwarn okhttp3.**
-dontwarn okio.**
