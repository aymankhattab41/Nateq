plugins {
    alias(libs.plugins.android.dynamic.feature)
}

android {
    namespace = "com.aymankhattab.nateq.neural"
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
            excludes += listOf(
                "**/libMicrosoft.CognitiveServices.Speech" +
                    ".extension.embedded.sr*.so",
                "**/libMicrosoft.CognitiveServices.Speech" +
                    ".extension.kws*.so"
            )
        }
    }
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    implementation(project(":app"))
    implementation(project(":core:common"))
    implementation(project(":core:engine"))
    implementation(project(":core:data"))
    implementation(project(":core:audio"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(
        "com.microsoft.cognitiveservices.speech:client-sdk-embedded:1.51.2"
    ) {
        exclude(group = "com.azure", module = "azure-core")
        exclude(group = "com.azure", module = "azure-json")
        exclude(group = "com.azure", module = "azure-xml")
    }
}
