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
        versionCode = 1
        versionName = "0.1.0"
        // SHA-256 (hex, no colons) of the signing certificate OffroadPlan is released with. Empty refuses every caller.
        buildConfigField("String", "OFFROADPLAN_CERT_SHA256", "\"${providers.gradleProperty("bridge.offroadplanCert").orNull.orEmpty()}\"")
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
