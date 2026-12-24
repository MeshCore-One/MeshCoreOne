# MeshCore One Android release R8 rules.
# Preserve source file names and line numbers for crash diagnostics.
-keepattributes SourceFile,LineNumberTable
-keepnames class one.meshcore.**Exception
-keepnames class one.meshcore.**Error
-keepnames class * extends one.meshcore.**Exception
-keepnames class * extends one.meshcore.**Error
-keepnames class okhttp3.**Exception

# Keep Kotlin Serialization companion/serializer classes referenced reflectively.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

# Keep ServiceLoader providers loaded reflectively from :core:common.
-keep class * implements one.meshcore.mecp.MecpEtaFormatter { <init>(); }
