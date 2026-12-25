plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.xort486max.momenttimer"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.xort486max.momenttimer"
        minSdk = 26
        targetSdk = 34
        versionCode = 34
        versionName = "0.34"
    }

    signingConfigs {
        create("release") {
            val ksPath = System.getenv("MOMENT_KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("MOMENT_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("MOMENT_KEY_ALIAS")
                keyPassword = System.getenv("MOMENT_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val ksPath = System.getenv("MOMENT_KEYSTORE_PATH")
            signingConfig = if (!ksPath.isNullOrBlank()) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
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
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.12.1")
    // v0.33: Google 로그인을 Chrome Custom Tabs로 열고 딥링크로 앱에 돌아온다
    implementation("androidx.browser:browser:1.8.0")
}

// 웹 앱 파일을 assets/www 로 복사해 오프라인에서도 그대로 열리게 한다 (GitHub Pages와 같은 파일)
val copyWebAssets = tasks.register<Copy>("copyWebAssets") {
    val repoRoot = rootProject.projectDir.parentFile
    from(repoRoot) {
        include(
            "index.html", "privacy.html", "manifest.webmanifest", "sw.js", "robots.txt", "sitemap.xml",
            "icon-192.png", "icon-512.png", "apple-touch-icon.png", "og-image.png"
        )
    }
    into(layout.projectDirectory.dir("src/main/assets/www"))
}

tasks.named("preBuild") {
    dependsOn(copyWebAssets)
}
