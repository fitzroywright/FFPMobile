plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
}

android {
    namespace = "org.ffp.mobile.auth"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.getByName("debug").assets.srcDir(layout.buildDirectory.dir("mock-tls-assets").get().asFile)
}

dependencies {
    debugImplementation(libs.okhttp)
    implementation(project(":core-network"))
    implementation(project(":core-database"))
    implementation(project(":core-sync"))
    implementation(project(":core-security"))
    implementation(libs.retrofit)
    implementation(libs.retrofit.gson)
    testImplementation(libs.junit)
    implementation(libs.coroutines)
    implementation(libs.hilt)
    ksp(libs.hilt.compiler)
}
