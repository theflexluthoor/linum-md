# R8 rules for Linum MD release builds.
# Note: JNI keep rules for LinumNativeBridge are provided via :core:native-bridge/consumer-rules.pro.

# Produce reproducible, privacy-preserving crash stack traces without leaking build host file paths.
-renamesourcefileattribute SourceFile
-keepattributes SourceFile,LineNumberTable
