# CRITICAL: GeckoRuntime DebugConfig.fromFile() uses SnakeYAML to parse configFilePath YAML.
# Stripping SnakeYAML in release builds breaks geckoview-config.yaml loading!
-keep class org.yaml.snakeyaml.** { *; }
-dontwarn org.yaml.snakeyaml.**

# Keep GeckoView JNI annotations & runtime bridges
-keep class org.mozilla.gecko.** { *; }
-keep class org.mozilla.geckoview.** { *; }
