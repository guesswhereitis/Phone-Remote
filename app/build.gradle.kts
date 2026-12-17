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

// Release signing comes from the gitignored .signing file (storeFile=, storePassword=, keyAlias=, keyPassword=)
// or the same names as -P properties / SIGNING_* environment variables. Without it the release build is unsigned.
val signingFile = rootProject.file(".signing")
val signingCfg: Map<String, String> = if (signingFile.exists())
    signingFile.readLines().mapNotNull { l -> l.split("=", limit = 2).takeIf { it.size == 2 }?.let { it[0].trim() to it[1].trim() } }.toMap()
    else emptyMap()
fun sign(name: String): String? = (project.findProperty(name) as String?) ?: signingCfg[name]
    ?: System.getenv("SIGNING_" + name.replace(Regex("([A-Z])"), "_$1").uppercase())

android {
    namespace = "dev.remote.phone"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.remote.phone"
        minSdk = 30
        targetSdk = 35
        versionCode = 26
        versionName = "0.9.1"
        buildConfigField("String", "RELAY_URL", "\"$relayUrl\"")
        buildConfigField("String", "RELAY_KEY", "\"$relayKey\"")
    }
    signingConfigs {
        val store = sign("storeFile")
        if (store != null) create("release") {
            storeFile = rootProject.file(store)
            storePassword = sign("storePassword")
            keyAlias = sign("keyAlias")
            keyPassword = sign("keyPassword")
        }
    }
    buildTypes {
        release {
            // A public build must not carry anyone's relay: the user enters their own in the app.
            // Pass -PbakeRelay=true to build in the .relay values anyway (for your own phone).
            if (project.findProperty("bakeRelay") != "true") {
                buildConfigField("String", "RELAY_URL", "\"\"")
                buildConfigField("String", "RELAY_KEY", "\"\"")
            }
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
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
