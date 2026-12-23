import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "app.smartvpn"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.smartvpn"
        minSdk = 26
        targetSdk = 34
        versionCode = 42
        versionName = "0.24.14"

        // The sing-box library is built for these two CPU types only.
        // arm64-v8a covers virtually every phone made since ~2017.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // A fixed key (kept in the repo) so every new build installs over the previous one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("smartvpn.keystore")
            storePassword = "smartvpn123"
            keyAlias = "smartvpn"
            keyPassword = "smartvpn123"
        }
        // The store key. It is never in the repo: the build reads it from secrets, and this block does nothing without them.
        val releaseStore = System.getenv("ETERNAL_KEYSTORE_FILE")
        if (!releaseStore.isNullOrBlank()) {
            create("release") {
                storeFile = file(releaseStore)
                storePassword = System.getenv("ETERNAL_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ETERNAL_KEY_ALIAS")
                keyPassword = System.getenv("ETERNAL_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        // The APK that GitHub builds is the "debug" one, so it must not be debuggable: a debuggable app runs
        // noticeably slower and heavier. It keeps the same signing key, so it still installs over older builds.
        debug {
            isDebuggable = false
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        // OpenVPN runs as a separate program shipped as a .so file, so it must be unpacked on install.
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // Built by the GitHub workflow from the sing-box source (see .github/workflows/build.yml)
    implementation(files("libs/libbox.aar"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    testImplementation("junit:junit:4.13.2")
}

// ---------------------------------------------------------------------------------------------
// OpenVPN engine: download the open-source "OpenVPN for Android" release from F-Droid and copy its
// native programs into the app (GPLv2, https://github.com/schwabe/ics-openvpn). If the download
// fails the app still builds; only .ovpn servers will then say the engine is missing.
// ---------------------------------------------------------------------------------------------
val fetchOpenVpnEngine = tasks.register("fetchOpenVpnEngine") {
    val outDir = layout.projectDirectory.dir("src/main/jniLibs").asFile
    doLast {
        val abis = listOf("arm64-v8a", "armeabi-v7a")
        if (abis.all { File(outDir, "$it/libovpnexec.so").exists() }) {
            println("OpenVPN engine already present")
            return@doLast
        }
        try {
            fun fetch(url: String): ByteArray {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 30000
                c.readTimeout = 120000
                c.instanceFollowRedirects = true
                return c.inputStream.use { it.readBytes() }
            }
            val code = try {
                Regex("\"suggestedVersionCode\"\\s*:\\s*(\\d+)")
                    .find(String(fetch("https://f-droid.org/api/v1/packages/de.blinkt.openvpn")))
                    ?.groupValues?.get(1) ?: "225"
            } catch (e: Exception) { "225" }
            println("Downloading OpenVPN for Android build $code")
            val apk = fetch("https://f-droid.org/repo/de.blinkt.openvpn_$code.apk")
            var copied = 0
            ZipInputStream(apk.inputStream()).use { zin ->
                var e = zin.nextEntry
                while (e != null) {
                    val parts = e.name.split("/")
                    if (!e.isDirectory && parts.size == 3 && parts[0] == "lib" &&
                        parts[1] in abis && parts[2].endsWith(".so") && !parts[2].startsWith("libgojni")
                    ) {
                        val f = File(outDir, "${parts[1]}/${parts[2]}")
                        f.parentFile.mkdirs()
                        f.writeBytes(zin.readBytes())
                        copied++
                    }
                    e = zin.nextEntry
                }
            }
            println("OpenVPN engine: copied $copied native files")
        } catch (e: Exception) {
            println("WARNING: could not fetch the OpenVPN engine (${e.message}). .ovpn servers will not connect.")
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(fetchOpenVpnEngine) }
