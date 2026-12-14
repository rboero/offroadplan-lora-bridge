plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.protobuf)
}

android {
    namespace = "com.offroadplan.lorabridge"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.offroadplan.lorabridge"
        minSdk = 26
        targetSdk = 36
        versionCode = 4
        versionName = "0.1.3"
        // SHA-256 (hex, no colons) of the signing certificate OffroadPlan is released with. Empty refuses every caller.
        buildConfigField("String", "OFFROADPLAN_CERT_SHA256", "\"${providers.gradleProperty("bridge.offroadplanCert").orNull.orEmpty()}\"")
    }
    // The release key (the bridge's own, never OffroadPlan's), read from the builder's ~/.gradle/gradle.properties:
    // BRIDGE_KEYSTORE (path) and BRIDGE_KEYSTORE_PASSWORD; the alias is lorabridge and the key shares the store's password
    // unless BRIDGE_KEY_ALIAS / BRIDGE_KEY_PASSWORD say otherwise. Without them a release build stays unsigned.
    val keystorePath = providers.gradleProperty("BRIDGE_KEYSTORE").orNull
    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = providers.gradleProperty("BRIDGE_KEYSTORE_PASSWORD").get()
                keyAlias = providers.gradleProperty("BRIDGE_KEY_ALIAS").orNull ?: "lorabridge"
                keyPassword = providers.gradleProperty("BRIDGE_KEY_PASSWORD").orNull ?: providers.gradleProperty("BRIDGE_KEYSTORE_PASSWORD").get()
            }
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = false
        }
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

protobuf {
    protoc { artifact = libs.protoc.get().toString() }
    generateProtoTasks { all().forEach { task -> task.builtins { create("java") { option("lite") } } } }
}

dependencies {
    implementation(libs.protobuf.javalite)
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit4)
}
