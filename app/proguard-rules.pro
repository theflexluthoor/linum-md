# R8 rules for Linum MD release builds.
# Preserve native JNI entrypoints and optimize aggressively elsewhere.
-keepclasseswithmembernames,includedescriptorclasses class app.linum.core.nativebridge.LinumNativeBridge {
    native <methods>;
}
