# Keep kotlinx.serialization serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.kueno.orcawear.model.**$$serializer { *; }
-keepclassmembers class dev.kueno.orcawear.model.** {
    *** Companion;
}
-keepclasseswithmembers class dev.kueno.orcawear.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
