buildscript {
    repositories { google(); mavenCentral() }
    dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21") }
}
plugins { id("com.android.application") version "9.5.3" }

val ci = System.getenv("GITHUB_ACTIONS") == "true" &&
    System.getenv("GITHUB_EVENT_NAME") == "workflow_dispatch" &&
    System.getenv("RUNNER_ENVIRONMENT") == "github-hosted"
val pin = if (ci) providers.gradleProperty("walletCertificate").get() else ""
require(!ci || Regex("[a-f0-9]{64}").matches(pin))

android {
    namespace = "org.siros.test.authenticator"
    compileSdk = 37
    compileSdkMinor = 2
    defaultConfig {
        applicationId = "org.siros.test.authenticator"
        minSdk = 37
        targetSdk = 37
        versionCode = 1
        versionName = "1"
        buildConfigField("String", "WALLET_CERT", "\"${pin}\"")
        buildConfigField("long", "BUILT_AT", "${System.currentTimeMillis()}L")
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
androidComponents.beforeVariants(androidComponents.selector().withBuildType("release")) { it.enable = false }

dependencies {
    implementation("androidx.credentials:credentials:1.7.0-alpha03")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.upokecenter:cbor:4.5.6")
}
