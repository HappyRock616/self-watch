# Saves the Self Watch release keystore passwords for this Windows account, once.
# They are encrypted with Windows DPAPI: only your Windows login on this PC can read them.
# Stored in %LOCALAPPDATA%\SelfWatch (never in the repo). Run again to change them; delete the folder to forget them.
$ErrorActionPreference = 'Stop'
$dir = Join-Path $env:LOCALAPPDATA 'SelfWatch'
New-Item -ItemType Directory -Force $dir | Out-Null
$store = Read-Host 'Self Watch keystore password' -AsSecureString
$key = Read-Host 'Key password (Enter if the same)' -AsSecureString
$store | ConvertFrom-SecureString | Set-Content (Join-Path $dir 'signing-store.dat')
$keyFile = Join-Path $dir 'signing-key.dat'
if ($key.Length -gt 0) { $key | ConvertFrom-SecureString | Set-Content $keyFile }
elseif (Test-Path $keyFile) { Remove-Item $keyFile }
Write-Host 'Saved. Only your Windows login on this PC can read it. You can close this tab.'
