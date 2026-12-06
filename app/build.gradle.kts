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
        targetSdk = 36
        compileSdk = 37

        versionCode = 53
        versionName = "1.54.0"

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

    implementation("io.github.thibaultbee.streampack:streampack-core:3.0.1-SNAPSHOT")
    implementation("io.github.thibaultbee.streampack:streampack-ui:3.0.1-SNAPSHOT")
    implementation("io.github.thibaultbee.streampack:streampack-services:3.0.1-SNAPSHOT")
    implementation("io.github.thibaultbee.streampack:streampack-rtmp:3.0.1-SNAPSHOT")
    implementation("io.github.thibaultbee.streampack:streampack-srt:3.0.1-SNAPSHOT")

    implementation("com.herohan:UVCAndroid:1.0.11")
    implementation("com.dimadesu.bondbunny:srtla-lib")
    implementation("com.google.code.gson:gson:2.11.0")

    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")
    implementation("androidx.media3:media3-datasource-rtmp:1.8.0") {
        exclude(group = "io.antmedia", module = "rtmp-client")
    }
    // Use JitPack build from fork with NDK r28c for proper 16KB page alignment
    implementation("com.github.dimadesu:LibRtmp-Client-for-Android:v3.2.0-16kb-ndk-r28c-v2")

    testImplementation(libs.junit)

    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

// Custom APK and AAB output names - create copy so Android Studio can still locate original
afterEvaluate {
    tasks.named("assembleRelease").configure {
        doLast {
            val newName = "LifeStreamer-v${android.defaultConfig.versionName}-release.apk"
            val injectedDir = project.findProperty("android.injected.apk.location")?.toString()
            listOfNotNull(
                injectedDir?.let { file("$it/release/app-release.apk") },
                injectedDir?.let { file("$it/app-release.apk") },
                file("${projectDir}/release/app-release.apk"),
                file("${layout.buildDirectory.get()}/outputs/apk/release/app-release.apk"),
            ).distinct().forEach { originalApk ->
                if (originalApk.exists()) {
                    val newFile = File(originalApk.parent, newName)
                    Files.copy(originalApk.toPath(), newFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }
    tasks.named("bundleRelease").configure {
        doLast {
            val newName = "LifeStreamer-v${android.defaultConfig.versionName}-release.aab"
            val injectedDir = project.findProperty("android.injected.apk.location")?.toString()
            listOfNotNull(
                injectedDir?.let { file("$it/release/app-release.aab") },
                injectedDir?.let { file("$it/app-release.aab") },
                file("${projectDir}/release/app-release.aab"),
                file("${layout.buildDirectory.get()}/outputs/bundle/release/app-release.aab"),
            ).distinct().forEach { originalBundle ->
                if (originalBundle.exists()) {
                    val newFile = File(originalBundle.parent, newName)
                    Files.copy(originalBundle.toPath(), newFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }
}
