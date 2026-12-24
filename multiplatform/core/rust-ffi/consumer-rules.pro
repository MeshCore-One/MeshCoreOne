# Preserve JNA JNI runtime entrypoints and reflective Structure/Callback/Library bindings
# while allowing R8 to shrink unused UniFFI data classes and helpers.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault,InnerClasses,Signature

# JNI lookups performed by libjnidispatch.so target top-level com.sun.jna.* classes.
-keep class com.sun.jna.* { *; }

# Class-level keep preserves @Structure.FieldOrder on live subclasses under R8 full mode;
# member retention stays non-shrinking so reflective <init>() and fields are not stripped.
-keep,allowshrinking class * extends com.sun.jna.Structure
-keepclassmembers,includedescriptorclasses class * extends com.sun.jna.Structure {
    <init>(...);
    <fields>;
}

-keep,allowshrinking interface * extends com.sun.jna.Callback
-keepclassmembers,includedescriptorclasses interface * extends com.sun.jna.Callback {
    <methods>;
}
-keepclassmembers,includedescriptorclasses class * implements com.sun.jna.Callback {
    <methods>;
}
-keep,allowshrinking interface * extends com.sun.jna.Library
-keepclassmembers,includedescriptorclasses interface * extends com.sun.jna.Library {
    <methods>;
}

# Preserve JNA Direct Mapping native methods across all generated UniFFI crates.
-keepclassmembers,includedescriptorclasses class uniffi.**.UniffiLib,
    uniffi.**.IntegrityCheckingUniffiLib {
    native <methods>;
}

-dontwarn java.awt.**
-dontwarn java.lang.ref.Cleaner
