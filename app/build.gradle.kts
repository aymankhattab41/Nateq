import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt.android)
}

// بيانات مفتاح التوقيع تُقرأ من key.properties (مُستثنى من git، لا يُرفع).
// إن لم يجد الملف أو كان ناقصاً يفشل بناء release بخطأ واضح («لم تُضبط كلمة
// مرور المخزن») بدل التراجع الصامت إلى توقيع debug الذي يجعل الـ APK غير قابل
// للنشر — بينما يبقى بناء debug غير مؤثر بالكامل.
val keyProperties = Properties().apply {
    val f = rootProject.file("key.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.aymankhattab.nateq"
    // أندرويد 17 = API 37 (المنصة المستهدفة بالتحديث الأخير)
    compileSdk = 37
    dynamicFeatures += setOf(
        ":neural_engine",
        ":vocalizer_engine",
        ":acapela_engine",
        ":ocr"
    )

    val targetAbi = providers.gradleProperty("targetAbi").orNull
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
    val isBundleRequest = gradle.startParameter.taskNames.any {
        it.contains("bundle", ignoreCase = true)
    }
    val effectiveAssembleAbi = targetAbi ?: if (isBundleRequest) {
        null
    } else {
        "arm64-v8a"
    }

    defaultConfig {
        applicationId = "com.aymankhattab.nateq"
        // أندرويد 7.0 = API 24 (الحد الأدنى المطلوب في الخطة)
        minSdk = 24
        // أندرويد 17 = API 37: أحدث نسخة مثبّتة محلياً وهدف التوافق الحالي
        targetSdk = 37
        versionCode = 10814
        versionName = "1.6.214"
        // ع٤٢-1: دعم معماريتَي 64-بت (arm64-v8a) و32-بت (armeabi-v7a) فقط
        // وإيقاف الحزمة الشاملة نهائياً: كل بناء APK يستهدف معمارية واحدة فقط.
        ndk {
            if (effectiveAssembleAbi != null) {
                abiFilters.add(effectiveAssembleAbi)
            } else {
                abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a"))
            }
        }
        // مشغّل الاختبارات المدمجة على الأجهزة (بند 6#7).
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    splits {
        abi {
            // مع dynamicFeatures في AGP 9، تفعيل isEnable=true يكسر ربط
            // موارد الوحدات الديناميكية؛ لذا تُحصر المعماريات عبر -PtargetAbi
            // مع إبقاء المعماريتين وإيقاف الحزمة الشاملة صراحةً هنا.
            isEnable = false
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file(keyProperties.getProperty("storeFile") ?: "key/nateq.jks")
            storePassword = keyProperties.getProperty("storePassword")
            keyAlias = keyProperties.getProperty("keyAlias")
            keyPassword = keyProperties.getProperty("keyPassword")
            enableV1Signing = true
            enableV2Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true // لتقليل حجم الـ APK قدر الإمكان
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // الدائم: توقيع release من الـ keystore فقط. نقص بياناته = فشل
            // صريح في البناء (لا debug fallback أبداً — غير قابل للنشر).
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    // AGP 9 دمج Kotlin: يُضبط جذر الأداة (JDK 17) وأسماء الأهداف معاً
    // (النطم kotlinOptions القديم أُزيل من DSL).
    kotlin {
        jvmToolchain(21)
    }

    androidResources {
        noCompress += listOf("xmf", "dat", "hdr")
    }

    buildFeatures {
        viewBinding = true
    }

    // extractNativeLibs يُضبط من DSL لا من المانيفست (تحذير AGP:
    // «should not be specified in this source AndroidManifest.xml»).
    // ع٤٠-14 — useLegacyPackaging = false: تبقى المكتبات الأصلية غير
    // مضغوطة داخل الـAPK وتُحمَّل منه مباشرة (بلا فكّ عند التثبيت) فأصغر
    // حجم تثبيت وأسرع إقلاع، مقابل تنزيل أكبر (~21.6MB بدل ~13.9MB).
    packaging {
        jniLibs {
            useLegacyPackaging = false
            // خفض وزن التطبيق: استبعاد مكتبات التعرّف الصوتي المدمج
            // (embedded.sr) والكلمة المنبّهة (kws) — لا يستخدمهما ناطق
            // إطلاقاً؛ سلسلة التخليق المدمج تحتاج onnxruntime فقط.
            // الفحص ELF أكّد أن embedded.tts.runtime لا يعتمد عليهما.
            // التوفير ≈ 11.95 MB لكل معمارية.
            excludes += listOf(
                "**/libMicrosoft.CognitiveServices.Speech" +
                    ".extension.embedded.sr*.so",
                "**/libMicrosoft.CognitiveServices.Speech" +
                    ".extension.kws*.so"
            )
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
            all { testTask ->
                testTask.maxHeapSize = "3072m"
                testTask.jvmArgs(
                    "-Xmx3072m",
                    "--add-opens=java.base/java.lang=ALL-UNNAMED",
                    "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED"
                )
            }
        }
    }
}

// إعادة تسمية مخرجات APK بمسمى ناطق (عربي/عام أو معمارية محددة via -PtargetAbi)
val targetAbiForName = providers.gradleProperty("targetAbi").orNull
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
androidComponents {
    onVariants(androidComponents.selector().withBuildType("release")) {
        variant ->
        variant.outputs.forEach { output ->
            val abiId = output.filters.firstOrNull {
                it.filterType ==
                    com.android.build.api.variant.FilterConfiguration.FilterType.ABI
            }?.identifier
            val resolvedAbi = targetAbiForName ?: abiId ?: "arm64-v8a"
            output.outputFileName.set("nateq-$resolvedAbi.apk")
        }
    }
}

// ع٤٢-3: تحقق محاذاة مكتبات arm64 الجاهزة قبل بناء APK — تحذير فقط.
tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(":core:audio:verifyArm64SoAlignment")
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    // البند 4 — الوحدات التي تفكّك إليها :app شفرة المصدر تدرّجياً:
    // تتبنى :app كل الوحدات وتوزّع الشفرة عليها لاحقاً (تبقى الملفات في
    // مكانها الحالي حتى تُنقل بالكامل في مراحل لاحقة).
    implementation(project(":core:common"))
    implementation(project(":core:engine"))
    implementation(project(":core:audio"))
    implementation(project(":core:data"))
    implementation(project(":feature:settings"))
    implementation(libs.play.feature.delivery)

    // خفيفة الوزن ومقصودة - لا تستخدم SDKs ضخمة من كل شركة، بل REST مباشر
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.material) // مكونات واجهة متوافقة مع TalkBack افتراضيًا
    // مثبت ملف الأداء (بند 6#6): يطبّق BaseProfile عند التثبيت
    // ليستفيد ART من الترجمة قبل التشغيل لأسرع إقلاع وواجهة.
    implementation(libs.androidx.profileinstaller)
    // تشفير مفاتيح الـ API (EncryptedSharedPreferences + Android Keystore).
    // نُبقي على alpha06 لأنها آخر نسخة فيها API مشفّر يعمل عبر minSdk 24 دون
    // ComponentFactory/تطبيق DenyList فك جذر؛ الأنساق الأحدث (stable المعلنة
    // كـ 1.1.0 غير نازلة) تعتمد معيّنات مختلفة. التخزين عندنا مؤقت/محلي فقط
    // ولا يجوز ترقية عشوائية تُقلب صيغة التخزين وتكسر مفاتيح المستخدمين.
    implementation(libs.androidx.security.crypto)

    // Gson للـ serialization في PronunciationDictionary (النسخ الاحتياطي للقاموس)
    implementation(libs.gson)

    // كوروتينز لإدارة الطلبات غير المتزامنة بدون تجميد الخدمة
    implementation(libs.kotlinx.coroutines.android)

    // حقن التبعيات (Hilt) + ViewModel لحوكمة الشاشات وتفكيك الفصيل الكبير
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.navigation.fragment)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.fragment.ktx)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
    // اختبارات الأجهزة المدمجة (بند 6#7): Espresso + runner + rules.
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.espresso.core)
}
