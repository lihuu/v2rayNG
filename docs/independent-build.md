# Independent Direct Core build

This snapshot is based on the validated standalone Android build. Its default CI entry point is the manually dispatched **Build independent Direct Core APK** workflow. It initializes HEV, compiles the C/Go engine from source, runs Go and Android JVM tests, checks rule data checksums, builds ARM64, and rejects old Xray runtime binaries and bindings in the resulting APK.

The three packaged public GeoSite/GeoIP baseline files are pinned by `direct-core/rule-data.sha256`. They are not a user profile or a personal rule set. No local node configuration, keystore, APK, or AAR is part of this snapshot.

The current app ID is `com.v2ray.ang.directtest`. CI produces a debug-signed APK intended for independent testing, not a production-signed store release. Keep the original Android app installed separately. For local builds, provide JDK 21, Go 1.27, Android SDK 37.1, the configured NDK, and the recursive HEV submodule; see `direct-core/package-android.sh` and the workflow. A production signing identity must be configured separately before distributing a release APK. The public upstream fork remains unchanged.
