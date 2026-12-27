# 말로 AI (Voice Overlay) ProGuard / R8 rules.
#
# The app uses framework APIs only (no AndroidX, no reflection-based
# serialization), so no broad keep rules are required. Components declared
# in AndroidManifest.xml (MainActivity, OverlayService) are kept
# automatically by the default Android rules.
#
# If minification is enabled in a future release, verify on a real device
# that the overlay service and speech recognition still start correctly.

# Keep source file names and line numbers for readable crash reports.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
