# Keep kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** { *; }

# 2.3.1: lz4-java loads its hash classes by string name through
# reflection (XXHashFactory), so R8 must not rename or strip them.
# Without this, the factory throws at the first hash and the app
# crashes. Keep the whole library, native loader included.
-keep class net.jpountz.xxhash.** { *; }
-keep class net.jpountz.util.** { *; }
