# Builds the signed release APK and Play bundle with the passwords saved by save-signing-password.ps1.
# The passwords go only to this build's environment and are cleared afterwards.
#   powershell -NoProfile -ExecutionPolicy Bypass -File tools\sign-release.ps1
$ErrorActionPreference = 'Stop'
$dir = Join-Path $env:LOCALAPPDATA 'SelfWatch'
$storeFile = Join-Path $dir 'signing-store.dat'
if (-not (Test-Path $storeFile)) { throw 'No saved password: run tools\save-signing-password.ps1 first.' }
function Read-Saved([string]$file) {
    $secure = Get-Content $file | ConvertTo-SecureString
    $ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    try { [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr) } finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr) }
}
$repo = Split-Path $PSScriptRoot -Parent
$env:SELFWATCH_KEYSTORE = Join-Path $repo 'keys\selfwatch-release.jks'
$env:SELFWATCH_KEY_ALIAS = 'selfwatch'
$env:SELFWATCH_KEYSTORE_PASSWORD = Read-Saved $storeFile
$keyFile = Join-Path $dir 'signing-key.dat'
$env:SELFWATCH_KEY_PASSWORD = if (Test-Path $keyFile) { Read-Saved $keyFile } else { $env:SELFWATCH_KEYSTORE_PASSWORD }
Push-Location $repo
try {
    & .\gradlew.bat -q :app:assembleRelease :app:bundleRelease
    if ($LASTEXITCODE -ne 0) { throw "Gradle failed ($LASTEXITCODE)" }
    Get-ChildItem app\build\outputs\apk\release\*.apk, app\build\outputs\bundle\release\*.aab | Format-Table Name, Length, LastWriteTime
} finally {
    Pop-Location
    Remove-Item Env:SELFWATCH_KEYSTORE_PASSWORD, Env:SELFWATCH_KEY_PASSWORD -ErrorAction SilentlyContinue
}
