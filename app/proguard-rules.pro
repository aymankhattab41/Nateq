# ============================================================
#  قواعد تشفير وتحصين كود Lord TTS ضد الهندسة العكسية
#  (ProGuard / R8) — تُستخدم في كل build من نوع release
# ============================================================

# ضغط أكواد الأصناف وربطها (هل يجب)، الاحتفاظ بمعلومات السطر/الملف
-keepattributes Signature
-keepattributes *Annotation*
# بعد: أرقام الأسطر نامية مفيدة لتتبع تقارير الانهيار الواردة من المستخدمين
# (مع mapping.txt يُفكّك أي خطأ). اسم الملف يُستبدل بثابت قصير حفاظاً على سمة
# الإبهار دون إضاعة مكانية stack trace.
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile

# لا تُعدد الأصناف المطلوب لمفتاحها أبداً؛ فهذا يزيد صعوبة الفهم
-allowaccessmodification
# ملحوظة: أُزيلت «-mergeinterfacesaggressively» لأنها بند متقادم في R8 يدمج
# الواجهات ذات التنفيذ الواحد (مثل AnnouncementAppContext في NateqApplication)
# فيكسّر التحويل الصريح (as) المستخدم في المستقبلات بـ ClassCastException
# في نسخة release — بقاعدة النشر القائلة: لا قواعد R8 جائرة على حقن Hilt.

# أُزيلت `-repackageclasses ''` لمنع R8 من تسطيح أسماء الأصناف المساعدة
# واللامبدا إلى حزمة الجذر عبر base.apk ووحدة neural-engine فتتصادم
# بأسماء قصيرة متطابقة مثل qt0/xt0 عند التحميل الديناميكي.

# ============================================================
#  قواعد keep الضرورية (كي لا ينكسر التطبيق أو اتصالات النظام)
# ============================================================

# مكونات النظام المدرجة في Manifest يجب أن تبقى بأسمائها كما هي،
# لأن النظام ينشئها بهذه الأسماء (بقية الأصناف تُشفّر وتُعبّب بحرية).
# (يضيف AGP الـ keep تلقائياً لمكونات الـ Manifest؛ هذه صراحة وقايةً مستقبلية)
-keep public class com.aymankhattab.nateq.NateqApplication
-keep public class com.aymankhattab.nateq.core.audio.engine.NateqTtsService
-keep public class com.aymankhattab.nateq.settings.SettingsActivity
-keep public class com.aymankhattab.nateq.settings.CheckTtsDataActivity
-keep public class com.aymankhattab.nateq.settings.GetSampleTextActivity
-keep public class com.aymankhattab.nateq.settings.FirstRunSetupActivity
# مكونات الإعلانات والخدمات المدرجة في Manifest
-keep public class com.aymankhattab.nateq.core.audio.announcement.AnnouncementBootReceiver
-keep public class com.aymankhattab.nateq.core.audio.announcement.AnnouncementSchedulerService
-keep public class com.aymankhattab.nateq.core.audio.announcement.BatteryAnnouncementReceiver
-keep public class com.aymankhattab.nateq.core.audio.announcement.CallerAnnouncementReceiver
-keep public class com.aymankhattab.nateq.core.audio.announcement.CallerScreeningService
-keep public class com.aymankhattab.nateq.core.audio.announcement.NateqNotificationListener
-keep public class com.aymankhattab.nateq.core.audio.announcement.SmsReadingReceiver
-keep public class com.aymankhattab.nateq.core.audio.announcement.TimeAlarmReceiver
-keep public class com.aymankhattab.nateq.core.audio.enginehost.EmbeddedEngineHostService
-keep class com.aymankhattab.nateq.core.audio.announcement.AnnouncementAppContext { *; }

# المكونات المنشأة خارج حزمة receivers — مذكورة في Manifest
-keep public class com.aymankhattab.nateq.settings.AnnouncementTileService

# خدمة المحرك TTS + واجهات TextToSpeechService وخدمة المضيف AIDL
-keep public class * extends android.speech.tts.TextToSpeechService {
    public void onCreate();
    public void onDestroy();
    protected int onIsLanguageAvailable(java.lang.String, java.lang.String, java.lang.String);
    protected java.lang.String[] onGetLanguage();
    protected int onLoadLanguage(java.lang.String, java.lang.String, java.lang.String);
    protected void onStop();
    protected void onSynthesizeText(android.speech.tts.SynthesisRequest, android.speech.tts.SynthesisCallback);
    protected java.util.List onGetVoices();
    protected int onIsValidVoiceName(java.lang.String);
    protected int onLoadVoice(java.lang.String);
    protected java.lang.String onGetDefaultVoiceNameFor(java.lang.String, java.lang.String, java.lang.String);
}
-keep class com.aymankhattab.nateq.core.audio.engine.NateqTtsService { *; }
-keep class com.aymankhattab.nateq.core.audio.enginehost.IEmbeddedEngineHost { *; }
-keep class com.aymankhattab.nateq.core.audio.enginehost.IEmbeddedEngineHost$Stub { *; }

# الوصول عبر انعكاس من أطراف المساعدة (AccessibilityService)
-keep class * extends android.accessibilityservice.AccessibilityService { *; }

# ============================================================
#  مكتبات JNI: تصل لفئاتها وحقولها بالاسم — ممنوع التغيير أو الحذف
# ============================================================
# محرّك Vocalizer الأصلي (libNuanceVocalizer.so)
-keep class com.nuance.android.vocalizer.** { *; }
# محرّك Acapela الأصلي (libttsacattsandroidextended.so وlibacattsandroid.so)
-keep class com.acapelagroup.android.tts.** { *; }
# حارس fdsan الأصلي (libnateqfdsan.so)
-keep class com.aymankhattab.nateq.core.audio.enginehost.NativeFdsanGuard {
    private native void disableFdsan();
}
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}

# حافظ على أصناف تمثل جافا الثوابت/Parcelable/native للسلامة
-keep class * implements android.os.Parcelable { *; }
-keepclassmembers class * implements java.io.Serializable { *; }
-keepclassmembers enum * { *; }

# Gson: يجب الحفاظ على التوقيعات العامة (generic) لأن R8 يزيلها
# فيفقد TypeToken وسم_TYPE ويرمي IllegalStateException عند استعادة الحالة
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken { *; }
-keepclassmembers class * extends com.google.gson.reflect.TypeToken { *; }

# GsonTypes: البنّاء اليدوي لكائنات ParameterizedType (Map<String, X>) —
# يعتمد Gson عليها انعكاسياً (getRawType/getActualTypeArguments)، فلو شُفّر
# اسمها أو أعضاؤها فشل فكّ JSON وفسدت التفضيلات المحفوظة على الجاهز.
-keep class com.aymankhattab.nateq.core.common.json.GsonTypes { *; }
-keep class com.aymankhattab.nateq.core.common.json.ParameterizedTypes { *; }

# ============================================================
#  Hilt / Dagger — المكوّنات والأصناف المولّدة لا تُعاد تسميتها
# ============================================================
# Hilt يجمع المكوّنات (Components) عند الإقلاع عبر انعكاس على أسماء
# الأصناف المولّدة (Dagger*_HiltComponents_*). إعادة التسمية تكسر الحقن
# وتفشل الشاشات/الخدمات بلا رسالة واضحة.
-keep @dagger.hilt.android.HiltAndroidApp class * { *; }
-keep @dagger.hilt.android.AndroidEntryPoint class * { *; }
-keep @dagger.hilt.android.lifecycle.HiltViewModel class * {
    <init>(...);
}
-keep class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}
-keep class * extends dagger.hilt.internal.GeneratedComponent { *; }
-keep class * extends dagger.hilt.internal.GeneratedComponentManager { *; }
-keep class com.aymankhattab.nateq.Hilt_* { *; }
-keep class com.aymankhattab.nateq.**.Hilt_* { *; }
-keep class com.aymankhattab.nateq.**Dagger*_HiltComponents_* { *; }
-keep class com.aymankhattab.nateq.**_HiltModules* { *; }
-keep class com.aymankhattab.nateq.**_GeneratedInjector { *; }
-keep class com.aymankhattab.nateq.**_MembersInjector { *; }
-keepclassmembers class * {
    @dagger.hilt.android.scopes.* <methods>;
}

# تفضيلات التحويل لكل لغة (LanguageSpeechPrefs): تتسلسل/تتجزأ عبر Gson انعكاسياً
# من SharedPreferences، فلو شُفّر اسمها أو حقولها انكسرت JSON المحفوظة (قراءة فارغة).
# ثبّتها كما هي: الحقول (engine/voiceName/rate/pitch/volume) هي مفاتيح JSON ذاتها.
-keep class com.aymankhattab.nateq.engine.LanguageSpeechPrefs { *; }

# بند الأوامر د.2: قاموس النطق يسلسل كل بياناته عبر مظلة JSON الموحدة (NateqJson)
# كخريطة Map<String,String> بلا أصناف نماذج بذاتها (مفاتيح القاموس نصوص مستخدمين)
# — تُثبَّت المظلة وبنّايات الأنواع المركّبة لئلا يفقدهما R8 فتُصدر/تُستورد
# القاموس مشوهاً في release: (الأنواع المركّبة تُحفظ أعلاه — GsonTypes/ParameterizedTypes)
-keep class com.aymankhattab.nateq.util.NateqJson { *; }

# بند الأوامر د.2: أُزيلت «-keepattributes XmlAttribute» (سمة غير قياسية
# عديمة الأثر لدى R8) — بقيت XmlAttribute قياسية في `XmlPullParser` وحدها.

# Tink / security-crypto: نستغني عن حفظ حزمة Tink كاملة (كانت تحفظ 2.13MB من
# مفاتيح jwt/signature/hybrid غير المستخدمة) ونكتفي بقاعدة ProtobufLite اللازمة
# لفك تسلسل EncryptedSharedPreferences وMasterKey بأمان تحت R8 full mode.
-keepclassmembers class * extends com.google.crypto.tink.shaded.protobuf.GeneratedMessageLite {
    <fields>;
}
-dontwarn com.google.crypto.tink.**
-dontwarn org.conscrypt.**

# ============================================================
#  إزالة تحذيرات لا فائدة منها
# ============================================================
-dontwarn com.google.android.gms.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn javax.annotation.concurrent.**

# ============================================================
#  إزالة سجلات التشخيص (Log) من نسخة release —
#  تُزال v/d/i بالكامل؛ w/e تبقى للأخطاء الفعلية فقط (بلا نصوص محتوى)
# ============================================================
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# ============================================================
#  حماية كوروتينات Kotlin (الحد الأدنى الدفاعي)
# ============================================================
# Dispatchers.Main على أندرويد يُحمَّل عبر ServiceLoader بالبحث في
# META-INF/services عن مزوّد MainDispatcherFactory. لو شفّر R8 أسماء
# هذه الفئات، عاد Dispatchers.Main null أو فشل التحميل وسقطت كل مهام
# الخلفية. يُحفظ المزوّدون وأصناف الـ Dispatchers الحرجية بأسمائها
# (لا يُحفظ كل الكوروتينات — فالقواعد الرسمية المضمّنة تفي بالباقي).
-keep class kotlinx.coroutines.internal.MainDispatcherFactory { *; }
-keep class kotlinx.coroutines.android.HandlerContext { *; }
-keep class * implements kotlinx.coroutines.internal.MainDispatcherFactory { *; }
-keepnames class kotlinx.coroutines.CoroutineDispatcher { *; }

# يمكنك إضافة -keep لأي مزود صوت جديد تضيفه مستقبلاً هنا

# ============================================================
#  حماية Play Integrity
# ============================================================
-keep class com.google.android.play.integrity.** { *; }
-dontwarn com.google.android.play.integrity.**

# ============================================================
#  حماية AppIntegrity (السلاسل/الثوابت/الأسماء)
# ============================================================
-keep class com.aymankhattab.nateq.AppIntegrity { *; }

# ============================================================
#  وحدة المحرك العصبي عند الطلب (:neural-engine)
# ============================================================
-keep class com.aymankhattab.nateq.neural.** { *; }
-keepclassmembers class com.aymankhattab.nateq.neural.** { <init>(...); }
-keep class com.aymankhattab.nateq.neural.**$* { *; }
-keepnames class com.aymankhattab.nateq.neural.**
-keep class com.microsoft.cognitiveservices.** { *; }
-dontwarn com.microsoft.cognitiveservices.**
-dontwarn com.azure.**
-keep class com.aymankhattab.nateq.core.audio.enginehost.HostEngineSession { *; }
-keepclassmembers class com.aymankhattab.nateq.core.audio.enginehost.HostEngineSession { <init>(...); }
-keep class com.aymankhattab.nateq.core.audio.enginehost.HostResult { *; }
-keepclassmembers class com.aymankhattab.nateq.core.audio.enginehost.HostResult { <init>(...); }
-keep class com.aymankhattab.nateq.core.audio.enginehost.SpeakRequest { *; }
-keepclassmembers class com.aymankhattab.nateq.core.audio.enginehost.SpeakRequest { <init>(...); }
-keep class com.aymankhattab.nateq.core.audio.enginehost.PcmSink { *; }
-keepclassmembers class com.aymankhattab.nateq.core.audio.enginehost.PcmSink { <init>(...); }
-keep class com.aymankhattab.nateq.core.audio.providers.NeuralEngineSessionFactory { *; }
-keepclassmembers class com.aymankhattab.nateq.core.audio.providers.NeuralEngineSessionFactory { <init>(...); }
-keep class com.aymankhattab.nateq.core.audio.enginehost.HostProtocol { *; }
-keep class com.aymankhattab.nateq.core.audio.enginehost.HostLog { *; }
-keep class com.aymankhattab.nateq.core.audio.enginehost.HostWarmStatusRegistry { *; }
-keep class com.aymankhattab.nateq.core.audio.enginehost.HostWarmStatusRegistry$* { *; }
-keep class com.aymankhattab.nateq.core.audio.enginehost.MicrosoftLicenseExtractor { *; }
-keep class com.aymankhattab.nateq.core.audio.enginehost.MicrosoftSsml { *; }
-keep class com.aymankhattab.nateq.core.audio.engine.EnginePerformanceCounters { *; }
-keep class com.aymankhattab.nateq.core.audio.engine.EnginePerformanceCounters$* { *; }
-keep class com.aymankhattab.nateq.core.audio.providers.NeuralEngine* { *; }
-keep class com.aymankhattab.nateq.core.audio.providers.DynamicModule* { *; }
-keep class com.aymankhattab.nateq.core.audio.providers.VocalizerModule* { *; }
-keep class com.aymankhattab.nateq.core.audio.providers.AcapelaModule* { *; }
-keep class com.aymankhattab.nateq.core.audio.providers.MicrosoftModelCatalog { *; }
-keep class com.aymankhattab.nateq.core.audio.providers.MicrosoftModelCatalog$* { *; }
-keep class com.aymankhattab.nateq.core.audio.providers.MicrosoftCatalogItem { *; }
-keep class com.aymankhattab.nateq.core.audio.providers.MicrosoftVoiceManifest { *; }
-keep class com.aymankhattab.nateq.core.audio.providers.MicrosoftVoiceRepository { *; }
-keep class com.aymankhattab.nateq.core.audio.providers.MicrosoftVoiceRepository$* { *; }

# ============================================================
#  وحدة التعرف الضوئي عند الطلب (:ocr)
# ============================================================
-keep class com.aymankhattab.nateq.core.audio.accessibility.OcrRecognizer { *; }
-keep class com.aymankhattab.nateq.ocr.** { *; }
-keep class com.googlecode.tesseract.android.** { *; }
-keep class com.googlecode.leptonica.android.** { *; }

# ============================================================
#  تشفير إضافي للسلاسل الحساسة (اختياري، عبر R8 string encryption)
# ============================================================
# ملاحظة: R8 لا يدعم تشفير السلاسل مدمجاً — يعتمد على ProGuard commercial.
# البديل المجاني: تشفير يدوي (xor/base64) في الكود (AppIntegrity يفعل ذلك).

# ============================================================
#  إزالة StackTrace من النسخ غير release — لا يُنشر
# ============================================================
# (يُطبق فقط عند بناء Release — القواعد أعلاه تعمل دائماً)

# يمكنك إضافة -keep لأي مزود صوت جديد تضيفه مستقبلاً هنا
