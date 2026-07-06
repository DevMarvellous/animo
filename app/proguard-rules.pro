# kotlinx-serialization: keep generated serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.animo.**$$serializer { *; }
-keepclassmembers class com.animo.** { *** Companion; }
-keepclasseswithmembers class com.animo.** { kotlinx.serialization.KSerializer serializer(...); }
