# Keep Gson DTOs and Room entities intact under R8
-keepattributes Signature
-keepattributes *Annotation*
-keep class com.wdr.readestx6d.sync.dto.** { *; }
-keep class com.wdr.readestx6d.data.entity.** { *; }

# Conscrypt Android 5.1 TLS provider
-dontwarn org.conscrypt.**
-keep class org.conscrypt.** { *; }

# OkHttp & Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**

# Jsoup
-dontwarn org.jsoup.**
