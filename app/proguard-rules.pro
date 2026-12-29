# Rust resolves these by name.
-keep class dev.facet.files.core.Native { *; }
-keepclasseswithmembernames class * { native <methods>; }
# PdfBox's optional JPEG 2000 decoder is not included.
-dontwarn com.gemalto.jp2.**
