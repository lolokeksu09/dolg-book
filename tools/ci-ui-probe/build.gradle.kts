plugins {
    id("com.android.application") version "8.10.1"
}
android {
    namespace = "dev.ventry.raschet.ci.uiprobe"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.ventry.raschet.ci.uiprobe"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}
