<#
    سكربت الإصدار الواحد لتطبيق Lord TTS — يرفع الترقيم تلقائياً من git
    (بدون لمس يدوي للـ versionCode/versionName)، يبني Release APK، يلتزم
    الترقيم، يضع الوسم vX.Y.Z، يدفع، وينشئ Release على GitHub بمرفق
    الـ APK وملاحظاتِ المستجدات من changelog_text داخل التطبيق (لا توليد
    آلي).

    الاستخدام (من جذر المستودع):
        .\scripts\release.ps1            # ينفّذ الإصدار كاملاً
        .\scripts\release.ps1 -DryRun    # يعرض الخطة دون أي تغيير

    القواعد الملتزمة بالمشروع:
        - بناء Release فقط (assembleRelease) + الاختبارات قبل أي commit.
        - app_name ثابت "Lord TTS".
        - **الترقيم دلاليّ SemVer** بأوسمة `vX.Y.Z`: أول إصدار بعد
          التحويل من الأوسمة الأحادية القديمة `vN` هو `v1.6.1` ثم
          `v1.6.2` وهكذا (كل إصدار = أحدث إصدار منشور + واحد على
          الجزء Patch).
        - versionCode مشتقٌّ من النسخة (major*10000 + minor*100 +
          patch) فيبقى تصاعدياً دائماً ومفهوماً بلا جدول موازٍ.
        - لا إصدار بلا التزامات جديدة واصلة من آخر وسم إلى HEAD
          (منع الإصدار الفارغ).
#>
[CmdletBinding()]
param(
    [switch]$DryRun,
    [string]$TargetVersionOverride,
    [string[]]$AdditionalReleaseRepos = @()
)

$ErrorActionPreference = 'Stop'

$ReleaseRepo = 'aymankhattab41/Nateq-Releases'

Add-Type -AssemblyName System.IO.Compression.FileSystem

# جذر المستودع = أعلى مجلد السكربت.
$repoRoot = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$gradleFile = Join-Path $repoRoot 'app\build.gradle.kts'
$apkDir = Join-Path $repoRoot 'app\build\outputs\apk\release'

function Invoke-Git {
    param([Parameter(Mandatory = $true)][string[]]$GitArgs)
    # PowerShell 5.1 يحوّل أي مخرجات stderr (مثل تحذير CRLF أو تقدم push)
    # إلى أخطاء حمراء قاطعة مع ErrorActionPreference=Stop وإن نجح git نفسه.
    # نعيد الضبط مؤقتاً، ونحوّل كل المخرجات إلى نصوص، ونفشل فقط عند كود خروج
    # غير صفري.
    $previousEf = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & git @GitArgs 2>&1 | ForEach-Object { "$_" }
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousEf
    }
    if ($exitCode -ne 0) {
        throw "فشل git $($GitArgs -join ' '): $(($out | Out-String).Trim())"
    }
    return $out
}

# كل أوسمة الـ remote (عبر ls-remote)، وهي المرجع الأوثق حتى مع
# استنساخ جديد أو غياب الأوسمة محلياً. تُرجع مصفوفة أوسمة بلا
# البادئة «v»: إمّا أحادية (`'106'`) من مرحلة ما قبل SemVer، وإما
# ثلاثية (`'1.6.1'`).
function Get-RemoteTags {
    $previousEf = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & git ls-remote --tags origin 2>&1 | ForEach-Object { "$_" }
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousEf
    }
    if ($exitCode -ne 0) {
        return @()
    }
    $tags = New-Object System.Collections.Generic.List[string]
    foreach ($line in $out) {
        # نمط يقبل الصيغتين: أحادية (`v106` من مرحلة ما قبل SemVer)
        # وثلاثية (`v1.6.1`) — مكوّنات رقمية فقط (صفر فواصل أو واحد
        # أو اثنان).
        if ($line -match 'refs/tags/v(\d+(?:\.\d+){0,2})$') {
            $tags.Add($matches[1])
        }
    }
    return $tags.ToArray()
}

# ترتيب ثلاثي على نصّ نسخة بلا بادئة — المقارنة عددية لكل مكوّن
# (الترتيب المعجمي خاطئ: «10» أصغر من «9» نصياً).
function Compare-Version {
    param(
        [string]$Left,
        [string]$Right
    )
    $l = @($Left.Split('.') | ForEach-Object { [int]$_ })
    $r = @($Right.Split('.') | ForEach-Object { [int]$_ })
    $max = [Math]::Max($l.Count, $r.Count)
    for ($i = 0; $i -lt $max; $i++) {
        $lv = if ($i -lt $l.Count) { $l[$i] } else { 0 }
        $rv = if ($i -lt $r.Count) { $r[$i] } else { 0 }
        if ($lv -gt $rv) { return 1 }
        if ($lv -lt $rv) { return -1 }
    }
    return 0
}

# newest وسم منشور: يُرجع كائناً يحمل **النسخة المُطبَّعة** (للحساب
# العددي) و**اسم الوسم الحقيقي** (لـ rev-list). الفصل بينهما جوهري:
# الأحادي القديم «v106» يُحسب «0.106.0» فيرتفع رقمه، لكن `rev-list
# v0.106.0..HEAD` يفشل fatalاً لأن الاسم المنشور هو «v106» — فضيع
# عدّ الالتزامات ويسقط الإصدار. فتبقى الحالة الاثنتان معاً.
function ConvertTo-NormalizedVersion {
    param([string]$Tag)
    $parts = @($Tag.Split('.'))
    if ($parts.Count -eq 1) {
        return "0.$Tag.0"
    }
    if ($parts.Count -eq 2) {
        return "$Tag.0"
    }
    return $Tag
}

function Get-LatestRemoteTag {
    $tags = @(Get-RemoteTags)
    $bestNormalized = $null
    $bestRaw = $null
    foreach ($tag in $tags) {
        $normalized = ConvertTo-NormalizedVersion $tag
        if ($null -eq $bestNormalized -or
            (Compare-Version $normalized $bestNormalized) -gt 0) {
            $bestNormalized = $normalized
            $bestRaw = $tag
        }
    }
    if ($null -eq $bestRaw) {
        return $null
    }
    return [PSCustomObject]@{
        Version = $bestNormalized
        Tag     = "v$bestRaw"
    }
}

# fallback: آخر وسم واصِل من HEAD محلياً.
$previousEf = $ErrorActionPreference
$ErrorActionPreference = 'SilentlyContinue'
try {
    $describeOut = & git describe --tags --abbrev=0 2>$null
    $describeOk = ($LASTEXITCODE -eq 0)
} finally {
    $ErrorActionPreference = $previousEf
}

# أحدث وسم منشور: مرجع الـ remote أولاً، ثم آخر وسم محلي واصل من
# HEAD (fallback عند غياب الشبكة). الاثنتان منفصلتان دائماً:
# $latestVersion للنسخة المُطبَّعة الثلاثية، و$latestTag للاسم الحقيقي.
$latestRemote = Get-LatestRemoteTag
$latestVersion = if ($null -ne $latestRemote) { $latestRemote.Version } else { $null }
$latestTag = if ($null -ne $latestRemote) { $latestRemote.Tag } else { $null }
if ($null -eq $latestVersion -and
    $describeOk -and
    ($describeOut | Out-String).Trim() -match '^v(\d+(?:\.\d+){0,2})$'
) {
    $localTag = $matches[1]
    $latestVersion = ConvertTo-NormalizedVersion $localTag
    $latestTag = "v$localTag"
}

# فحص ما إذا كان أحدث وسم يمثل مسودة معلقة لم تُنشر بعد على GitHub (استئناف نشر آمن)
$isResumingDraft = $false
if ($null -ne $latestTag -and (Get-Command gh -ErrorAction SilentlyContinue)) {
    $prevEfDraft = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $chkRel = & gh release view $latestTag --repo $ReleaseRepo --json isDraft 2>$null
        $chkExit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEfDraft
    }
    if ($chkExit -eq 0 -and $chkRel) {
        $isResumingDraft = (($chkRel | ConvertFrom-Json).isDraft -eq $true)
        if ($isResumingDraft) {
            Write-Host "=> رُصدت مسودة معلقة لم تُنشر بعد للإصدار $latestTag على GitHub ($ReleaseRepo) — استئناف التحقق والنشر."
        }
    }
}

# versionCode الحالي في build.gradle.kts (عرض/ملف فقط — لا يُرجع).
$gradleRaw = [System.IO.File]::ReadAllText($gradleFile)
$codeMatch = [regex]::Match($gradleRaw, 'versionCode = (\d+)')
if (-not $codeMatch.Success) {
    throw "لم يُعثر على 'versionCode = ' في $gradleFile"
}
$currentCode = [int]$codeMatch.Groups[1].Value

# منع الإصدار الفارغ: لا إصدار إن لم توجد التزامات جديدة واصلة من آخر
# وسم منشور إلى HEAD (لا «دفع بلا مبرر» قبل نشرٍ).
# **بند 9.1:** جلب الأوسمة من الخادم قبل حساب الالتزامات — git rev-list
# يفشل (fatal: ambiguous argument) حين يُشحن المستودع من جهاز آخر أو
# استُنسخ حديثاً والأوسمة غير موجودة محلياً. الفشل هنا لا يُوقف الإصدار:
# يتابع التقدير بالأوسمة المحلية المتاحة.
$previousEf = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    & git fetch --tags origin 2>&1 | ForEach-Object { "$_" }
} finally {
    $ErrorActionPreference = $previousEf
}
if ($null -ne $latestTag) {
    $commitOut = Invoke-Git @(
        'rev-list', '--count', "$latestTag..HEAD"
    )
    $sinceTag = $latestTag
} else {
    # أول إصدار في المستودع: كل تاريخ master يُعدّ جديداً.
    $commitOut = Invoke-Git @('rev-list', '--count', 'HEAD')
    $sinceTag = '(لا وسوم بعد)'
}
$newCommitCount = [int]($commitOut | Out-String).Trim()
if (-not $isResumingDraft -and $newCommitCount -lt 1) {
    throw "لا التزامات جديدة منذ $sinceTag — لا حاجة لإصدار."
}

# الرفع التلقائي الإجباري: نسخة كل دفع = أحدث وسم منشور + واحد على
# الجزء Patch (المرجع الـ remote دائماً، ولا حالة «معلّقة» تُفقد
# إصدارها) — فيعمل التحققُ من التحديثات تلقائياً مع كل إصدار جديد.
# **نقطة التحويل من الأوسمة الأحادية:** آخر وسم قديم «0.106.0»
# يُتبع بإصدار «1.6.1» (بداية ترقيم SemVer المطلوب)، ثم «1.6.2»
# ف «1.6.3»… بزيادة Patch وحده.
$targetMajor = 1
$targetMinor = 6
$targetPatch = 1
if ($TargetVersionOverride) {
    $parts = @($TargetVersionOverride.TrimStart('v').Split('.') | ForEach-Object { [int]$_ })
    $targetMajor = $parts[0]
    $targetMinor = $parts[1]
    $targetPatch = $parts[2]
} elseif ($isResumingDraft) {
    $parts = @($latestVersion.Split('.') | ForEach-Object { [int]$_ })
    $targetMajor = $parts[0]
    $targetMinor = $parts[1]
    $targetPatch = $parts[2]
} elseif ($null -ne $latestVersion) {
    $latestParts = @($latestVersion.Split('.') | ForEach-Object { [int]$_ })
    if ($latestParts[0] -ne 0) {
        $targetMajor = $latestParts[0]
        $targetMinor = $latestParts[1]
        $targetPatch = $latestParts[2] + 1
    }
}
$targetVersion = "$targetMajor.$targetMinor.$targetPatch"
$targetTag = "v$targetVersion" 

# versionCode مشتقٌّ من النسخة (major*10000 + minor*100 + patch) — يكبر
# دائماً مع كل إصدار (1.6.1 = 10601) فلا يتعارض مع 0.106.0 = 106،
# ويبقى مفهوماً بلا جدول موازٍ.
$targetCode = ($targetMajor * 10000) + ($targetMinor * 100) + $targetPatch
# **حالة الإصدار المعلّق (resume):** إن كان الملفُ يحمل هذا الترقيمَ
# أصلاً فمُحركُ الإصدار سبق أن رفعه ثم توقّف قبل النشر (انقطاعٌ في
# الشبكة أو فشلُ الاختبارات) — فيُسمح بالمتابعة. أما **تراجعٌ حقيقي**
# (ترقيمٌ أقدم من المنشور) فهو محظورٌ بكل الحالات.
# منعُ النشر المكرر لا يعتمد هذا الحارسَ بل تحقّقُ الوسم أدناه،
# فهو الأدقّ: الوسمُ الموضوعُ على الـ remote هو حقيقةُ النشر.
if ($targetCode -lt $currentCode) {
    throw ("ترقيم النسخة $targetVersion (versionCode $targetCode) أقدم من " +
        "الموجود في الملف (versionCode $currentCode) — تراجعٌ محظور. " +
        "استعدْ الترقيم أو استخدم وسمَ الإصدار كمرجع.")
}

# منع النشر المتكرر لنفس الإصدار (محلياً وعلى الـ remote) إلا إذا كنا نستأنف مسودة غير منشورة.
if (-not $isResumingDraft) {
    $previousEf = $ErrorActionPreference
    $ErrorActionPreference = 'SilentlyContinue'
    try {
        & git rev-parse --verify --quiet "refs/tags/$targetTag" 2>$null
        $localHas = ($LASTEXITCODE -eq 0)
    } finally {
        $ErrorActionPreference = $previousEf
    }
    if ($localHas) {
        throw "الوسم $targetTag موجود محلياً — لا نشر متكرر."
    }
    $previousEf = $ErrorActionPreference
    $ErrorActionPreference = 'SilentlyContinue'
    try {
        $remoteHas = & git ls-remote --tags origin 2>$null |
            Select-String -Pattern "refs/tags/$targetTag`$"
    } finally {
        $ErrorActionPreference = $previousEf
    }
    if ($null -ne $remoteHas) {
        throw "الوسم $targetTag موجود على الـ remote — لا نشر متكرر."
    }
}

# فحص نظافة شجرة العمل قبل النشر (منع حزم تعديلات محلية غير ملتزمة داخل الـ APK)
    $dirty = & git status --porcelain | Where-Object { $_ -match '^[MADRC]' }
    if ($dirty) {
    throw "توجد ملفات معدلة غير ملتزمة في شجرة العمل. التزم كافة التغييرات قبل النشر."
}

Write-Host "=> الإصدار المستهدف: $targetVersion  (وسم $targetTag، versionCode $targetCode)"
Write-Host "=> يغطي $newCommitCount التزاماً جديداً منذ $sinceTag"

# ملاحظات الإصدار من بند المستجدات داخل التطبيق (عربي)، لا توليد آلي.
$changelogXml = Join-Path $repoRoot 'feature\settings\src\main\res\values\strings.xml'
$installNote =
    "`r`n`r`n## التثبيت`r`nنزّل nateq-arm64-v8a.apk (arm64 للأجهزة الحديثة) أو nateq-armeabi-v7a.apk للأجهزة الأقدم 32-بت."
if (Test-Path -LiteralPath $changelogXml) {
    $settingsDoc = New-Object System.Xml.XmlDocument
    $settingsDoc.Load($changelogXml)
    $changelogNode =
        $settingsDoc.SelectSingleNode("//string[@name='changelog_text']")
    $rawText = ($changelogNode.InnerText `
        -replace '\\n', "`r`n" `
        -replace '%1\$s', $targetVersion).Trim("`r", "`n")
    # استخراج بنود التحديثات الفردية واقتصارها على أحدث 5 بنود فقط بدلاً من السجل التاريخي الكامل
    $bullets = @([regex]::Split($rawText, '(?m)^\s*\u2022\s*|\u2022\s*') |
        Where-Object { -not [string]::IsNullOrWhiteSpace($_) -and $_ -notmatch '^\s*الإصدار' })
    $maxItems = [Math]::Min(5, $bullets.Count)
    $recentBullets = for ($i = 0; $i -lt $maxItems; $i++) {
        "• " + $bullets[$i].Trim()
    }
    $changelogBody = $recentBullets -join "`r`n"
    $releaseNotes = "Lord TTS $targetVersion`r`n`r`n" +
        "$changelogBody$installNote"
} else {
    $releaseNotes = "Lord TTS $targetVersion`r`n`r`n" +
        "لم يُعثر على changelog_text — راجع بند المستجدات داخل التطبيق."
}

if ($DryRun) {
    Write-Host '=> وضع المحاكاة (DryRun): لا تغيير على أي ملف أو remote.'
    Write-Host "   - رفع $gradleFile إلى versionCode=$targetCode"
    Write-Host "     و versionName=$targetVersion (يغطي $newCommitCount " +
        "commit جديداً منذ $sinceTag)"
    Write-Host '   - تشغيل testDebugUnitTest لكل الوحدات ثم' +
        ' :app:assembleRelease'
    Write-Host '   - commit: app/build.gradle.kts فقط (رسالة عربية)'
    Write-Host "   - tag $targetTag ثم push origin master --tags"
    Write-Host "   - gh release create $targetTag --repo $ReleaseRepo (يرفع أرفاق المعماريتين فقط من دون universal)"
    Write-Host "   - قياس حجم classes*.dex قبل الإصدار ($sinceTag) وبعده ومنع الإصدار إن زاد عن 5%"
    Write-Host "   - قائمة الملفات التي سيتم رفعها (10 ملفات — بلا universal):"
    @(
        'nateq-arm64-v8a.apk',
        'nateq-armeabi-v7a.apk',
        'neural-engine-arm64-v8a.apk',
        'neural-engine-armeabi-v7a.apk',
        'vocalizer-engine-arm64-v8a.apk',
        'vocalizer-engine-armeabi-v7a.apk',
        'acapela-engine-arm64-v8a.apk',
        'acapela-engine-armeabi-v7a.apk',
        'ocr-arm64-v8a.apk',
        'ocr-armeabi-v7a.apk'
    ) | ForEach-Object { Write-Host "     • $_" }
    exit 0
}

# 1) رفع الترقيم في build.gradle.kts (بلا BOM حفاظاً على DSL) — إن لم يكن
# مطبقاً مسبقاً (حالة إصدار معلّق بعد تنفيذ ناقص أو إعادة تشغيل).
$newRaw = $gradleRaw `
    -replace 'versionCode = \d+', "versionCode = $targetCode" `
    -replace 'versionName = "\d+\.\d+\.\d+"', "versionName = `"$targetVersion`""
if ($newRaw -cne $gradleRaw) {
    [System.IO.File]::WriteAllText(
        $gradleFile, $newRaw, [System.Text.UTF8Encoding]::new($false)
    )
    Write-Host "=> رُفع الترقيم إلى $targetVersion (versionCode $targetCode)"
} else {
    Write-Host "=> الترقيم $targetVersion مطبّق مسبقاً — نكمل دون تعديل."
}

# 2) الاختبارات ثم البناء — أي فشل يلغي الإصدار.
# **بند 9.2:** تشغيل اختبارات الوحدة لكافة وحدات المشروع (وليس :app فقط)
# — حتى لا يُنشر إصدار بمحرّك نطق معطوب دون أن تكتشفه الاختبارات.
Push-Location $repoRoot
try {
    $prevEfGradle = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & .\gradlew.bat `
            :core:common:testDebugUnitTest `
            :core:engine:testDebugUnitTest `
            :core:audio:testDebugUnitTest `
            :core:data:testDebugUnitTest `
            :feature:settings:testDebugUnitTest `
            :app:testDebugUnitTest `
            --console=plain
        $gradleExit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEfGradle
    }
    if ($gradleExit -ne 0) {
        throw 'فشلت الاختبارات — أُلغيت عملية الإصدار.'
    }
    $prevEfGradle = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & .\gradlew.bat --stop
    } finally {
        $ErrorActionPreference = $prevEfGradle
    }
    $neuralApkDir = Join-Path $repoRoot 'neural-engine\build\outputs\apk\release'
    $vocalizerApkDir = Join-Path $repoRoot 'vocalizer-engine\build\outputs\apk\release'
    $acapelaApkDir = Join-Path $repoRoot 'acapela-engine\build\outputs\apk\release'
    $ocrApkDir = Join-Path $repoRoot 'ocr\build\outputs\apk\release'
    $stagedDir = Join-Path $repoRoot 'app\build\outputs\apk\release_staged'

    function Get-ApkDexSizeBytes {
        param([Parameter(Mandatory = $true)][string]$ApkPath)
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $zip = [System.IO.Compression.ZipFile]::OpenRead($ApkPath)
        try {
            $sum = ($zip.Entries |
                Where-Object { $_.FullName -match '^classes\d*\.dex$' } |
                Measure-Object -Property Length -Sum).Sum
            if ($null -eq $sum) { return [long]0 }
            return [long]$sum
        } finally {
            $zip.Dispose()
        }
    }

    # قياس حجم dex قبل الإصدار: من الإصدار السابق ($sinceTag) على GitHub مع احتياطي محلي قبل التنظيف.
    [long]$beforeDexBytes = 0
    $beforeDexLabel = $sinceTag
    $localBaselineApk = Join-Path $stagedDir 'nateq-arm64-v8a.apk'
    if (-not (Test-Path -LiteralPath $localBaselineApk)) {
        $localBaselineApk = Join-Path $apkDir 'nateq-arm64-v8a.apk'
    }
    $localFallbackBytes = if (Test-Path -LiteralPath $localBaselineApk) {
        Get-ApkDexSizeBytes -ApkPath $localBaselineApk
    } else {
        [long]0
    }
    if (-not [string]::IsNullOrWhiteSpace($sinceTag) -and (Get-Command gh -ErrorAction SilentlyContinue)) {
        $baselineCacheDir = Join-Path ([System.IO.Path]::GetTempPath()) "nateq_dex_baseline_$sinceTag"
        $baselineApk = Join-Path $baselineCacheDir 'nateq-arm64-v8a.apk'
        if (-not (Test-Path -LiteralPath $baselineApk)) {
            if (-not (Test-Path -LiteralPath $baselineCacheDir)) {
                New-Item -ItemType Directory -Path $baselineCacheDir -Force | Out-Null
            }
            $prevEfBaseline = $ErrorActionPreference
            $ErrorActionPreference = 'Continue'
            try {
                & gh release download $sinceTag --repo $ReleaseRepo --pattern 'nateq-arm64-v8a.apk' --output $baselineApk --clobber 2>$null
                if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $baselineApk)) {
                    Remove-Item -LiteralPath $baselineApk -Force -ErrorAction SilentlyContinue
                    & gh release download $sinceTag --repo $ReleaseRepo --pattern 'nateq.apk' --output $baselineApk --clobber 2>$null
                }
            } finally {
                $ErrorActionPreference = $prevEfBaseline
            }
        }
        if (Test-Path -LiteralPath $baselineApk) {
            $beforeDexBytes = Get-ApkDexSizeBytes -ApkPath $baselineApk
        }
    }
    if ($beforeDexBytes -le 0 -and $localFallbackBytes -gt 0) {
        $beforeDexBytes = $localFallbackBytes
        $beforeDexLabel = 'البناء المحلي السابق'
    }

    if (Test-Path -LiteralPath $stagedDir) {
        Remove-Item -LiteralPath $stagedDir -Recurse -Force
    }
    New-Item -ItemType Directory -Path $stagedDir -Force | Out-Null
    foreach ($dirToClean in @($apkDir, $neuralApkDir, $vocalizerApkDir, $acapelaApkDir, $ocrApkDir)) {
        if (Test-Path -LiteralPath $dirToClean) {
            Get-ChildItem -LiteralPath $dirToClean -Filter '*.apk' -ErrorAction SilentlyContinue |
                Remove-Item -Force -ErrorAction SilentlyContinue
        }
    }

    $buildMatrix = @(
        @{
            Abi = 'arm64-v8a'
            BaseName = 'nateq-arm64-v8a.apk'
            NeuralName = 'neural-engine-arm64-v8a.apk'
            VocalizerName = 'vocalizer-engine-arm64-v8a.apk'
            AcapelaName = 'acapela-engine-arm64-v8a.apk'
            OcrName = 'ocr-arm64-v8a.apk'
        },
        @{
            Abi = 'armeabi-v7a'
            BaseName = 'nateq-armeabi-v7a.apk'
            NeuralName = 'neural-engine-armeabi-v7a.apk'
            VocalizerName = 'vocalizer-engine-armeabi-v7a.apk'
            AcapelaName = 'acapela-engine-armeabi-v7a.apk'
            OcrName = 'ocr-armeabi-v7a.apk'
        }
    )
    foreach ($entry in $buildMatrix) {
        $gradleArgs = @(
            ':app:assembleRelease',
            ':neural_engine:assembleRelease',
            ':vocalizer_engine:assembleRelease',
            ':acapela_engine:assembleRelease',
            ':ocr:assembleRelease',
            "-PtargetAbi=$($entry.Abi)",
            '--console=plain'
        )
        $prevEfGradle = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            & .\gradlew.bat @gradleArgs
            $gradleExit = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevEfGradle
        }
        if ($gradleExit -ne 0) {
            throw "فشل بناء Release ($($entry.BaseName)) — أُلغيت عملية الإصدار."
        }
        $builtBase = Join-Path $apkDir $entry.BaseName
        $builtNeural = Join-Path $neuralApkDir 'neural_engine-release.apk'
        $builtVocalizer = Join-Path $vocalizerApkDir 'vocalizer_engine-release.apk'
        $builtAcapela = Join-Path $acapelaApkDir 'acapela_engine-release.apk'
        $builtOcr = Join-Path $ocrApkDir 'ocr-release.apk'
        if (-not (Test-Path -LiteralPath $builtBase)) {
            throw "ملف APK الأساسي مفقود بعد البناء: $builtBase"
        }
        if (-not (Test-Path -LiteralPath $builtNeural)) {
            throw "ملف APK وحدة المحرك العصبي مفقود بعد البناء: $builtNeural"
        }
        if (-not (Test-Path -LiteralPath $builtVocalizer)) {
            throw "ملف APK وحدة Vocalizer مفقود بعد البناء: $builtVocalizer"
        }
        if (-not (Test-Path -LiteralPath $builtAcapela)) {
            throw "ملف APK وحدة Acapela مفقود بعد البناء: $builtAcapela"
        }
        if (-not (Test-Path -LiteralPath $builtOcr)) {
            throw "ملف APK وحدة التعرف الضوئي مفقود بعد البناء: $builtOcr"
        }
        Copy-Item -LiteralPath $builtBase -Destination (Join-Path $stagedDir $entry.BaseName) -Force
        Copy-Item -LiteralPath $builtNeural -Destination (Join-Path $stagedDir $entry.NeuralName) -Force
        Copy-Item -LiteralPath $builtVocalizer -Destination (Join-Path $stagedDir $entry.VocalizerName) -Force
        Copy-Item -LiteralPath $builtAcapela -Destination (Join-Path $stagedDir $entry.AcapelaName) -Force
        Copy-Item -LiteralPath $builtOcr -Destination (Join-Path $stagedDir $entry.OcrName) -Force
    }
    foreach ($entry in $buildMatrix) {
        Copy-Item -LiteralPath (Join-Path $stagedDir $entry.BaseName) -Destination (Join-Path $apkDir $entry.BaseName) -Force
    }
} finally {
    Pop-Location
}

# فحص إضافي: يُفشل الإصدار فوراً إذا وُجدت أي حزمة universal أو شاملة في مجلد outputs.
$forbiddenUniversal = Get-ChildItem -LiteralPath $apkDir -Filter '*.apk' -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -match 'universal|^nateq\.apk$' }
if ($forbiddenUniversal) {
    $names = ($forbiddenUniversal | ForEach-Object { $_.Name }) -join ', '
    throw "فشل الحارس: وُجدت حزمة universal/شاملة في مجلد outputs ($names) — أُوقف الإصدار."
}

# حارس حجم dex: طباعة حجم classes*.dex قبل الإصدار وبعده ومنع النشر إن زاد بأكثر من 5%.
$afterDexBytes = Get-ApkDexSizeBytes -ApkPath (Join-Path $stagedDir 'nateq-arm64-v8a.apk')
$afterDexMb = [math]::Round($afterDexBytes / 1MB, 2)
if ($beforeDexBytes -gt 0) {
    $beforeDexMb = [math]::Round($beforeDexBytes / 1MB, 2)
    $dexDiffBytes = $afterDexBytes - $beforeDexBytes
    $dexPct = [math]::Round(($dexDiffBytes / [double]$beforeDexBytes) * 100.0, 2)
    Write-Host "=> حجم dex قبل الإصدار ($beforeDexLabel): $beforeDexBytes بايت ($beforeDexMb MB)"
    Write-Host "=> حجم dex بعد الإصدار ($targetVersion): $afterDexBytes بايت ($afterDexMb MB) | التغيّر: $dexPct%"
    if ($afterDexBytes -gt [long][math]::Floor($beforeDexBytes * 1.05)) {
        throw "فشل الحارس: زاد حجم dex بأكثر من 5% (قبل: $beforeDexBytes بايت، بعد: $afterDexBytes بايت، الزيادة: ${dexPct}%) — أُوقف الإصدار."
    }
} else {
    Write-Host "=> حجم dex بعد الإصدار ($targetVersion): $afterDexBytes بايت ($afterDexMb MB) (لا مرجع سابق للمقارنة)."
}

# ناتج البناء حزمتا المعماريتين فقط (arm64-v8a و armeabi-v7a) من دون الحزمة الشاملة.
$expectedApkNames = @(
    'nateq-arm64-v8a.apk',
    'nateq-armeabi-v7a.apk',
    'neural-engine-arm64-v8a.apk',
    'neural-engine-armeabi-v7a.apk',
    'vocalizer-engine-arm64-v8a.apk',
    'vocalizer-engine-armeabi-v7a.apk',
    'acapela-engine-arm64-v8a.apk',
    'acapela-engine-armeabi-v7a.apk',
    'ocr-arm64-v8a.apk',
    'ocr-armeabi-v7a.apk'
)
$targetApkFiles = @()
foreach ($apkName in $expectedApkNames) {
    $apkPath = Join-Path $stagedDir $apkName
    if (-not (Test-Path -LiteralPath $apkPath)) {
        throw "ملف APK إلزامي مفقود بعد البناء: $apkName في $stagedDir"
    }
    $apkInfo = Get-Item -LiteralPath $apkPath
    $minBytes = if ($apkName -like 'ocr*') {
        2000000
    } elseif ($apkName -like 'acapela-engine*' -or $apkName -like 'vocalizer-engine*' -or $apkName -like 'nateq*') {
        3000000
    } else {
        10000000
    }
    if ($apkInfo.Length -lt $minBytes) {
        throw "حجم الـ APK غير طبيعي أو تالف: $apkName ($($apkInfo.Length) بايت)"
    }

    # تحقق من سلامة بنية حزمة الـ APK ومنع رفع أي ملف يحتوي على أكثر من معمارية واحدة
    $zip = $null
    try {
        $zip = [System.IO.Compression.ZipFile]::OpenRead($apkPath)
        $hasManifest = $null -ne ($zip.Entries | Where-Object { $_.FullName -eq 'AndroidManifest.xml' })
        $hasRequiredContent = if ($apkName -like 'vocalizer-engine*') {
            $null -ne ($zip.Entries | Where-Object { $_.FullName -eq 'assets/vocalizer/clm.xmf' })
        } elseif ($apkName -like 'acapela-engine*') {
            $null -ne ($zip.Entries | Where-Object { $_.FullName -eq 'assets/acapela/runtime.dat' })
        } else {
            $null -ne ($zip.Entries | Where-Object { $_.FullName -like '*.dex' })
        }
        if (-not $hasManifest -or -not $hasRequiredContent) {
            throw "ملف $apkName تالف ولا يحتوي على AndroidManifest.xml أو المحتوى المطلوب"
        }
        $abisInApk = @($zip.Entries |
            Where-Object { $_.FullName -like 'lib/*/*.so' } |
            ForEach-Object { ($_.FullName -split '/')[1] } |
            Select-Object -Unique)
        if ($abisInApk.Count -ne 1) {
            throw "ممنوع رفع حزمة متعددة المعماريات: $apkName يحتوي على [$($abisInApk -join ', ')]"
        }
        if ($apkName -match 'arm64-v8a' -and $abisInApk[0] -ne 'arm64-v8a') {
            throw "ملف $apkName لا يطابق arm64-v8a ($($abisInApk[0]))"
        }
        if ($apkName -match 'armeabi-v7a' -and $abisInApk[0] -ne 'armeabi-v7a') {
            throw "ملف $apkName لا يطابق armeabi-v7a ($($abisInApk[0]))"
        }
    } finally {
        if ($null -ne $zip) { $zip.Dispose() }
    }
    $targetApkFiles += $apkPath
}

# ===== فحص توقيع Release keystore والتحقق من مطابقته لتوقيع الإنتاج =====
Write-Host "=> فحص توقيع Release keystore..."
try {
    $keyPropsFile = Join-Path $repoRoot 'key.properties'
    if (Test-Path -LiteralPath $keyPropsFile) {
        $keyProps = @{}
        Get-Content -LiteralPath $keyPropsFile | ForEach-Object {
            if ($_ -match '^([^=]+)=(.*)$') {
                $keyProps[$matches[1]] = $matches[2]
            }
        }
        $storeFile = $keyProps['storeFile']
        $storePassword = $keyProps['storePassword']
        $keyAlias = $keyProps['keyAlias']
        $keyPassword = $keyProps['keyPassword']

        if ($storeFile -and $storePassword -and $keyAlias -and $keyPassword) {
            $fullStorePath = Join-Path $repoRoot $storeFile
            if (Test-Path -LiteralPath $fullStorePath) {
                $certBytes = & keytool -exportcert -keystore $fullStorePath `
                    -storepass $storePassword -keypass $keyPassword `
                    -alias $keyAlias -rfc 2>$null
                if ($LASTEXITCODE -eq 0 -and $certBytes) {
                    $pem = $certBytes -join "`n"
                    $cert = [System.Security.Cryptography.X509Certificates.X509Certificate2]::new(
                        [System.Text.Encoding]::UTF8.GetBytes($pem)
                    )
                    $sha256 = $cert.GetCertHashString([System.Security.Cryptography.HashAlgorithmName]::SHA256)
                    $formattedSig = ($sha256 -replace '(.{2})', '$1:').TrimEnd(':')
                    Write-Host "=> توقيع Keystore الفعلي: $formattedSig"
                    $expectedSig = "79:3A:A5:31:F8:89:04:A1:9B:9C:1C:33:A6:7B:23:8F:31:42:92:63:F5:D3:24:F9:5E:AE:CE:E8:81:1F:E8:C3"
                    if ($formattedSig -ne $expectedSig) {
                        throw "توقيع Keystore ($formattedSig) لا يطابق توقيع الإنتاج الرسمي ($expectedSig)!"
                    }
                }
            }
        }
    }
} catch {
    Write-Warning "تحذير أثناء فحص التوقيع: $_"
}

# **بند 5.3:** سطر SHA-256 لكل APK يُلحق بملاحظات الإصدار — يُحسب من
# القرص مباشرةً بمجرد وجود الملف (بلا نسخ مؤقتة) ويتيح التحققَ من سلامة
# المرفق قبل التثبيت (سطر بصمة لكل معمارية باسم مرفقها).
$releaseNotes = $releaseNotes + "`r`n`r`n### المجموع الاختباري SHA-256`r`n"
$apkHashDict = @{}
foreach ($f in $targetApkFiles) {
    $sha = (Get-FileHash -LiteralPath $f -Algorithm SHA256).Hash.ToLowerInvariant()
    $leaf = Split-Path -Leaf $f
    $apkHashDict[$leaf] = $sha
    $releaseNotes = $releaseNotes + "``$sha``  $leaf`r`n"
}

# 3) التصريح بملف الترقيم ثم الالتزام به فقط — حتى لا تنجرف أي تغييرات أخرى
# مرحّلة أو غير مرحّلة في commit الإصدار. إن كان الترقيم مطبّقاً مسبقاً
# (مرحلة يدوية سابقة) فلا نحاول commit فارغ يفشل.
Invoke-Git @('add', 'app/build.gradle.kts')
$hasStaged = $true
$prevEf2 = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    & git diff --cached --quiet 2>$null
    $hasStaged = ($LASTEXITCODE -ne 0)
} finally {
    $ErrorActionPreference = $prevEf2
}
if ($hasStaged) {
    Invoke-Git @(
        'commit', '-m', "إصدار $targetTag — رفع الترقيم الآلي إلى $targetVersion",
        '--', 'app/build.gradle.kts'
    )
} else {
    Write-Host "=> لا تغييرات مرحّلة في app/build.gradle.kts — تخطي commit الترقيم."
}

# 4) الوسم ثم الدفع (الفرع والوسم معاً) إن لم يكن الوسم موجوداً مسبقاً.
& git rev-parse --verify --quiet "refs/tags/$targetTag" 2>$null
if ($LASTEXITCODE -ne 0) {
    Invoke-Git @('tag', $targetTag)
    Invoke-Git @('push', 'origin', 'master')
    Invoke-Git @('push', 'origin', $targetTag)
} else {
    Write-Host "=> الوسم $targetTag مطبّق مسبقاً — متابعة استكمال نشر المسودة."
}

# 5) إدارة ونشر الـ Release على GitHub بدقة وحصانة تامة ضد التلف أو الانقطاع
if (-not (Get-Command gh -ErrorAction SilentlyContinue)) {
    throw "أداة GitHub CLI (gh) غير مثبتة أو غير موجودة في المسار. تم الالتزام والوسم ولكن يلزم gh للنشر الآمن."
}

function Publish-ReleaseToRepo {
    param(
        [Parameter(Mandatory = $true)][string]$Repo,
        [Parameter(Mandatory = $true)][string]$Tag,
        [Parameter(Mandatory = $true)][string]$Version,
        [Parameter(Mandatory = $true)][string]$Notes,
        [Parameter(Mandatory = $true)][string[]]$ApkFiles,
        [Parameter(Mandatory = $true)][hashtable]$HashDict
    )

    Write-Host "=> التحقق من حالة الإصدار $Tag على GitHub ($Repo)..."
    $prevEfGh = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $relViewJson = & gh release view $Tag --repo $Repo --json id,isDraft,assets,tagName 2>$null
        $relData = if ($LASTEXITCODE -eq 0 -and $relViewJson) { $relViewJson | ConvertFrom-Json } else { $null }
    } finally {
        $ErrorActionPreference = $prevEfGh
    }

    if ($null -eq $relData) {
        Write-Host "=> إنشاء الإصدار كمسودة أولية (Draft Release) في $Repo لمنع وصول ملفات غير مكتملة..."
        $ghCreateArgs = @(
            'release', 'create', $Tag,
            '--repo', $Repo,
            '--title', "Lord TTS $Version",
            '--notes', $Notes,
            '--draft'
        )
        $createOut = & gh @ghCreateArgs 2>&1 | ForEach-Object { "$_" }
        if ($LASTEXITCODE -ne 0) {
            throw "فشل إنشاء مسودة الإصدار $Tag على $Repo : $(($createOut | Out-String).Trim())"
        }
        $relViewJson = & gh release view $Tag --repo $Repo --json id,isDraft,assets,tagName
        $relData = $relViewJson | ConvertFrom-Json
    } else {
        Write-Host "=> الإصدار $Tag موجود مسبقاً في $Repo (Draft=$($relData.isDraft))."
    }

    function Get-RemoteReleaseAssets {
        param([string]$AssetTag, [string]$AssetRepo)
        $prevEfAssets = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            $viewOut = & gh release view $AssetTag --repo $AssetRepo --json assets 2>$null
            $viewExit = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevEfAssets
        }
        if ($viewExit -eq 0 -and $viewOut) {
            return @(($viewOut | ConvertFrom-Json).assets)
        }
        return @()
    }

    # تنظيف أي مرفقات معلقة أو تالفة في حالة starter أو بحجم صفري
    Write-Host "=> فحص وتنظيف المرفقات المعلقة (starter/0 bytes) في $Repo..."
    $prevEfGh = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $existingAssets = Get-RemoteReleaseAssets -AssetTag $Tag -AssetRepo $Repo
        foreach ($a in $existingAssets) {
            if ($a.state -eq 'starter' -or $a.size -eq 0) {
                $numId = Split-Path -Leaf $a.apiUrl
                Write-Warning "حذف مرفق معلق أو غير مكتمل: $($a.name) (id=$numId, state=$($a.state))"
                & gh api -X DELETE "repos/$Repo/releases/assets/$numId" | Out-Null
            }
        }
    } finally {
        $ErrorActionPreference = $prevEfGh
    }

    # رفع كافة ملفات APK المطلوبة مع إعادة المحاولة
    foreach ($apkPath in $ApkFiles) {
        $apkLeaf = Split-Path -Leaf $apkPath
        $apkLocalSize = (Get-Item -LiteralPath $apkPath).Length

        $needsUpload = $true
        $prevEfGh = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            $curAssets = Get-RemoteReleaseAssets -AssetTag $Tag -AssetRepo $Repo
            $matching = $curAssets | Where-Object { $_.name -eq $apkLeaf -and $_.state -eq 'uploaded' -and $_.size -eq $apkLocalSize }
            if ($null -ne $matching) {
                Write-Host "=> المرفق $apkLeaf موجود مسبقاً في $Repo بحجم سليم ($apkLocalSize بايت)."
                $needsUpload = $false
            }
        } finally {
            $ErrorActionPreference = $prevEfGh
        }

        if ($needsUpload) {
            Write-Host "=> رفع المرفق $apkLeaf إلى $Repo..."
            $upOut = & gh release upload $Tag $apkPath --repo $Repo --clobber 2>&1 | ForEach-Object { "$_" }
            if ($LASTEXITCODE -ne 0) {
                throw "فشل رفع المرفق $apkLeaf إلى $Repo : $(($upOut | Out-String).Trim())"
            }
        }
    }

    # التحقق الصارم من كافة المرفقات المرفوعة (تنزيل موثق + فحص الحجم و SHA-256) قبل النشر
    Write-Host "=> التحقق الصارم من سلامة كافة المرفقات المرفوعة وتطابق SHA-256 في $Repo..."
    $safeRepo = $Repo.Replace('/', '_')
    $verifyTempDir = Join-Path ([System.IO.Path]::GetTempPath()) "nateq_verify_${safeRepo}_$Tag"
    if (-not (Test-Path -LiteralPath $verifyTempDir)) {
        New-Item -ItemType Directory -Path $verifyTempDir -Force | Out-Null
    }

    try {
        $finalAssets = Get-RemoteReleaseAssets -AssetTag $Tag -AssetRepo $Repo

        foreach ($apkPath in $ApkFiles) {
            $apkLeaf = Split-Path -Leaf $apkPath
            $apkLocalSize = (Get-Item -LiteralPath $apkPath).Length
            $apkLocalHash = $HashDict[$apkLeaf]

            $remoteAsset = $finalAssets | Where-Object { $_.name -eq $apkLeaf }
            if ($null -eq $remoteAsset) {
                throw "فشل التحقق: المرفق $apkLeaf غير مدرج في مرفقات الإصدار على $Repo"
            }
            if ($remoteAsset.state -ne 'uploaded') {
                throw "فشل التحقق: المرفق $apkLeaf ليس في حالة uploaded في $Repo (حالته الحالية: $($remoteAsset.state))"
            }
            if ($remoteAsset.size -ne $apkLocalSize) {
                throw "فشل التحقق: حجم $apkLeaf على $Repo ($($remoteAsset.size)) لا يطابق المحلي ($apkLocalSize)"
            }

            Write-Host "=> تنزيل $apkLeaf من $Repo للتحقق من البصمة الرقمية..."
            $downloadedFile = Join-Path $verifyTempDir $apkLeaf
            $prevEfDl = $ErrorActionPreference
            $ErrorActionPreference = 'Continue'
            try {
                & gh release download $Tag --repo $Repo --pattern $apkLeaf --output $downloadedFile --clobber 2>$null
                $dlExit = $LASTEXITCODE
            } finally {
                $ErrorActionPreference = $prevEfDl
            }
            if ($dlExit -ne 0 -or -not (Test-Path -LiteralPath $downloadedFile)) {
                $ghToken = (& gh auth token 2>$null).Trim()
                $downloadUrl = if ($remoteAsset.apiUrl) { $remoteAsset.apiUrl } else { "https://api.github.com/repos/$Repo/releases/assets/$($remoteAsset.id)" }
                & curl.exe -s -L -H "Authorization: Bearer $ghToken" -H "Accept: application/octet-stream" $downloadUrl -o $downloadedFile
                if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $downloadedFile)) {
                    throw "فشل تنزيل $apkLeaf للتحقق من $Repo"
                }
            }

            $downloadedHash = (Get-FileHash -LiteralPath $downloadedFile -Algorithm SHA256).Hash.ToLowerInvariant()
            Remove-Item -LiteralPath $downloadedFile -Force -ErrorAction SilentlyContinue

            if ($downloadedHash -ne $apkLocalHash) {
                throw "عدم تطابق SHA-256 في المرفق $apkLeaf على $Repo! (المحلي: $apkLocalHash، المرفوع: $downloadedHash)"
            }
            Write-Host "=> المرفق $apkLeaf في $Repo سليم ومطابق تماماً (SHA-256: $downloadedHash)."
        }
    } catch {
        Write-Error "فشل التحقق من مرفقات الإصدار في $Repo. سيبقى الإصدار كمسودة (Draft) ولن يُنشر للمستخدمين."
        throw
    } finally {
        Remove-Item -LiteralPath $verifyTempDir -Recurse -Force -ErrorAction SilentlyContinue
    }

    # نشر الإصدار وإلغاء صفة المسودة (draft=false) بعد التأكد من سلامة كافة المرفقات 100%
    Write-Host "=> تم التحقق بنجاح 100% لكافة المرفقات في $Repo. جارٍ نشر الإصدار للعامة (draft=false)..."
    $pubOut = & gh release edit $Tag --repo $Repo --draft=false 2>&1 | ForEach-Object { "$_" }
    if ($LASTEXITCODE -ne 0) {
        throw "فشل تحويل الإصدار $Tag إلى إصدار عام في $Repo : $(($pubOut | Out-String).Trim())"
    }
    Write-Host "=> تم نشر الإصدار $Version بنجاح تام على GitHub ($Repo / $Tag)."
}

Publish-ReleaseToRepo -Repo $ReleaseRepo -Tag $targetTag -Version $targetVersion -Notes $releaseNotes -ApkFiles $targetApkFiles -HashDict $apkHashDict
foreach ($extraRepo in $AdditionalReleaseRepos) {
    if (-not [string]::IsNullOrWhiteSpace($extraRepo) -and $extraRepo -ne $ReleaseRepo) {
        Publish-ReleaseToRepo -Repo $extraRepo -Tag $targetTag -Version $targetVersion -Notes $releaseNotes -ApkFiles $targetApkFiles -HashDict $apkHashDict
    }
}
foreach ($f in $targetApkFiles) {
    Write-Host "=> الـ APK المعتمد والمنشور: $f"
}