package com.nuance.android.vocalizer;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import com.aymankhattab.nateq.core.audio.enginehost.HostLog;
import com.aymankhattab.nateq.core.audio.enginehost.HostProtocol;
import com.aymankhattab.nateq.core.audio.enginehost.VocalizerDataProvider;
import com.nuance.android.vocalizer.internal.VocalizerFileInfo;
import com.nuance.android.vocalizer.internal.VocalizerResourceInfo;
import com.nuance.android.vocalizer.internal.VocalizerStatusInfo;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * المحرك الأصلي لـ Nuance Vocalizer Expressive 2 المدمج محلياً.
 */
public class VocalizerEngine {
    private static final String TAG = "VocalizerEngine";

    /**
     * معرّف المحرك في سجل المضيف (:engine_host) الموحّد.
     */
    private static final String ENGINE_ID =
        HostProtocol.ENGINE_VOCALIZER;

    public static final int DEFAULT_RATE = 100;
    public static final int DEFAULT_PITCH = 100;
    public static final int DEFAULT_VOLUME = 80;
    public static final int DEFAULT_READMODE = 1;
    public static final int DEFAULT_TEXTMODE = 1;
    public static final int DEFAULT_TEXTFORMAT = 0;
    public static final int DEFAULT_WAIT_FACTOR = 1;

    private static volatile boolean sNativeLoaded = false;

    static {
        try {
            com.aymankhattab.nateq.core.audio.enginehost.NativeFdsanGuard
                .INSTANCE.ensureDisabled();
            System.loadLibrary("NuanceVocalizer");
            sNativeLoaded = true;
            String abis =
                java.util.Arrays.toString(android.os.Build.SUPPORTED_ABIS);
            boolean is64 = android.os.Process.is64Bit();
            Log.i(TAG, "libNuanceVocalizer.so loaded; is64Bit=" + is64 +
                ", supportedABIs=" + abis);
        } catch (UnsatisfiedLinkError e) {
            sNativeLoaded = false;
            Log.i(TAG, "libNuanceVocalizer.so deferred until module load");
        }
    }

    /**
     * يحمّل libNuanceVocalizer.so من المسار الديناميكي (GitHub) أو عبر
     * SplitCompat / System.loadLibrary عند استخدام وحدة Play Store.
     */
    public static synchronized boolean ensureNativeLoaded(Context context) {
        if (sNativeLoaded) return true;
        try {
            com.aymankhattab.nateq.core.audio.enginehost.NativeFdsanGuard
                .INSTANCE.ensureDisabled();
            if (context != null) {
                java.io.File localLib = com.aymankhattab.nateq.core.audio
                    .providers.VocalizerModuleProvider.nativeLibFile(context);
                if (localLib != null && localLib.exists()) {
                    System.load(localLib.getAbsolutePath());
                    sNativeLoaded = true;
                    Log.i(TAG, "Loaded local NuanceVocalizer from " +
                        localLib.getAbsolutePath());
                    return true;
                }
                com.google.android.play.core.splitcompat.SplitCompat
                    .install(context.getApplicationContext());
            }
            System.loadLibrary("NuanceVocalizer");
            sNativeLoaded = true;
            Log.i(TAG, "Loaded NuanceVocalizer via SplitCompat/loadLibrary");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to load libNuanceVocalizer.so dynamically: " +
                t.getMessage(), t);
            return false;
        }
    }

    private final Context mContext;
    private boolean mIsInitialized = false;
    private VocalizerVoice mCurrentVoice = null;
    private VocalizerAudioOutputListener mAudioOutputListener = null;
    private VocalizerEngineListener mEngineListener = null;
    private VocalizerSpeechMarkListener mSpeechMarkListener = null;
    private VocalizerAudioSettings mAudioSettings =
        new VocalizerAudioSettings(22050, VocalizerAudioSettings.MONO);

    private Throwable mCreateError = null;
    private Throwable mInitError = null;
    private String mLastError = null;

    /**
     * ترويسات خط المعالجة المجمّعة من ملفات .hdr، تُمرَّر
     * حرفياً إلى initializeNative (وليس مسار مجلد).
     */
    private String mPipelineHeaders = null;

    /**
     * عنوان مؤشر المحرك الأصلي (CVocalizerEngine*) الذي يُنشئه
     * createNativeEngine ويخزّنه عبر SetLongField.
     *
     * <p>الحقل مطلوب حرفياً في عقد JNI: يُقرأ اسمه وتوقيعه
     * "mNativeEnginePtr" و "J" من سجل libNuanceVocalizer.so
     * (الدالة Java_..._createNativeEngine تُنادي SetLongField عند
     * 0x370 بمهلة الـ fieldID المخزّنة عالمياً). غيابه يجعل
     * GetFieldID يعيد null فترمي ART: "JNI DETECTED ERROR:
     * fid == null in call to SetLongField".
     *
     * <p>ممنوع تحويله إلى static أو final أو تغيير نوعه، وممنوع
     * إعادة تسميته (قواعد R8 في consumer-rules.pro).
     */
    private long mNativeEnginePtr = 0L;

    public VocalizerEngine(Context context) {
        this.mContext = context;
        if (!ensureNativeLoaded(context)) {
            UnsatisfiedLinkError err = new UnsatisfiedLinkError(
                "libNuanceVocalizer.so غير محمّلة: محرك Vocalizer غير مثبت"
            );
            this.mCreateError = err;
            this.mLastError = "UnsatisfiedLinkError: " + err.getMessage();
            return;
        }
        try {
            createNativeEngine();
        } catch (Throwable t) {
            this.mCreateError = t;
            this.mLastError = t.getClass().getSimpleName() + ": " +
                t.getMessage();
            Log.e(TAG, "Error in createNativeEngine: " + t.getMessage(), t);
        }
    }

    public Throwable getCreateError() {
        return mCreateError;
    }

    public boolean isNativeCreated() {
        return mNativeEnginePtr != 0L;
    }

    public long getNativeEnginePtr() {
        return mNativeEnginePtr;
    }

    public Throwable getInitError() {
        return mInitError;
    }

    public String getLastError() {
        return mLastError;
    }

    /**
     * يهيّئ المحرك بترويسات خط المعالجة المجمّعة من ملفات .hdr.
     *
     * <p>عقد المكتبة الأصلية: initializeNative(String) ينتظر
     * <b>نصّ</b> الترويسات (تسلسل محتوى كل ملفات .hdr) لا مساراً.
     * تمرير مسار كان يجعل المحرك يحاول تحليله كـ XML فيفشل بـ
     * 0x80000004 ("The engine could not be initialized").
     *
     * @param pipelineHeaders نصّ الترويسات المجمّع.
     */
    /**
     * تسجيل إحصائيات الذاكرة ومراقبة مساحة العنونة على 32-بت.
     */
    public void logMemoryStats(String stage) {
        try {
            VocalizerStatusInfo stat = getStatInfo();
            Runtime rt = Runtime.getRuntime();
            long freeMb = rt.freeMemory() / (1024 * 1024);
            long totalMb = rt.totalMemory() / (1024 * 1024);
            boolean is64 = android.os.Process.is64Bit();
            if (stat != null) {
                Log.i(TAG, "[MemStat:" + stage + "] 64bit=" + is64 +
                    " heapBlocks=" + stat.mHeapBlocks +
                    ", assetHandles=" + stat.mAssetFileHandles +
                    ", sysHandles=" + stat.mSystemFileHandles +
                    ", jvmFree=" + freeMb + "MB/" + totalMb + "MB");
            }
        } catch (Throwable t) {
            Log.d(TAG, "Could not read stat info: " + t.getMessage());
        }
    }

    public synchronized boolean initialize(String pipelineHeaders) {
        this.mPipelineHeaders = pipelineHeaders == null
            ? "" : pipelineHeaders;
        this.mInitError = null;
        this.mLastError = null;
        try {
            String abis =
                java.util.Arrays.toString(android.os.Build.SUPPORTED_ABIS);
            Log.i(TAG, "initializeNative starting; 64bit=" +
                android.os.Process.is64Bit() + ", abis=" + abis);
            mIsInitialized =
                initializeNative(this.mPipelineHeaders);
            Log.i(TAG, "initializeNative result: " + mIsInitialized);
            if (!mIsInitialized && mLastError == null) {
                mLastError = "initializeNative returned false";
            }
            logMemoryStats("after_init");
            return mIsInitialized;
        } catch (OutOfMemoryError oom) {
            this.mInitError = oom;
            this.mLastError = "OOM in initializeNative";
            Log.e(TAG, "OOM during initializeNative (32-bit limit)", oom);
            logMemoryStats("OOM_init");
            return false;
        } catch (Throwable t) {
            this.mInitError = t;
            this.mLastError = t.getClass().getSimpleName() + ": " +
                t.getMessage();
            Log.e(TAG, "Exception during initializeNative: " +
                t.getMessage(), t);
            return false;
        }
    }

    /**
     * ترويسات خط المعالجة الممرّرة للتهيئة.
     */
    public String getPipelineHeaders() {
        return mPipelineHeaders;
    }

    public boolean isInitialized() {
        return mIsInitialized;
    }

    public VocalizerVoice[] getVoiceList() {
        if (!mIsInitialized) return new VocalizerVoice[0];
        try {
            VocalizerVoice[] list = getAvailableVoiceListNative();
            int count = list != null ? list.length : 0;
            Log.i(TAG, "getVoiceList: count=" + count +
                ", 64bit=" + android.os.Process.is64Bit());
            logMemoryStats("getVoiceList");
            return list != null ? list : new VocalizerVoice[0];
        } catch (OutOfMemoryError oom) {
            Log.e(TAG, "OOM in getVoiceList on 32-bit/64-bit", oom);
            logMemoryStats("OOM_getVoiceList");
            return new VocalizerVoice[0];
        } catch (Throwable t) {
            Log.e(TAG, "Error getAvailableVoiceListNative: " + t.getMessage());
            return new VocalizerVoice[0];
        }
    }

    public synchronized boolean loadVoice(VocalizerVoice voice) {
        if (!mIsInitialized || voice == null) return false;
        try {
            Log.i(TAG, "Loading voice: " + voice.getVoiceName() +
                ", 64bit=" + android.os.Process.is64Bit());
            boolean success = loadVoiceNative(voice);
            if (success) {
                mCurrentVoice = voice;
                mAudioSettings = new VocalizerAudioSettings(
                    voice.getSampleRate(),
                    VocalizerAudioSettings.MONO
                );
                logMemoryStats("loadVoice:" + voice.getVoiceName());
            } else {
                Log.w(TAG, "loadVoiceNative returned false for " +
                    voice.getVoiceName());
            }
            return success;
        } catch (OutOfMemoryError oom) {
            Log.e(TAG, "OOM loading voice " + voice.getVoiceName() +
                " (32-bit address space limit)", oom);
            logMemoryStats("OOM_loadVoice:" + voice.getVoiceName());
            return false;
        } catch (Throwable t) {
            Log.e(TAG, "Error loadVoiceNative: " + t.getMessage());
            return false;
        }
    }

    public VocalizerVoice getCurrentVoice() {
        return mCurrentVoice;
    }

    public void setAudioOutputListener(
        VocalizerAudioOutputListener listener,
        boolean bypassPlayback
    ) {
        this.mAudioOutputListener = listener;
    }

    /**
     * يهيّئ مخزن الصوت الأصلي قبل النطق (setAudioBufferSize) — عقدٌ
     * إلزاميٌّ لإصدار عينات PCM.
     *
     * <p>ردُّ نداء جهاز الإخراج في المكتبة الأصلية (VE_CALLBACKMSG
     * رسالة {@code 0x08}) يمرّر إلى المحرك مؤشر المخزن
     * ({@code CVocalizerEngine[+0x20]}) وحجمه ({@code [+0x28]})،
     * وهما يُضبطان من هذا النداء وحده. وبدونهما يبقى المؤشر NULL
     * فيعود {@code ve_ttsProcessText2Speech} فوراً بلا أي عينات
     * (دفعات=0 بايت=0) مهما كان النص.
     *
     * <p>مطابقٌ حرفياً لـ {@code SynthThread.run} في SDK الأصلي
     * الذي ينادي {@code setAudioBufferSize(i3)} مباشرةً قبل
     * {@code speakNative}.
     *
     * @param size حجم المخزن بالبايت (زوجيٌّ، من مضاعفات 16-بت).
     * @return true إذا خُصّص المخزن.
     */
    public synchronized boolean configureAudioBuffer(int size) {
        if (!mIsInitialized || size <= 0) return false;
        try {
            boolean ok = setAudioBufferSize(size);
            HostLog.d(ENGINE_ID,
                "configureAudioBuffer size=" + size + " ok=" + ok);
            if (!ok && mLastError == null) {
                mLastError = "setAudioBufferSize returned false";
            }
            return ok;
        } catch (Throwable t) {
            Log.e(TAG, "setAudioBufferSize فشل: " + t.getMessage(), t);
            return false;
        }
    }

    public void setListener(VocalizerEngineListener listener) {
        this.mEngineListener = listener;
    }

    public void setSpeechMarkListener(VocalizerSpeechMarkListener listener) {
        this.mSpeechMarkListener = listener;
    }

    /**
     * البند ٨: خطأ `speakNative` لا يُبتلع — يُسجَّل في [mLastError]
     * ويُعاد `false` كي يفشل الطلب في الطبقة العليا صراحةً.
     *
     * @return true إن أكمل النداء الأصلي بلا استثناء.
     */
    public synchronized boolean speak(String text) {
        if (!mIsInitialized || text == null || text.isEmpty()) {
            mLastError = "speak skipped: not initialized or empty text";
            return false;
        }
        mLastError = null;
        try {
            logMemoryStats("before_speak");
            speakNative(text);
            return true;
        } catch (OutOfMemoryError oom) {
            mLastError = "OOM in speakNative (32-bit address space)";
            Log.e(TAG, mLastError, oom);
            logMemoryStats("OOM_speak");
            return false;
        } catch (Throwable t) {
            mLastError = t.getClass().getSimpleName() + ": " +
                t.getMessage();
            Log.e(TAG, "Error in speakNative: " + mLastError);
            return false;
        }
    }

    public synchronized void stop() {
        if (!mIsInitialized) return;
        try {
            stopSpeechNative();
        } catch (Throwable t) {
            Log.e(TAG, "Error in stopSpeechNative: " + t.getMessage());
        }
    }

    public void setSpeechRate(int rate) {
        if (mIsInitialized) setRate(rate);
    }

    public void setSpeechPitch(int pitch) {
        if (mIsInitialized) setPitch(pitch);
    }

    public void setSpeechVolume(int volume) {
        if (mIsInitialized) setVolume(volume);
    }

    public synchronized void release() {
        if (mIsInitialized) {
            try {
                releaseNative();
                destroyNativeEngine();
            } catch (Throwable t) {
                Log.e(TAG, "Error releasing Vocalizer engine: " +
                    t.getMessage());
            }
            mIsInitialized = false;
        }
        closeAllOpenFiles();
        VocalizerDataProvider provider = mDataProvider;
        if (provider != null) {
            provider.closeAll();
        }
    }

    /**
     * استدعاء رد اتصال من C++ عند توفر عينات PCM الصوتية.
     */
    private boolean audioSamplesReceived(short[] audioBuffer) {
        VocalizerAudioOutputListener listener = mAudioOutputListener;
        if (listener != null && audioBuffer != null) {
            listener.onAudioData(mAudioSettings, audioBuffer);
            return true;
        }
        return false;
    }

    /**
     * استدعاء رد اتصال من C++ عند توفر علامات النطق.
     */
    private void speechMarksReceived(VocalizerSpeechMark[] marks) {
        VocalizerSpeechMarkListener listener = mSpeechMarkListener;
        if (listener != null && marks != null) {
            for (VocalizerSpeechMark mark : marks) {
                if (mark != null) listener.onSpeechMarkReceived(mark);
            }
        }
    }

    // ================= عقد JNI: فتح/غلق ملفات الأصول =================

    /**
     * وصفات ملفات أصول مفتوحة نحتفظ بها حتى يستدعي الكود الأصلي
     * closeAssetFile. المفتاح هو رقم الوصف (fd).
     */
    private final Map<Integer, ParcelFileDescriptor> mOpenFiles =
        new HashMap<>();

    /**
     * تسطيح اسم أصل إلى اسم ملف .xmf (عقد فتح الأصول).
     * مفوَّض إلى {@link VocalizerDataProvider#flattenAssetName}.
     */
    public static String flattenAssetName(String name) {
        return VocalizerDataProvider.flattenAssetName(name);
    }

    /**
     * مزوّد ملفات الصوت الخارجية .dat (يُحقن من جلسة المضيف).
     * إن كان null تُتخطّى ملفات .dat وتُفتح الأصول فقط.
     */
    private VocalizerDataProvider mDataProvider = null;

    /**
     * يضبط مزوّد ملفات .dat الخارجية قبل التهيئة.
     */
    public synchronized void setDataProvider(VocalizerDataProvider p) {
        this.mDataProvider = p;
    }

    /**
     * يفتح ملف بيانات أو أصل ويعيد معلوماته.
     *
     * <p>الترتيب مطابقٌ لمحرك Nuance الأصلي:
     * <ol>
     *   <li>ملفات الصوت الخارجية .dat عبر {@link VocalizerDataProvider}
     *       (المفتاح: الاسم مسطّحاً + .dat)؛</li>
     *   <li>أصول أساسية .xmf داخل assets/vocalizer/ بعد تسطيح
     *       الاسم، غير المضغوطة تُفتح بـ openFd والمضغوطة تُنسخ
     *       إلى cache.</li>
     * </ol>
     *
     * <p>عقد JNI: GetMethodID(VocalizerEngine, "openAssetFile",
     * "(Ljava/lang/String;)Lcom/nuance/android/vocalizer/internal/
     * VocalizerFileInfo;") يُنادى على الكائن نفسه.
     *
     * @return null إذا تعذّر الفتح.
     */
    public synchronized VocalizerFileInfo openAssetFile(String path) {
        if (path == null || path.isEmpty()) {
            Log.w(TAG, "openAssetFile: path is empty");
            return null;
        }

        VocalizerDataProvider provider = mDataProvider;
        VocalizerFileInfo external = provider == null
            ? null : provider.openDataFile(path);
        if (external != null) {
            HostLog.d(ENGINE_ID,
                "openAssetFile path='" + path +
                "' source=external fd=" + external.descriptor +
                " off=" + external.startOffset +
                " len=" + external.length);
            return external;
        }

        String flat = VocalizerDataProvider.flattenAssetName(path);
        String assetPath = "vocalizer/" + flat;
        ParcelFileDescriptor pfd;
        long start = 0L;
        long length = 0L;
        try {
            AssetRef ref = openFromAssets(assetPath);
            if (ref != null) {
                pfd = ref.pfd;
                start = ref.startOffset;
                length = ref.length;
            } else {
                File moduleFile = com.aymankhattab.nateq.core.audio
                    .providers.VocalizerModuleProvider.assetFile(
                        mContext, assetPath
                    );
                File resolved = moduleFile != null
                    ? moduleFile
                    : copyAssetToCache(assetPath);
                if (resolved == null) {
                    if (VocalizerDataProvider.isOptionalUserDictionary(flat)) {
                        HostLog.i(ENGINE_ID,
                            "openAssetFile optional userdct absent: '" +
                            path + "' flat='" + flat + "'");
                    } else {
                        HostLog.d(ENGINE_ID,
                            "openAssetFile [MISSING] path='" + path +
                            "' asset='" + assetPath +
                            "' flat='" + flat + "' source=null");
                    }
                    return null;
                }
                pfd = ParcelFileDescriptor.open(
                    resolved, ParcelFileDescriptor.MODE_READ_ONLY);
                length = resolved.length();
            }
        } catch (IOException e) {
            HostLog.w(ENGINE_ID,
                "openAssetFile [FAILED] path='" + path +
                "' asset='" + assetPath + "' flat='" + flat + "'",
                e);
            return null;
        }
        VocalizerFileInfo info = new VocalizerFileInfo();
        info.descriptor = pfd.getFd();
        info.startOffset = start;
        info.length = length;
        mOpenFiles.put(info.descriptor, pfd);
        HostLog.d(ENGINE_ID,
            "openAssetFile path='" + path + "' asset='" + assetPath +
            "' flat='" + flat + "' source=asset fd=" + info.descriptor +
            " off=" + start + " len=" + length);
        return info;
    }

    /**
     * يغلق وصف ملف فتحته openAssetFile.
     *
     * <p>يوّجه الإغلاق إلى المالك الصحيح: ملفات .dat الخارجية
     * يديرها {@link VocalizerDataProvider}، وملفات الأصول المحلية
     * يديرها هذا المحرك. لا نغلق وصفاً لا نملكه، لأن ذلك قد يقطع
     * مقبساً يخص النظام.
     *
     * @param descriptor رقم الوصف الذي أعطاه الكود الأصلي.
     */
    public synchronized void closeAssetFile(int descriptor) {
        VocalizerDataProvider provider = mDataProvider;
        if (provider != null && provider.hasOpenFile(descriptor)) {
            provider.closeAssetFile(descriptor);
            HostLog.d(ENGINE_ID,
                "closeAssetFile #" + descriptor + " source=external");
            return;
        }
        ParcelFileDescriptor pfd = mOpenFiles.remove(descriptor);
        if (pfd == null) {
            Log.w(TAG, "closeAssetFile: unknown fd " + descriptor);
            return;
        }
        try {
            pfd.close();
            HostLog.d(ENGINE_ID,
                "closeAssetFile #" + descriptor + " source=asset");
        } catch (IOException e) {
            Log.w(TAG, "closeAssetFile: " + descriptor + " - " + e);
        }
    }

    /**
     * نتيجة فتح أصق يفتحه `openAssetFile`.
     */
    private static final class AssetRef {
        final ParcelFileDescriptor pfd;
        final long startOffset;
        final long length;

        AssetRef(ParcelFileDescriptor pfd, long startOffset, long length) {
            this.pfd = pfd;
            this.startOffset = startOffset;
            this.length = length;
        }
    }

    /**
     * يفتح من الأصول غير المضغوطة فقط (openFd يرمي استثناءً
     * للملفات المضغوطة). يعيد null إن لم ينجح.
     */
    private AssetRef openFromAssets(String path) {
        try {
            AssetFileDescriptor afd =
                mContext.getAssets().openFd(path);
            ParcelFileDescriptor pfd =
                ParcelFileDescriptor.dup(afd.getFileDescriptor());
            AssetRef ref = new AssetRef(
                pfd, afd.getStartOffset(), afd.getLength());
            afd.close();
            return ref;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * رقم إصدار التطبيق يُضمَّن في اسم النسخة المخزّنة، فتُهمَل نسخة
     * إصدارٍ سابق تلقائياً بعد التحديث حتى لو تساوت الأحجام.
     */
    private static String appVersionSuffix(Context ctx) {
        try {
            android.content.pm.PackageInfo pi =
                ctx.getPackageManager().getPackageInfo(
                    ctx.getPackageName(), 0);
            long code = android.os.Build.VERSION.SDK_INT >= 28
                ? pi.getLongVersionCode() : pi.versionCode;
            return "v" + code;
        } catch (Throwable t) {
            return "v0";
        }
    }

    /**
     * ينسخ أصلاً مضغوطاً إلى ذاكرة التخزين المؤقتة ثم يعيده.
     * يعيد null إن لم يوجد الأصل. البند ١٢: يتحقق من إصدار التطبيق
     * وحجم الأصل، ويستبدل النسخة القديمة إن اختلفت.
     */
    private File copyAssetToCache(String path) {
        File out = new File(mContext.getCacheDir(),
            "voc_" + appVersionSuffix(mContext) + "_" +
                Integer.toHexString(path.hashCode()));
        long expected = -1L;
        try (InputStream probe = mContext.getAssets().open(path)) {
            expected = probe.available();
        } catch (IOException ignored) {
            // لا حجم متوقع: نعتمد على فصل الإصدار في الاسم وحده.
        }
        if (out.isFile() && out.length() > 0L &&
            (expected < 0L || out.length() == expected)) {
            return out;
        }
        if (out.isFile() && !out.delete()) {
            Log.d(TAG, "copyAssetToCache: could not replace " + path);
        }
        try (InputStream in = mContext.getAssets().open(path);
             FileOutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
            }
            return out;
        } catch (IOException e) {
            Log.e(TAG, "copyAssetToCache: " + path + " - " + e);
            return null;
        }
    }

    /**
     * يغلق كل الأوصاف المفتوحة (يستدعى عند تحرير المحرك).
     */
    private synchronized void closeAllOpenFiles() {
        for (Map.Entry<Integer, ParcelFileDescriptor> e
                : mOpenFiles.entrySet()) {
            try {
                e.getValue().close();
            } catch (IOException ignored) {
                // الوصف مغلق أصلاً أو فسد — لا شيء نفعله هنا.
            }
        }
        mOpenFiles.clear();
    }

    // ================= Native Methods =================

    private native void createNativeEngine();
    private native void destroyNativeEngine();
    private native boolean initializeNative(String path);
    private native boolean loadVoiceNative(VocalizerVoice voice);
    private native VocalizerVoice[] getAvailableVoiceListNative();
    private native VocalizerVersion getEngineVersion();
    private native void setPitch(int pitch);
    private native int getPitch();
    private native void setRate(int rate);
    private native int getRate();
    private native void setVolume(int volume);
    private native int getVolume();
    private native void setReadMode(int readMode);
    private native int getReadMode();
    private native void setTextMode(int textMode);
    private native int getTextMode();
    private native void setTextFormat(int textFormat);
    private native int getTextFormat();
    private native void setWaitFactor(int waitFactor);
    private native int getWaitFactor();
    private native boolean setAudioBufferSize(int size);
    private native void setEnableMarks(boolean enable);
    private native VocalizerResourceInfo nativeLoadResource(
        byte[] data,
        String mime
    );
    private native void nativeUnloadResource(VocalizerResourceInfo info);
    private native void speakNative(String text);
    private native void stopSpeechNative();
    private native void releaseNative();
    private native VocalizerStatusInfo getStatInfo();
}
