plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose)
}

android {
    namespace = "org.ffp.mobile.updates"
    compileSdk = 37
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val origin = providers.gradleProperty("updateOrigin").orElse("https://mobile-api.ffpja.org/updates").get()
        require(Regex("https://[A-Za-z0-9.-]+(:[0-9]+)?(/[A-Za-z0-9_-]+)*").matches(origin))
        buildConfigField("String","ORIGIN","\"$origin\"")
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation(libs.okhttp)
    implementation(libs.coroutines)
    implementation(libs.activity)
    implementation(libs.lifecycle.compose)
    implementation(libs.lifecycle.viewmodel)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material)
    testImplementation(libs.junit)
    implementation(libs.retrofit.gson)
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}