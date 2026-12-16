-keep class com.tom_roush.** { *; }
-dontwarn com.tom_roush.**
-dontwarn com.gemalto.jp2.**
-dontwarn org.bouncycastle.**
-dontwarn javax.**
# Native voice engine (sherpa-onnx, piper-phonemize) reads these classes' fields from C++ by name
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class com.github.csukuangfj.piper.phonemize.** { *; }
-dontwarn org.apache.commons.compress.**
# pure-Java MP3 encoder (audiobooks) and its javax.sound stand-in
-keep class de.sciss.jump3r.** { *; }
-keep class javax.sound.sampled.** { *; }
