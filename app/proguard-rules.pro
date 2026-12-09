# Proguard rules for Awd TeleDrive

# TDLib (Telegram Database Library)
-keep class org.drinkless.tdlib.** { *; }
-keep class org.drinkless.td.** { *; }

# Argon2Kt
-keep class com.lambdapioneer.argon2kt.** { *; }

# Hilt/Dagger
-keep class dagger.hilt.android.internal.** { *; }

# General JNI keep rules
-keepclasseswithmembernames class * {
    native <methods>;
}

# Preserve Line Numbers for Crash Reporting (Optional)
-keepattributes SourceFile,LineNumberTable
