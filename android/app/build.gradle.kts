import java.text.SimpleDateFormat
import java.util.Date
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "app.x6call"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.x6call"
        minSdk = 29
        targetSdk = 35
        // The build's number is the minute it was built, so every build counts as newer than the
        // last. The app compares it with the build the server offers (see sendApp and ?appVersion
        // in server/serve-viewer.js) and asks to update when the server's is newer.
        versionCode = (System.currentTimeMillis() / 60_000L).toInt()
        versionName = "0.1." + SimpleDateFormat("yyMMdd.HHmm").format(Date())

        // The call password the app starts with: that of room "x6", the room the app starts
        // with, taken from the server's own list so the two match. It can be changed in the
        // app's settings. Empty if the list or the room is not there.
        val roomsFile = rootProject.file("../server/rooms.json")
        val savedRooms = if (roomsFile.exists()) groovy.json.JsonSlurper().parse(roomsFile) as? Map<*, *> else null
        val callPassword = ((savedRooms?.get("x6") as? Map<*, *>)?.get("password") as? String).orEmpty()
        buildConfigField("String", "CALL_PASSWORD", "\"" + callPassword.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")

        // The server the app starts with: the public name in the server's own Caddyfile (the
        // line that opens its site block), so it is written in one place. Empty if not there.
        val caddyFile = rootProject.file("../server/caddy/Caddyfile")
        val publicName = if (caddyFile.exists()) Regex("(?mi)^([a-z0-9-]+(?:\\.[a-z0-9-]+)+)\\s*\\{").find(caddyFile.readText())?.groupValues?.get(1).orEmpty() else ""
        buildConfigField("String", "DEFAULT_SERVER", "\"" + publicName + "\"")

        ndk {
            // The Insta360 SDK ships 64-bit ARM libraries only.
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildFeatures {
        buildConfig = true
    }
    // (The person detector reads its model straight out of the app's file, so it is stored as it is.)
    androidResources {
        noCompress += "tflite"
        // The web page's folder is packed into the app (see sourceSets below). The model in its
        // vendor/detector folder is the one the app uses too; the browser's own program for
        // running it (vision_*) is large and of no use here, so it is left out. (The rest of the
        // list is the build tools' usual one.)
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:<dir>_*:!CVS:!thumbs.db:!picasa.ini:!*~:!vision_*"
    }
    // (This one check, from the lifecycle library MediaPipe brings, crashes this version of the
    // build tools' lint; the app has no LiveData for it to check.)
    lint {
        disable += "NullSafeMutableLiveData"
    }
    buildTypes {
        release {
            // The build friends download. Its code is left whole: Insta360's camera software is
            // reached by name from its own native libraries, and stripping it risks breaking the camera.
            isMinifyEnabled = false
            // Signed with this PC's own development key, the same as the test build, so that either
            // build installs over the other without first removing the app.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    packaging {
        // Native libraries are most of the app (Insta360's stitching alone is 140 MB). Packed
        // compressed, the download is far smaller; the phone unpacks them when it installs.
        jniLibs.useLegacyPackaging = true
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
    lint {
        abortOnError = false
    }
    // Watch mode shows the same viewer page as the web version, so bundle it instead of copying it.
    sourceSets["main"].assets.srcDir("../../viewer")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.lifecycle.runtime)

    implementation(libs.inskmp.camera)
    implementation(libs.inskmp.media)

    // Google's WebRTC library, as built and published by the webrtc-sdk project.
    implementation("io.github.webrtc-sdk:android:150.7871.10")

    // QR codes for phone-to-phone calls: drawing one (core) and scanning one with the camera.
    // Both work with no internet connection.
    implementation("com.google.zxing:core:3.4.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // The chat's own camera screen (CameraActivity): preview, photos and short videos.
    val cameraX = "1.4.2"
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-video:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")
    // (The type CameraX hands its camera provider back in; its library does not pass it on.)
    implementation("com.google.guava:guava:33.4.0-android")

    // "Sign in with Google": the phone's account sheet, which hands back a signed ID token.
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")

    // "Follow movement" holds the view on a scene only while a person is moving in it: Google's
    // MediaPipe object detector finds people. Its model is viewer/vendor/detector/efficientdet_lite0.tflite,
    // fetched by server/get-person-detector.ps1; built without it, the app never holds the view.
    // (Insta360's camera software brings the full protobuf library, which holds everything the
    // small one MediaPipe asks for does; two copies of the same classes cannot go into one app.)
    implementation("com.google.mediapipe:tasks-vision:1.5.0") {
        exclude(group = "com.google.protobuf", module = "protobuf-javalite")
    }
}
