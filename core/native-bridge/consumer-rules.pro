# Consumer R8/ProGuard rules for :core:native-bridge.
# Preserve LinumNativeBridge class name and exact JNI native method signatures for all live methods.
-keepclasseswithmembernames,includedescriptorclasses class app.linum.core.nativebridge.LinumNativeBridge {
    native <methods>;
}
