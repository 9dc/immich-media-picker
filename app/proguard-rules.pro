-keepattributes *Annotation*
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Shizuku instantiates this user service by class name in a separate process.
-keep class io.github.immichmediapicker.activation.DeviceConfigUserService { *; }
