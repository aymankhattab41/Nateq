pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven {
            url = uri("https://jitpack.io")
        }
    }
}

rootProject.name = "Nateq"

// البند 4 — التفكيك إلى وحدات معيارية: الوحدات تُنشأ تدرّجياً والملفات
// تُنقل إليها بالأولوية المعمارية (common ← engine ← data ← audio ←
// feature:settings ← app) مع بقاء التطبيق كلّه قابلاً للبناء في كل مرحلة.
include(":app")
include(":core:common")
include(":core:engine")
include(":core:audio")
include(":core:data")
include(":feature:settings")
// وحدة المحرك العصبي عند الطلب (Dynamic Feature Module)
include(":neural_engine")
project(":neural_engine").projectDir = file("neural-engine")
// وحدة محرك Vocalizer عند الطلب (Dynamic Feature Module)
include(":vocalizer_engine")
project(":vocalizer_engine").projectDir = file("vocalizer-engine")
// وحدة محرك Acapela عند الطلب (Dynamic Feature Module)
include(":acapela_engine")
project(":acapela_engine").projectDir = file("acapela-engine")
// وحدة التعرّف الضوئي على الصور عند الطلب (Dynamic Feature Module)
include(":ocr")
// وحدة Baseline Profile (Macrobenchmark) — بند د.6.1
include(":baselineprofile")
