import java.util.Base64

plugins {
    id("com.android.application")
}

val releaseKeystoreBase64 = providers.environmentVariable("NEXUS_KEYSTORE_BASE64").orNull
val releaseStorePassword = providers.environmentVariable("NEXUS_KEYSTORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("NEXUS_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("NEXUS_KEY_PASSWORD").orNull

val hasReleaseSigning = listOf(
    releaseKeystoreBase64,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword
).all { !it.isNullOrBlank() }

val releaseKeystoreFile = layout.buildDirectory.file("secure-signing/nexus-release.jks")

if (hasReleaseSigning) {
    val keystoreFile = releaseKeystoreFile.get().asFile
    keystoreFile.parentFile.mkdirs()
    if (!keystoreFile.exists()) {
        keystoreFile.writeBytes(Base64.getMimeDecoder().decode(releaseKeystoreBase64!!))
    }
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
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
        }
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseKeystoreFile.get().asFile
                storePassword = releaseStorePassword!!
                keyAlias = releaseKeyAlias!!
                keyPassword = releaseKeyPassword!!
            }
        }
    }

    buildTypes {
        getByName("release") {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
        }
    }
}

dependencies {
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
