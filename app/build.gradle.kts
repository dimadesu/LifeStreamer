import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.legacy.kapt)
}

android {
    namespace = "com.dimadesu.lifestreamer"

    defaultConfig {
        applicationId = "com.dimadesu.lifestreamer"

        minSdk = 24
        targetSdk = 37
        compileSdk = 37

        versionCode = 55
        versionName = "1.56.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
        }
    }

    signingConfigs {
        create("release") {
            // Read from keystore.properties file
            val keystorePropertiesFile = rootProject.file("keystore.properties")
            if (keystorePropertiesFile.exists()) {
                val keystoreProperties = Properties()
                keystoreProperties.load(FileInputStream(keystorePropertiesFile))
                
                storeFile = file(keystoreProperties["storeFile"].toString())
                storePassword = keystoreProperties["storePassword"].toString()
                keyAlias = keystoreProperties["keyAlias"].toString()
                keyPassword = keystoreProperties["keyPassword"].toString()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }
    
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        viewBinding = true
        dataBinding = true
    }
    packaging {
        jniLibs {
            pickFirsts += setOf("**/*.so")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

}

dependencies {
    implementation(libs.material)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.databinding.common)
    implementation(libs.androidx.lifecycle.extensions)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.preference.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.datastore)

    implementation(libs.streampack.core)
    implementation(libs.streampack.ui)
    implementation(libs.streampack.services)
    implementation(libs.streampack.rtmp)
    implementation(libs.streampack.srt)

    implementation(libs.uvc.android)
    @Suppress("UseTomlInstead")
    implementation("com.dimadesu.bondbunny:srtla-lib")
    implementation(libs.gson)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.datasource.rtmp) {
        exclude(group = "io.antmedia", module = "rtmp-client")
    }
    // Use JitPack build from fork with NDK r28c for proper 16KB page alignment
    implementation(libs.librtmp.client)

    testImplementation(libs.junit)

    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

// Custom APK and AAB output names - create copy so Android Studio can still locate original
afterEvaluate {
    val versionName = android.defaultConfig.versionName
    val injectedDir = providers.gradleProperty("android.injected.apk.location").orNull
    val appProjectDir = layout.projectDirectory.asFile
    val buildDirProvider = layout.buildDirectory

    val apkCandidates = listOfNotNull(
        injectedDir?.let { File(it, "release/app-release.apk") },
        injectedDir?.let { File(it, "app-release.apk") },
        File(appProjectDir, "release/app-release.apk"),
    )
    tasks.named("assembleRelease").configure {
        val buildApkProvider = buildDirProvider.file("outputs/apk/release/app-release.apk")
        val newName = "LifeStreamer-v${versionName}-release.apk"
        doLast {
            (apkCandidates + buildApkProvider.get().asFile).distinct().forEach { originalApk ->
                if (originalApk.exists()) {
                    val newFile = File(originalApk.parentFile, newName)
                    Files.copy(originalApk.toPath(), newFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    val bundleCandidates = listOfNotNull(
        injectedDir?.let { File(it, "release/app-release.aab") },
        injectedDir?.let { File(it, "app-release.aab") },
        File(appProjectDir, "release/app-release.aab"),
    )
    tasks.named("bundleRelease").configure {
        val buildBundleProvider = buildDirProvider.file("outputs/bundle/release/app-release.aab")
        val newName = "LifeStreamer-v${versionName}-release.aab"
        doLast {
            (bundleCandidates + buildBundleProvider.get().asFile).distinct().forEach { originalBundle ->
                if (originalBundle.exists()) {
                    val newFile = File(originalBundle.parentFile, newName)
                    Files.copy(originalBundle.toPath(), newFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }
}
