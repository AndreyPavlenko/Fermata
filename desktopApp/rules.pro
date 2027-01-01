-keep class androidx.sqlite.driver.bundled.** { *; }
# ProGuard optimization breaks okio bytecode (VerifyError at runtime).
-keep,includecode class okio.** { *; }
# ProGuard optimization breaks InteractiveListItem bytecode (VerifyError when Settings opens).
-keep,includecode class androidx.compose.material3.ListItemKt { *; }
