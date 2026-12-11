-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.shuto.happyvalley.niolocalbackend.**$$serializer {
    *;
}
-keepclassmembers class com.shuto.happyvalley.niolocalbackend.** {
    *** Companion;
}
-keepclasseswithmembers class com.shuto.happyvalley.niolocalbackend.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

-dontwarn org.slf4j.**
-dontwarn javax.annotation.**
-dontwarn org.bouncycastle.**
-dontwarn io.ktor.**
