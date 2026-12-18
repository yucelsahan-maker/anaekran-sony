plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.example.iptvplayer"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.example.iptvplayer"
        minSdk = 21
        targetSdk = 34
        // Her derlemede artan surum numarasi: ustune kurma (guncelleme) icin gerekli
        versionCode = 100 + (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0)
        versionName = "2.0"
    }
    // Sabit imza: her derleme ayni imzayla cikar, boylece uygulama ustune guncellenir
    signingConfigs {
        getByName("debug") {
            storeFile = file("metehan.keystore")
            storePassword = "metehan123"
            keyAlias = "metehan"
            keyPassword = "metehan123"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.3.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
