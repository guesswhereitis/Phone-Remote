plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Defaults baked into the build (can be changed in the app): -PrelayUrl=... -PrelayKey=...
// Without -P, they come from the project's .relay file (url=..., key=...).
val relayFile = rootProject.file(".relay")
val relayCfg: Map<String, String> = if (relayFile.exists())
    relayFile.readLines().mapNotNull { l -> l.split("=", limit = 2).takeIf { it.size == 2 }?.let { it[0].trim() to it[1].trim() } }.toMap()
    else emptyMap()
val relayUrl = (project.findProperty("relayUrl") as String?) ?: relayCfg["url"] ?: ""
val relayKey = (project.findProperty("relayKey") as String?) ?: relayCfg["key"] ?: ""
if (relayUrl.isEmpty() || relayKey.isEmpty()) logger.warn("WARNING: relay url/key are empty: the app will not connect until they are entered in it")

android {
    namespace = "dev.remote.phone"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.remote.phone"
        minSdk = 30
        targetSdk = 35
        versionCode = 24
        versionName = "0.8.9"
        buildConfigField("String", "RELAY_URL", "\"$relayUrl\"")
        buildConfigField("String", "RELAY_KEY", "\"$relayKey\"")
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { abortOnError = false; checkReleaseBuilds = false }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
