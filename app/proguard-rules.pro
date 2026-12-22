# Keep kotlinx.serialization generated serializers
-keepattributes *Annotation*, InnerClasses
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
