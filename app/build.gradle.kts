import java.net.URI

plugins { id("com.android.application") }
val apiEndpoint = providers.gradleProperty("apiBaseUrl").orElse("").get().trimEnd('/')
if (apiEndpoint.isNotEmpty()) {
    val endpointUri = URI(apiEndpoint)
    require(endpointUri.scheme == "https" && endpointUri.host != null && endpointUri.userInfo == null && endpointUri.query == null && endpointUri.fragment == null) { "apiBaseUrl must be an HTTPS URL without credentials, query, or fragment" }
}
android {
    namespace = "ru.nikonov.klyuch"
    compileSdk { version = release(36) { minorApiLevel = 1 } }
    buildToolsVersion = "36.1.0"
    defaultConfig {
        applicationId = "ru.nikonov.klyuch"
        minSdk = 26
        targetSdk = 36
        versionCode = 4
        versionName = "0.2.0"
        testInstrumentationRunner = "ru.nikonov.klyuch.SmokeInstrumentation"
        buildConfigField("String", "API_BASE_URL", "\"" + apiEndpoint.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
    }
    buildFeatures { buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildTypes { getByName("debug") { signingConfig = signingConfigs.getByName("debug").apply { storeFile = rootProject.file(".build/debug.keystore") } } }
}
