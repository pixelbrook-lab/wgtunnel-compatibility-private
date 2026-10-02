plugins {
 alias(libs.plugins.androidLibrary)
 id("dev.rikka.tools.refine") version "4.4.0"
}
android {
 namespace = "com.zaneschepke.shizukuserver"
 compileSdk = Constants.TARGET_SDK
 ndkVersion = "28.2.13676358"
 defaultConfig {
  minSdk = Constants.MIN_SDK
  consumerProguardFiles("consumer-rules.pro")
  ndk { abiFilters += "arm64-v8a" }
  externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_static" } }
 }
 buildFeatures { aidl = true }
 externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }
 testOptions { unitTests.isReturnDefaultValues = true }
 buildTypes { create("nightly") { initWith(getByName("release")) } }
}
dependencies {
 implementation("androidx.annotation:annotation:1.9.1")
 implementation(libs.androidx.core.ktx)
 implementation("com.google.code.gson:gson:2.13.1")
 implementation("dev.rikka.rikkax.parcelablelist:parcelablelist:2.0.1")
 implementation("dev.rikka.hidden:compat:4.4.0")
 compileOnly("dev.rikka.hidden:stub:4.4.0")
 testImplementation(libs.junit)
}
