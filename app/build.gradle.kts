plugins {
    id("com.android.application")
}

android {
    namespace = "site.nexusclient"
    compileSdk = 35

    defaultConfig {
        applicationId = "site.nexusclient"
        minSdk = 23
        targetSdk = 28
        versionCode = 1
        versionName = "1.0.0"
    }
}
