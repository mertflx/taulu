plugins {
    id("com.android.application")
}

android {
    namespace = "app.taulu.tv"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.taulu.tv"
        minSdk = 24          // Mi Box S: Android 9 (API 28)
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        // Arayüz artık uygulamanın kendi sunucusundan gelir; geliştirmede --es url ... ile PC'ye yönlendirilebilir
        buildConfigField("String", "DEFAULT_URL", "\"http://127.0.0.1:8787/\"")
        // Spotify PKCE (gizli anahtar yok). Kaynak: proje kökündeki .env (SPOTIFY_CLIENT_ID)
        val envFile = rootProject.file("../.env")
        val spotifyId = if (envFile.exists()) envFile.readLines()
            .firstOrNull { it.startsWith("SPOTIFY_CLIENT_ID=") }?.substringAfter("=")?.trim() ?: "" else ""
        buildConfigField("String", "SPOTIFY_CLIENT_ID", "\"$spotifyId\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Ev içi kullanım: debug anahtarıyla imzala, ayrı keystore gerekmesin
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addStaticSourceDirectory(
            layout.buildDirectory.dir("generated/uiAssets").get().asFile.path
        )
    }
}

dependencies {
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    // YouTube çerçevesine belge başında betik eklemek için (H.264'e zorlama → donanım çözücü)
    implementation("androidx.webkit:webkit:1.12.1")
}

// Repo'daki ui/ klasörünü APK'ya assets/ui/ olarak göm (her derlemede senkronize edilir)
val syncUiAssets = tasks.register<Sync>("syncUiAssets") {
    from(rootProject.file("../ui"))
    into(layout.buildDirectory.dir("generated/uiAssets/ui"))
}
tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("Assets")) dependsOn(syncUiAssets)
    else if (name.contains("lint", ignoreCase = true) && name != "syncUiAssets") mustRunAfter(syncUiAssets)
}
