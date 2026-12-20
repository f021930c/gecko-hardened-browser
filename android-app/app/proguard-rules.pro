# Keep line numbers for clean crash diagnostics without leaking external telemetry
-keepattributes SourceFile,LineNumberTable

# CRITICAL: GeckoRuntime DebugConfig.fromFile() uses SnakeYAML reflection to parse geckoview-config.yaml!
-keep class org.yaml.snakeyaml.** { *; }
-dontwarn org.yaml.snakeyaml.**
-keep class org.mozilla.gecko.util.DebugConfig { *; }
-keep class org.mozilla.gecko.util.DebugConfig$* { *; }

# Keep relay module classes
-keep class com.geckohardened.relay.** { *; }
