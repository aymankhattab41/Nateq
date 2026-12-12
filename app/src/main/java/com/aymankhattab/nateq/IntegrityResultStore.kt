package com.aymankhattab.nateq

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * تخزين مشفّر لنتيجة فحص السلامة الكامل ووقت تنفيذه (بند 16).
 *
 * الغاية: لا يُعاد الفحص الكامل (الجذر/Frida/Play Integrity) في كل إقلاع،
 * بل يُخزَّن مرة واحدة بعد التثبيت/التحديث ثم كل 24 ساعة، وتُعاد النتيجة
 * المخزنة داخل المدة. الملف مشفّر بـ [EncryptedSharedPreferences] ومفتاح
 * [MasterKey] في Android Keystore.
 *
 * عند تعذّر فتح المخزن المشفّر (عطل Keystore عابر أو بيئة اختبار) يُستخدم
 * مخزن عادي بالاسم نفسه، وتفشل القراءة بأمان فتُعامَل النتيجة كمنتهية
 * فيُعاد الفحص — لا تلفيق لنتيجة قديمة.
 */
internal class IntegrityResultStore(context: Context) {

    private val appContext = context.applicationContext

    private val prefs: SharedPreferences by lazy { openPrefs() }

    data class Stored(
        val checkedAtMillis: Long,
        val versionCode: Long,
        val signaturePassed: Boolean,
        val nonDebuggablePassed: Boolean,
        val rootDetected: Boolean,
        val hookEvidence: String,
        val playIntegrity: String,
        val isOverallSafe: Boolean
    )

    /** نتيجة مخزنة كاملة، أو null إن لم توجد أو تعذّرت قراءتها. */
    fun read(): Stored? {
        return try {
            val checkedAt = prefs.getLong(KEY_CHECKED_AT, 0L)
            if (checkedAt <= 0L) return null
            // الحقول النصية إلزامية: غيابها يعني مخزناً غير صالح.
            val hook = prefs.getString(KEY_HOOK_EVIDENCE, null) ?: return null
            val playIntegrity = prefs.getString(KEY_PLAY_INTEGRITY, null)
                ?: return null
            Stored(
                checkedAtMillis = checkedAt,
                versionCode = prefs.getLong(KEY_VERSION_CODE, -1L),
                signaturePassed = prefs.getBoolean(KEY_SIGNATURE, false),
                nonDebuggablePassed = prefs.getBoolean(
                    KEY_NON_DEBUGGABLE, false
                ),
                rootDetected = prefs.getBoolean(KEY_ROOT, false),
                hookEvidence = hook,
                playIntegrity = playIntegrity,
                isOverallSafe = prefs.getBoolean(KEY_OVERALL_SAFE, false)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "تعذر قراءة نتيجة فحص السلامة المخزنة", t)
            null
        }
    }

    /** يكتب النتيجة ووقتها؛ يعيد false عند فشل الكتابة بلا رمي. */
    fun write(value: Stored): Boolean {
        return try {
            prefs.edit()
                .putLong(KEY_CHECKED_AT, value.checkedAtMillis)
                .putLong(KEY_VERSION_CODE, value.versionCode)
                .putBoolean(KEY_SIGNATURE, value.signaturePassed)
                .putBoolean(
                    KEY_NON_DEBUGGABLE, value.nonDebuggablePassed
                )
                .putBoolean(KEY_ROOT, value.rootDetected)
                .putString(KEY_HOOK_EVIDENCE, value.hookEvidence)
                .putString(KEY_PLAY_INTEGRITY, value.playIntegrity)
                .putBoolean(KEY_OVERALL_SAFE, value.isOverallSafe)
                .commit()
        } catch (t: Throwable) {
            Log.w(TAG, "تعذر حفظ نتيجة فحص السلامة", t)
            false
        }
    }

    fun clear() {
        runCatching { prefs.edit().clear().commit() }
    }

    private fun openPrefs(): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (t: Throwable) {
            Log.w(TAG, "تعذر فتح المخزن المشفّر — استخدام مخزن عادي", t)
            appContext.getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE
            )
        }
    }

    private companion object {
        const val TAG = "NateqIntegrity"
        const val PREFS_NAME = "nateq_integrity_cache"
        const val KEY_CHECKED_AT = "checked_at_millis"
        const val KEY_VERSION_CODE = "version_code"
        const val KEY_SIGNATURE = "signature_passed"
        const val KEY_NON_DEBUGGABLE = "non_debuggable_passed"
        const val KEY_ROOT = "root_detected"
        const val KEY_HOOK_EVIDENCE = "hook_evidence"
        const val KEY_PLAY_INTEGRITY = "play_integrity"
        const val KEY_OVERALL_SAFE = "overall_safe"
    }
}
