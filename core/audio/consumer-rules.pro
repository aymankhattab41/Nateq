# ============================================================
#  قواعد R8/ProGuard الموروثة من :core:audio
#  تُطبَّق تلقائياً على أي تطبيق مضيف يستهلك هذه الوحدة، فلا تُنسى
#  عند تغيير التطبيق المضيف أو إعادة تسميته.
# ============================================================

# مكتبات JNI: تصل لفئاتها وحقولها بالاسم — ممنوع التغيير أو الحذف.
# محرّك Vocalizer الأصلي (libNuanceVocalizer.so) يستدعي GetFieldID/
# SetLongField بأسماء حقول مكتوبة في سجلّه الداخلي (.rodata) مثل
# mNativeEnginePtr؛ إعادة التسمية تجعل fid == null وتُسقط العملية
# بـJNI DETECTED ERROR في createNativeEngine.
-keep class com.nuance.android.vocalizer.** { *; }

# جسر Acapela الأصلي (libttsacattsandroidextended.so وlibacattsandroid.so)
# يستدعي دوال نداء واسترداد صوتية وidfunction بالاسم عبر JNI.
-keep class com.acapelagroup.android.tts.** { *; }

# حارس fdsan الأصلي (libnateqfdsan.so) — دالة Java_..._disableFdsan.
-keep class com.aymankhattab.nateq.core.audio.enginehost.NativeFdsanGuard {
    private native void disableFdsan();
}

# واجهات TextToSpeechService وخدمة المضيف AIDL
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
-keep class com.aymankhattab.nateq.core.audio.enginehost.IEmbeddedEngineHost { *; }
-keep class com.aymankhattab.nateq.core.audio.enginehost.IEmbeddedEngineHost$Stub { *; }

# كل دالة native يجب أن تحتفظ باسمها لأن النظام يطابقها بالتوقيع
# عند تسجيل JNI (RegisterNatives أو الافتراضي عبر اسم الصنف).
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# الحقول والفئات المُعلَّمة @Keep في هذا المشروع أو لدى المكتبات المضمّنة.
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}
