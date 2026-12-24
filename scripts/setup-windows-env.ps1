# Installs the Android SDK and accepts its licenses for the current user.
[CmdletBinding()]
param([switch]$Build, [switch]$Install)
$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
$tools = Join-Path $env:LOCALAPPDATA 'Way4Skydive\Tools'
$gradle = Join-Path $tools 'gradle-8.9'
$latest = Join-Path $sdk 'cmdline-tools\latest'
$manager = Join-Path $latest 'bin\sdkmanager.bat'

function Find-Jdk17 {
    $paths = @($env:JAVA_HOME, [Environment]::GetEnvironmentVariable('JAVA_HOME', 'User'))
    $paths += @(Get-ChildItem "$env:ProgramFiles\Eclipse Adoptium\jdk-17*" -Directory -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -ExpandProperty FullName)
    foreach ($dir in $paths) {
        if ($dir -and (Test-Path "$dir\bin\javac.exe") -and
            (Select-String -Path "$dir\release" -Pattern '^JAVA_VERSION="17[."]' -Quiet)) { return $dir }
    }
}

function Expand-ToolDownload([string]$Url, [string]$Folder, [string]$Hash) {
    $file = Join-Path $Folder 'download.zip'
    & curl.exe --fail --location --retry 3 --output $file $Url
    if ($LASTEXITCODE -ne 0) { throw "Download failed: $Url" }
    if ($Hash -and (Get-FileHash $file -Algorithm SHA256).Hash -ne $Hash) { throw 'SHA256 mismatch' }
    Expand-Archive -LiteralPath $file -DestinationPath $Folder -Force
}

$java = Find-Jdk17
if (!$java) {
    & winget install --id EclipseAdoptium.Temurin.17.JDK --exact --accept-source-agreements --accept-package-agreements
    $java = Find-Jdk17
    if (!$java) { throw 'Install Temurin JDK 17 and run this script again.' }
}
$env:JAVA_HOME = $java
$env:ANDROID_HOME = $sdk
$env:ANDROID_SDK_ROOT = $sdk
New-Item -ItemType Directory -Force -Path $tools, "$sdk\cmdline-tools" | Out-Null
$temp = Join-Path $tools ([guid]::NewGuid().ToString())
New-Item -ItemType Directory -Path $temp | Out-Null
try {
    if (!(Test-Path $manager)) {
        if (Test-Path $latest) { throw "Incomplete tools at $latest. Check that folder before retrying." }
        Expand-ToolDownload 'https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip' $temp ''
        Move-Item -LiteralPath "$temp\cmdline-tools" -Destination $latest
    }
    if (!(Test-Path "$gradle\bin\gradle.bat")) {
        if (Test-Path $gradle) { throw "Incomplete Gradle at $gradle" }
        Expand-ToolDownload 'https://services.gradle.org/distributions/gradle-8.9-bin.zip' $temp 'd725d707bfabd4dfdc958c624003b3c80accc03f7037b5122c4b1d0ef15cecab'
        Move-Item -LiteralPath "$temp\gradle-8.9" -Destination $gradle
    }
} finally {
    if ((Resolve-Path -LiteralPath $temp).Path -eq $temp -and (Split-Path $temp -Parent) -eq $tools) {
        Remove-Item -LiteralPath $temp -Recurse -Force
    }
}
1..100 | ForEach-Object { 'y' } | & $manager "--sdk_root=$sdk" --licenses
if ($LASTEXITCODE -ne 0) { throw 'SDK license acceptance failed' }
& $manager "--sdk_root=$sdk" 'platform-tools' 'platforms;android-35' 'build-tools;34.0.0' 'build-tools;35.0.0'
if ($LASTEXITCODE -ne 0) { throw 'SDK installation failed' }
$entries = @("$java\bin", "$gradle\bin", "$sdk\platform-tools", "$latest\bin")
$userPath = [Environment]::GetEnvironmentVariable('Path', 'User') -split ';'
$newPath = ($entries + @($userPath | Where-Object { $_ -and $_ -notin $entries })) -join ';'
[Environment]::SetEnvironmentVariable('JAVA_HOME', $java, 'User')
[Environment]::SetEnvironmentVariable('ANDROID_HOME', $sdk, 'User')
[Environment]::SetEnvironmentVariable('ANDROID_SDK_ROOT', $sdk, 'User')
[Environment]::SetEnvironmentVariable('Path', $newPath, 'User')
$env:Path = ($entries -join ';') + ';' + $env:Path
Push-Location $project
try {
    if ($Build -or $Install) {
        & "$gradle\bin\gradle.bat" :app:assembleDebug
        if ($LASTEXITCODE -ne 0) { throw 'Gradle build failed' }
    }
    if ($Install) {
        & "$sdk\platform-tools\adb.exe" install -r app/build/outputs/apk/debug/app-debug.apk
        if ($LASTEXITCODE -ne 0) { throw 'APK installation failed' }
    }
} finally { Pop-Location }
Write-Host 'gradle :app:assembleDebug'
Write-Host 'adb install -r app/build/outputs/apk/debug/app-debug.apk'
