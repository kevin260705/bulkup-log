import java.util.Properties

plugins {
    id("com.android.application")
}

android {
    namespace = "com.kevin.bulkuplog"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.kevin.bulkuplog"
        minSdk = 26
        targetSdk = 37
        versionCode = 7
        versionName = "1.6"
    }

    signingConfigs {
        create("personal") {
            val props = Properties().apply {
                rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
            }
            storeFile = rootProject.file(props.getProperty("storeFile", "personal.jks"))
            storePassword = props.getProperty("storePassword")
            keyAlias = props.getProperty("keyAlias")
            keyPassword = props.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("personal")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.activity:activity-ktx:1.13.0")
}
