<#
.SYNOPSIS
    Build ReadestForVIVOX6D APK using isolated portable JDK 17 + Android SDK in .local-toolchain
    without modifying any system environment variables (JAVA_HOME / PATH remain untouched).
#>
param(
    [ValidateSet("debug", "release", "test", "clean")]
    [string]$Task = "debug"
)

$ErrorActionPreference = "Stop"
$ProjectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$Toolchain = Join-Path $ProjectRoot ".local-toolchain"

# Prefer isolated local toolchain if present; fall back to existing env vars
$PortableJdk = Join-Path $Toolchain "jdk17"
$PortableSdk = Join-Path $Toolchain "android-sdk"
$PortableGradle = Join-Path $Toolchain "gradle\bin\gradle.bat"

if (Test-Path (Join-Path $PortableJdk "bin\java.exe")) {
    $env:JAVA_HOME = $PortableJdk
    $env:PATH = "$PortableJdk\bin;$env:PATH"
}
if (Test-Path $PortableSdk) {
    $env:ANDROID_HOME = $PortableSdk
    $env:ANDROID_SDK_ROOT = $PortableSdk
    $escapedSdk = $PortableSdk.Replace("\", "\\")
    Set-Content -Path (Join-Path $ProjectRoot "local.properties") -Value "sdk.dir=$escapedSdk" -Encoding ASCII
}

$GradleCmd = if (Test-Path (Join-Path $ProjectRoot "gradlew.bat")) {
    Join-Path $ProjectRoot "gradlew.bat"
} elseif (Test-Path $PortableGradle) {
    $PortableGradle
} else {
    "gradle"
}

$GradleTask = switch ($Task) {
    "debug"   { "assembleDebug" }
    "release" { "assembleRelease" }
    "test"    { "testDebugUnitTest" }
    "clean"   { "clean" }
}

Push-Location $ProjectRoot
try {
    & $GradleCmd $GradleTask --no-daemon
} finally {
    Pop-Location
}
