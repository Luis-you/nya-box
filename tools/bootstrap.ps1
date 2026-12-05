param([string]$AndroidSdk = "$env:LOCALAPPDATA/Android/Sdk")
$ErrorActionPreference = 'Stop'
$workspace = Split-Path -Parent $PSScriptRoot
$downloads = Join-Path $PSScriptRoot 'downloads'
New-Item -ItemType Directory -Force $downloads | Out-Null
function Get-VerifiedArchive([string]$Url, [string]$Name, [string]$Sha256, [string]$Destination) {
    $archive = Join-Path $downloads $Name
    if (-not (Test-Path -LiteralPath $archive)) { Invoke-WebRequest -Uri $Url -OutFile $archive }
    if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash -ne $Sha256) { throw "Checksum mismatch: $Name" }
    Expand-Archive -LiteralPath $archive -DestinationPath $Destination -Force
}
Get-VerifiedArchive 'https://github.com/Kitware/CMake/releases/download/v3.31.6/cmake-3.31.6-windows-x86_64.zip' 'cmake-3.31.6-windows-x86_64.zip' 'd163cd3ab4959b0a53fa8988f2ddbd2e6c501658201e6a154386bad9dbe4f836' (Join-Path $PSScriptRoot 'cmake')
Get-VerifiedArchive 'https://github.com/ninja-build/ninja/releases/download/v1.12.1/ninja-win.zip' 'ninja-win-1.12.1.zip' 'f550fec705b6d6ff58f2db3c374c2277a37691678d6aba463adcbb129108467a' (Join-Path $PSScriptRoot 'ninja')
if (-not (Test-Path -LiteralPath $AndroidSdk)) { throw "Android SDK directory does not exist: $AndroidSdk" }
$cmakePath = Join-Path $PSScriptRoot 'cmake/cmake-3.31.6-windows-x86_64'
$properties = @("sdk.dir=$($AndroidSdk.Replace('\','/'))", "cmake.dir=$($cmakePath.Replace('\','/'))")
[System.IO.File]::WriteAllLines((Join-Path $workspace 'local.properties'), $properties, (New-Object System.Text.UTF8Encoding($false)))
Write-Output 'Tool bootstrap complete. Requires JDK 17, Android SDK licenses, platform 36 and NDK 29.0.14206865.'
