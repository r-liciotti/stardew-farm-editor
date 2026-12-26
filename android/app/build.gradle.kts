plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val syncWebAssets by tasks.registering(Copy::class) {
    description = "Copia index.html e assets/ dalla root della repo dentro assets/www dell'APK"
    val repoRoot = rootProject.projectDir.parentFile
    val targetDir = layout.projectDirectory.dir("src/main/assets/www").asFile
    doFirst {
        targetDir.mkdirs()
    }
    from(repoRoot) {
        include("index.html")
        include("assets/**")
    }
    into(targetDir)
}

val syncAppIcon by tasks.registering(Copy::class) {
    description = "Copia app-mark.png come icona launcher Android"
    val repoRoot = rootProject.projectDir.parentFile
    from(File(repoRoot, "assets/ui/app-mark.png"))
    into(layout.projectDirectory.dir("src/main/res/drawable-nodpi"))
    rename { "ic_app_mark.png" }
}

tasks.named("preBuild") {
    dependsOn(syncWebAssets, syncAppIcon)
}

android {
    namespace = "com.rliciotti.stardewfarmeditor"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.rliciotti.stardewfarmeditor"
        minSdk = 24
        targetSdk = 35
        versionCode = 310
        versionName = "3.1.0"
    }

    signingConfigs {
        create("release") {
            val ksPath = System.getenv("ANDROID_KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank() && File(ksPath).exists()) {
                storeFile = File(ksPath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val ksPath = System.getenv("ANDROID_KEYSTORE_PATH")
            signingConfig = if (!ksPath.isNullOrBlank() && File(ksPath).exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/DEPENDENCIES"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Embedded Wireless ADB (mini-Shizuku interno, nessuna app esterna richiesta)
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("com.github.MuntashirAkon:sun-security-android:1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
}
