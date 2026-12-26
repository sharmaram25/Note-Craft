import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// Release signing: keystore.properties (never committed) names the private key. Without it, release builds are unsigned.
// The APK people download comes from the publishApk task at the end of this file.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.notecraft.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.notecraft.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 30002
        versionName = "3.0.2"
        vectorDrawables.useSupportLibrary = true
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) create("release") {
            storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
            storePassword = keystoreProps.getProperty("storePassword")
            keyAlias = keystoreProps.getProperty("keyAlias")
            keyPassword = keystoreProps.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
        }
    }

    splits {
        abi { isEnable = false }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
            "-opt-in=androidx.compose.foundation.layout.ExperimentalLayoutApi",
            "-opt-in=androidx.compose.animation.ExperimentalSharedTransitionApi",
            "-opt-in=androidx.compose.animation.ExperimentalAnimationApi",
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=kotlinx.coroutines.FlowPreview",
        )
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/*.version",
                "/META-INF/**/*.kotlin_module",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
            )
        }
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.maxHeapSize = "3g"
                // The app's settings live in a process-wide DataStore, so each test class needs its own process.
                it.setForkEvery(1)
                // Shared-element transitions can only be drawn with hardware rendering.
                it.systemProperty("robolectric.pixelCopyRenderMode", "hardware")
            }
        }
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.generateKotlin", "true")
}

composeCompiler {
    stabilityConfigurationFile = rootProject.layout.projectDirectory.file("app/compose-stability.conf")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.navigation.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.glance.material3)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test.ext:junit:1.1.5")
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

/**
 * Builds the APK to publish: app/build/outputs/apk/publish/NoteCraft.apk
 *
 * Everything up to 3.0.1 was signed with the public React Native template key. This signs with the private key and
 * attaches the lineage, the old key's proof that it handed over, so Android 9+ updates existing installs in place and
 * from then on refuses the old key. Android 8 can't read a lineage, so it still gets the old signature.
 * The lineage must leave the old key its "permission" capability: the app declares a permission of its own, and without
 * that Android rejects the update with INSTALL_FAILED_DUPLICATE_PERMISSION.
 */
if (keystoreProps.containsKey("lineageFile")) tasks.register<JavaExec>("publishApk") {
    group = "build"
    description = "Builds the release APK, signed so that it updates existing installs."
    dependsOn("assembleRelease")
    val input = layout.buildDirectory.file("outputs/apk/release/app-release.apk")
    val output = layout.buildDirectory.file("outputs/apk/publish/NoteCraft.apk")
    inputs.files(input, listOf("storeFile", "legacyStoreFile", "lineageFile").map { rootProject.file(keystoreProps.getProperty(it)) })
    outputs.file(output)
    classpath(android.sdkDirectory.resolve("build-tools/${android.buildToolsVersion}/lib/apksigner.jar"))
    mainClass = "com.android.apksigner.ApkSignerTool"
    environment("NOTECRAFT_STORE_PASSWORD", keystoreProps.getProperty("storePassword"))
    environment("NOTECRAFT_KEY_PASSWORD", keystoreProps.getProperty("keyPassword"))
    args(
        "sign", "--ks", rootProject.file(keystoreProps.getProperty("legacyStoreFile")).path,
        "--ks-key-alias", "androiddebugkey", "--ks-pass", "pass:android",
        "--next-signer", "--ks", rootProject.file(keystoreProps.getProperty("storeFile")).path,
        "--ks-key-alias", keystoreProps.getProperty("keyAlias"),
        "--ks-pass", "env:NOTECRAFT_STORE_PASSWORD", "--key-pass", "env:NOTECRAFT_KEY_PASSWORD",
        "--lineage", rootProject.file(keystoreProps.getProperty("lineageFile")).path,
        "--rotation-min-sdk-version", "28",
        "--out", output.get().asFile.path, input.get().asFile.path,
    )
}
