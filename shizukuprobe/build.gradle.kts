plugins { alias(libs.plugins.android.application) }
android {
 namespace = "com.zaneschepke.shizukuprobe"
 compileSdk = Constants.TARGET_SDK
 defaultConfig { applicationId = "com.zaneschepke.shizukuprobe"; minSdk = 26; targetSdk = Constants.TARGET_SDK; versionCode = 1; versionName = "1.0" }
 buildFeatures { aidl = true }
}
dependencies { implementation(libs.shizuku.api); implementation(libs.shizuku.provider) }
