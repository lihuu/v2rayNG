import com.android.build.api.variant.BuildConfigField
import com.android.build.api.variant.FilterConfiguration
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    id("com.jaredsburrows.license")
}

val directCoreTestBuild = when (providers.gradleProperty("DIRECT_CORE_TEST_BUILD").orNull) {
    null, "false" -> false
    "true" -> true
    else -> error("DIRECT_CORE_TEST_BUILD must be true or false")
}

val abiFilterList = providers.gradleProperty("ABI_FILTERS").orNull?.split(';')
val selectedAbis = if (abiFilterList.isNullOrEmpty()) {
    listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
} else {
    abiFilterList
}
val directCoreAarOverride = providers.gradleProperty("DIRECT_CORE_AAR").orNull
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
if (directCoreAarOverride != null) {
    check(directCoreTestBuild) { "DIRECT_CORE_AAR requires DIRECT_CORE_TEST_BUILD=true" }
    val aar = file(directCoreAarOverride)
    check(aar.isFile) { "DIRECT_CORE_AAR does not exist: $directCoreAarOverride" }
    val (coreAbis, engineAbis) = ZipFile(aar).use { zip ->
        val core = mutableSetOf<String>()
        val engine = mutableSetOf<String>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val parts = entries.nextElement().name.split('/')
            if (parts.size == 3 && parts[0] == "jni") {
                if (parts[2] == "libdirectcore.so") core.add(parts[1])
                if (parts[2] == "libdcengine.so") engine.add(parts[1])
            }
        }
        core to engine
    }
    val expectedAbis = selectedAbis.toSet()
    check(coreAbis == expectedAbis && engineAbis == expectedAbis) {
        "DIRECT_CORE_AAR ABIs (core=$coreAbis engine=$engineAbis) must match selected ABIs $expectedAbis"
    }
}

android {
    namespace = "com.v2ray.ang"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    // Match CI by default: the NDK strips jniLibs, so its version affects APK bytes.
    // Keep the override for builds that intentionally select a different NDK.
    ndkVersion = providers.gradleProperty("NDK_VERSION").getOrElse("30.0.16248370")

    defaultConfig {
        applicationId = "com.v2ray.ang"
        minSdk = 24
        targetSdk = 37
        versionCode = 767
        versionName = "2.4.7"

        splits {
            abi {
                isEnable = true
                reset()
                if (!abiFilterList.isNullOrEmpty()) {
                    include(*abiFilterList.toTypedArray())
                } else {
                    include(*selectedAbis.toTypedArray())
                }
                isUniversalApk = abiFilterList.isNullOrEmpty()
            }
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    flavorDimensions.add("distribution")
    productFlavors {
        create("fdroid") {
            dimension = "distribution"
            applicationIdSuffix = ".fdroid"
        }
        create("playstore") {
            dimension = "distribution"
        }
    }

    sourceSets {
        getByName("main") {
            if (!directCoreTestBuild) {
                jniLibs.directories.add("libs")
                java.directories.add("src/legacyNative/java")
                kotlin.directories.add("src/legacyNative/java")
            }
        }
        if (directCoreTestBuild) {
            val testSourceSet = maybeCreate("playstoreDebug")
            testSourceSet.java.directories.add("src/directCoreTest/java")
            testSourceSet.kotlin.directories.add("src/directCoreTest/java")
            testSourceSet.res.directories.add("src/directCoreTest/res")
            testSourceSet.assets.directories.add("src/directCoreTest/assets")
            testSourceSet.manifest.srcFile("src/directCoreTest/AndroidManifest.xml")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    androidResources {
        generateLocaleConfig = true
        localeFilters += listOf(
            "en",
            "zh-rCN",
            "zh-rTW",
            "vi",
            "ru",
            "fa",
            "ar",
            "az",
            "bn",
            "bqi-rIR",
            "pt-rBR",
            "pt-rPT",
            "ps"
        )
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
            // Treat Jupiter discovery warnings as failures: JUnit 4 failed on an invalid @Test
            // method, such as one that returns a value, while Jupiter only warns and skips it.
            // The key is @API(status = EXPERIMENTAL) in JUnit 6; after a JUnit upgrade, check
            // that a temporary `@Test fun probe() = 1` still fails the unit test task.
            it.systemProperty("junit.platform.discovery.issue.severity.critical", "WARNING")
        }
    }

}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

androidComponents {
    beforeVariants { variantBuilder ->
        if (directCoreTestBuild && variantBuilder.name != "playstoreDebug") variantBuilder.enable = false
    }
    onVariants { variant ->
        val isFdroid = variant.productFlavors.any { it.first == "distribution" && it.second == "fdroid" }
        val isDirectCoreTest = directCoreTestBuild && variant.name == "playstoreDebug"
        val distribution = if (isFdroid) "F-Droid" else "Play Store"
        val buildConfigFields = checkNotNull(variant.buildConfigFields) { "BuildConfig must be enabled for ${variant.name}" }
        buildConfigFields.put(
            "DISTRIBUTION",
            BuildConfigField("String", "\"$distribution\"", null)
        )
        buildConfigFields.put(
            "DIRECT_CORE_TEST_BUILD",
            BuildConfigField("boolean", isDirectCoreTest.toString(), null)
        )
        if (variant.name == "fdroidDebug") {
            variant.applicationId.set("com.v2ray.ang.fdroid.policytest")
        }
        if (isDirectCoreTest) {
            variant.applicationId.set("com.v2ray.ang.directtest")
        }
        val distributionSuffix = when {
            isDirectCoreTest -> "-directtest"
            isFdroid -> "-fdroid"
            else -> ""
        }
        val abiVersionCodes = mapOf(
            "armeabi-v7a" to 2, "arm64-v8a" to 1, "x86" to 4, "x86_64" to 3, "universal" to 0
        )

        variant.outputs.forEach { output ->
            val abi = output.filters.firstOrNull { it.filterType == FilterConfiguration.FilterType.ABI }
                ?.identifier ?: "universal"
            output.outputFileName.set(output.versionName.map { versionName ->
                "v2rayNG_${versionName}${distributionSuffix}_${abi}.apk"
            })

            val abiVersionCode = abiVersionCodes[abi] ?: return@forEach
            val baseVersionCode = output.versionCode.get()
            // Preserve the published version-code ranges for in-place updates.
            output.versionCode.set(
                if (isFdroid) 5_000_000 + 100 * baseVersionCode + abiVersionCode
                else 4_000_000 + baseVersionCode
            )
        }
    }
}

dependencies {
    // Core Libraries. A direct-test ABI override replaces the bundled full-ABI
    // direct-engine.aar instead of adding a second copy through fileTree.
    val localAppLibs = fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar")))
    if (directCoreAarOverride != null) {
        localAppLibs.exclude("direct-engine.aar")
    }
    if (directCoreTestBuild) localAppLibs.exclude("libv2ray.aar")
    implementation(localAppLibs)
    if (directCoreAarOverride != null) {
        implementation(files(file(directCoreAarOverride)))
    }

    // AndroidX Core Libraries
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)

    // Compose Libraries
    implementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(platform(libs.androidx.compose.bom))

    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.tv.material)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.coil.compose)

    debugImplementation(libs.androidx.compose.ui.tooling)

    // Data and Storage Libraries
    implementation(libs.mmkv.static)
    implementation(libs.gson)
    implementation(libs.okhttp)

    // Reactive and Utility Libraries
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.core)

    // QR Code: CameraX + ZXing
    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.compose)
    implementation(libs.core) // zxing core

    // AndroidX Lifecycle and Architecture Components
    implementation(libs.lifecycle.viewmodel.ktx)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.viewmodel.compose)

    // Background Task Libraries
    implementation(libs.work.runtime.ktx)
    implementation(libs.work.multiprocess)

    // Reorderable list
    implementation(libs.reorderable)

    // Testing Libraries
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    testImplementation(libs.mockito.core)
    testImplementation(libs.mockito.kotlin)
    coreLibraryDesugaring(libs.desugar.jdk.libs)
}
