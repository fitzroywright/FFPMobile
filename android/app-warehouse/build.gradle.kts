import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

val releases = Properties().apply {
    rootProject.file("releases.properties").inputStream().use { load(it) }
}
android {
    namespace = "org.ffp.mobile.warehouse"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
        applicationId = "org.ffp.mobile.warehouse"
        targetSdk = 37
        val id = requireNotNull(applicationId).substringAfterLast('.')
        versionCode = releases.getProperty("$id.code").toInt()
        versionName = releases.getProperty("$id.name")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
}

dependencies {
    implementation(project(":feature-warehouse"))
    implementation(project(":core-sync"))
    implementation(project(":core-security"))
    implementation(project(":core-network"))
    implementation(libs.activity)
    implementation(libs.hilt)
    ksp(libs.hilt.compiler)
}
