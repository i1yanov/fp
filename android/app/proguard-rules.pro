# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class su.diafilm.app.data.** {
    *** Companion;
}
-keepclasseswithmembers class su.diafilm.app.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class su.diafilm.app.data.**$$serializer { *; }

# Jsoup / OkHttp
-dontwarn org.jspecify.annotations.**
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
