param([string]$SdkPath, [string]$JavaHomePath, [string]$GradlePath, [string]$ApiBaseUrl, [switch]$Offline)
$ErrorActionPreference = 'Stop'
$projectRoot = $PSScriptRoot
Set-Location -LiteralPath $projectRoot
if (-not $JavaHomePath) {
    $JavaHomePath = $env:JAVA_HOME
    if (-not $JavaHomePath) {
        $studioJbr = @('C:\Program Files\Android\Android Studio1\jbr','C:\Program Files\Android\Android Studio\jbr') | Where-Object { Test-Path -LiteralPath (Join-Path $_ 'bin\java.exe') } | Select-Object -First 1
        $JavaHomePath = $studioJbr
    }
}
if (-not $JavaHomePath) { throw 'Укажите -JavaHomePath с путем к JDK 17 или новее.' }
if (-not $SdkPath) { $SdkPath = $env:ANDROID_HOME }
if (-not $SdkPath) { $SdkPath = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
if (-not (Test-Path -LiteralPath (Join-Path $SdkPath 'platforms\android-36.1\android.jar'))) { throw 'Требуется Android SDK Platform 36.1. Укажите -SdkPath.' }
$env:JAVA_HOME = $JavaHomePath
$env:ANDROID_HOME = $SdkPath
$env:GRADLE_USER_HOME = Join-Path $projectRoot '.build\gradle-home'
$sharedCache = Join-Path $env:USERPROFILE '.gradle\caches'
if (Test-Path -LiteralPath (Join-Path $sharedCache 'modules-2')) { $env:GRADLE_RO_DEP_CACHE = $sharedCache }
New-Item -ItemType Directory -Force -Path (Join-Path $projectRoot '.build') | Out-Null
$debugKey = Join-Path $projectRoot '.build\debug.keystore'
if (-not (Test-Path -LiteralPath $debugKey)) {
    & (Join-Path $JavaHomePath 'bin\keytool.exe') -genkeypair -keystore $debugKey -alias androiddebugkey -storepass android -keypass android -dname 'CN=Android Debug,O=Android,C=US' -keyalg RSA -keysize 2048 -validity 10000
    if ($LASTEXITCODE -ne 0) { throw 'Не удалось создать ключ отладочной сборки.' }
}
if (-not $GradlePath) {
    $GradlePath = Get-ChildItem -LiteralPath (Join-Path $env:USERPROFILE '.gradle\wrapper\dists\gradle-9.4.1-bin') -Recurse -Filter gradle.bat -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName
}
if (-not $GradlePath) {
    if (Test-Path -LiteralPath (Join-Path $projectRoot 'gradlew.bat')) { $GradlePath = Join-Path $projectRoot 'gradlew.bat' }
    else { throw 'Требуется Gradle 9.4.1. Укажите -GradlePath или установите его через Android Studio.' }
}
$buildArgs = @('assembleDebug','assembleDebugAndroidTest','lintDebug','wrapper','--gradle-version','9.4.1','--gradle-distribution-sha256-sum','2ab2958f2a1e51120c326cad6f385153bb11ee93b3c216c5fccebfdfbb7ec6cb','--no-daemon','--console=plain')
if ($Offline) { $buildArgs += '--offline' }
if ($ApiBaseUrl) { $buildArgs += "-PapiBaseUrl=$ApiBaseUrl" }
& $GradlePath @buildArgs
if ($LASTEXITCODE -ne 0) { throw 'Сборка не завершена. См. сообщения Gradle.' }
$releaseDir = Join-Path $projectRoot 'dist'
New-Item -ItemType Directory -Force -Path $releaseDir | Out-Null
$apkMetadata = Get-Content -LiteralPath (Join-Path $projectRoot 'app\build\outputs\apk\debug\output-metadata.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$apkVersion = $apkMetadata.elements[0].versionName
$apkName = if ($ApiBaseUrl) { "kvarta-$apkVersion-kz.apk" } else { "kvarta-$apkVersion-offline.apk" }
Copy-Item -LiteralPath (Join-Path $projectRoot 'app\build\outputs\apk\debug\app-debug.apk') -Destination (Join-Path $releaseDir $apkName) -Force
Get-FileHash -LiteralPath (Join-Path $releaseDir $apkName) -Algorithm SHA256
