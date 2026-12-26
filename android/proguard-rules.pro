-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep Tailscale classes for debugging and to preserve syspolicy MDM keys
# that only the Go backend uses.
-keep class com.tailscale.ipn.** { *; }

-keep class com.google.crypto.tink.** { *; }

-dontwarn com.google.errorprone.annotations.**
-keep class com.google.errorprone.annotations.** { *; }

-keep class com.google.api.client.http.** { *; }
-dontwarn com.google.api.client.http.**

-keep class org.joda.time.** { *; }
-dontwarn org.joda.time.**
