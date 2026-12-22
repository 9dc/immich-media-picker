# Keep kotlinx.serialization generated serializers and DTOs
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.immichpicker.app.data.api.**$$serializer { *; }
-keepclassmembers class com.immichpicker.app.data.api.** {
    *** Companion;
}
-keepclasseswithmembers class com.immichpicker.app.data.api.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep Android ContentProviders & Application entrypoints
-keep public class com.immichpicker.app.ImmichPickerApplication { *; }
-keep public class com.immichpicker.app.MainActivity { *; }
-keep public class com.immichpicker.app.provider.** { *; }

# Suppress optional JVM/desktop warnings from OkHttp/Okio/Coroutines
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn okhttp3.internal.platform.**
