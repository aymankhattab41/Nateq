plugins {
    alias(libs.plugins.android.dynamic.feature)
}

android {
    namespace = "com.aymankhattab.nateq.ocr"
    compileSdk = 37

    defaultConfig {
        minSdk = 24
        proguardFiles("proguard-rules.pro")
    }

    buildTypes {
        release {
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlin {
        jvmToolchain(21)
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    implementation(project(":app"))
    implementation(project(":core:common"))
    implementation(project(":core:data"))
    implementation(project(":core:audio"))
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.9.0")
}
