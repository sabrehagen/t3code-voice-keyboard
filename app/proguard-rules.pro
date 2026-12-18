# Keep kotlinx.serialization serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.t3code.voicekeyboard.protocol.**$$serializer { *; }
-keepclassmembers class com.t3code.voicekeyboard.protocol.** {
    *** Companion;
}
-keepclasseswithmembers class com.t3code.voicekeyboard.protocol.** {
    kotlinx.serialization.KSerializer serializer(...);
}
