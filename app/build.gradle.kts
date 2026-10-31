import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties

// Optional release signing material. Everything else about a release build works
// without it; see the comment in buildTypes.
val localProperties = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.cycleuser.suishen"
    compileSdk = 35

    // Pinned to the NDK that is actually installed; bump both together.
    // Any r26+ toolchain builds llama.cpp happily.
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.cycleuser.suishen"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        // Stamped on every configure so two builds can be told apart even while
        // versionCode stays 1 during development. Surfaced on the About screen.
        val buildStamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .format(Date())
        val gitHead = try {
            ProcessBuilder("git", "rev-parse", "--short", "HEAD")
                .directory(rootProject.projectDir)
                .start()
                .inputStream.bufferedReader()
                .readText()
                .trim()
                .ifEmpty { "unknown" }
        } catch (e: Exception) {
            "unknown"
        }
        buildConfigField("String", "BUILD_TIME", "\"$buildStamp\"")
        buildConfigField("String", "GIT_COMMIT", "\"$gitHead\"")

        ndk {
            // The bundled runtime only ships arm64-v8a (every modern Android phone).
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_static",
                    "-DCMAKE_BUILD_TYPE=Release",
                )
                cppFlags += listOf("-O3", "-fexceptions", "-frtti", "-DNDEBUG")
            }
        }
    }

    signingConfigs {
        if (localProperties.getProperty("storeFile") != null) {
            create("own") {
                storeFile = file(localProperties.getProperty("storeFile"))
                storePassword = localProperties.getProperty("storePassword")
                keyAlias = localProperties.getProperty("keyAlias")
                keyPassword = localProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // An unsigned release APK cannot be installed at all, which makes
            // `scripts/build.sh` useless for anyone who just wants to try the app.
            // A keystore declared in local.properties wins; otherwise the debug
            // key signs the release build. Put this in local.properties:
            //   storeFile=/path/to/release.jks
            //   storePassword=...
            //   keyAlias=...
            //   keyPassword=...
            signingConfig = signingConfigs.findByName("own") ?: signingConfigs.getByName("debug")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    externalNativeBuild {
        cmake {
            // 3.22.1 is the version AGP installs by default, so this works on a
            // plain Android Studio setup as well as here.
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf("META-INF/*.kotlin_module", "META-INF/DEPENDENCIES")
        }
    }

    androidResources {
        // GGUF weights are already dense; skipping compression makes install far
        // faster and avoids holding a second inflated copy during install.
        noCompress += listOf("gguf")
    }

    // Never fail the build because the (gitignored, ~219 MB) bundled model is
    // absent: the app can download it on first launch instead.
    lint {
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}

// ---------------------------------------------------------------------------
// Convenience: `./gradlew :app:installDebug` prints where to find the model.
// ---------------------------------------------------------------------------
tasks.register("whereIsMyModel") {
    doLast {
        val dir = file("src/main/assets/models")
        val gguf = dir.listFiles { f -> f.extension == "gguf" }?.toList().orEmpty()
        if (gguf.isEmpty()) {
            println("[CycleUser] No bundled GGUF in ${dir.path}.")
            println("[CycleUser] Run scripts/fetch_model.sh to bundle the default small model,")
            println("[CycleUser] or let the app download it on first launch.")
        } else {
            gguf.forEach { println("[CycleUser] bundled: ${it.name} (${it.length() / 1048576} MB)") }
        }
    }
}
