# Release builds are shrunk with R8 to keep the APK small. The app's own classes stay whole.

# Our own @Serializable classes and anything the accessibility layer looks up by name.
-keep class com.deep.dive.** { *; }
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod, RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations

-dontwarn org.slf4j.**
-dontwarn javax.annotation.**
-dontwarn org.jetbrains.annotations.**
