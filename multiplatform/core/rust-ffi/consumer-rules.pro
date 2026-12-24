# Preserve JNA JNI runtime entrypoints and reflective Structure/Callback/Library bindings
# while allowing R8 to shrink unused UniFFI data classes and helpers.
-keepattributes RuntimeVisibleAnnotations,InnerClasses,Signature

# JNI lookups performed by libjnidispatch.so target top-level com.sun.jna.* classes.
-keep class com.sun.jna.* { *; }

-keepclassmembers,includedescriptorclasses class * extends com.sun.jna.Structure {
    <init>(...);
    <fields>;
}

-keepclassmembers,includedescriptorclasses interface * extends com.sun.jna.Callback {
    <methods>;
}
-keepclassmembers,includedescriptorclasses class * implements com.sun.jna.Callback {
    <methods>;
}
-keepclassmembers,includedescriptorclasses interface * extends com.sun.jna.Library {
    <methods>;
}

# Preserve JNA Direct Mapping native methods across all generated UniFFI crates.
-keepclassmembers,includedescriptorclasses class uniffi.mc1_ffi.UniffiLib,
    uniffi.mc1_ffi.IntegrityCheckingUniffiLib,
    uniffi.mc1_codecs.UniffiLib,
    uniffi.mc1_codecs.IntegrityCheckingUniffiLib,
    uniffi.mc1_store.UniffiLib,
    uniffi.mc1_store.IntegrityCheckingUniffiLib,
    uniffi.mc1_app.UniffiLib,
    uniffi.mc1_app.IntegrityCheckingUniffiLib,
    uniffi.meshcore.UniffiLib,
    uniffi.meshcore.IntegrityCheckingUniffiLib {
    native <methods>;
}

-dontwarn java.awt.**
-dontwarn java.lang.ref.Cleaner
