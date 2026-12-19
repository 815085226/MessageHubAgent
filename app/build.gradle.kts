plugins {
    id("com.android.application") version "9.0.1"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10"
}

// Legacy updaters require a numeric versionName and the existing package/signature.
val storageTest = providers.gradleProperty("storageTest").orNull == "true"

android {
    namespace = "com.gavinsilas.messagehub.agent"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.gavinsilas.messagehub.agent"
        minSdk = 26
        targetSdk = 36
        versionCode = if (storageTest) 32 else 31
        versionName = if (storageTest) "0.4.15" else "0.4.14"
        buildConfigField("boolean", "STORAGE_TEST", storageTest.toString())
        manifestPlaceholders["agentLabel"] = if (storageTest) "Message Hub Agent TEST" else "@string/app_name"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
