# Shared consumer R8 / ProGuard rules for Linum MD library modules.
# Keep JNI native methods intact under R8 full mode.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
