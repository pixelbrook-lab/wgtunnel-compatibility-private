param(
    [Parameter(Mandatory=$true)][string]$Compiler,
    [Parameter(Mandatory=$true)][string]$Sysroot,
    [Parameter(Mandatory=$true)][string]$Target,
    [Parameter(Mandatory=$true)][string]$Destination,
    [Parameter(Mandatory=$true)][string]$BuildDirectory,
    [Parameter(Mandatory=$true)][string]$PackageName,
    [string]$CFlags,
    [string]$LinkFlags
)
$ErrorActionPreference = 'Stop'
# A Gradle launched from PowerShell 7 can pass its module path to Windows PowerShell.
Import-Module (Join-Path $PSHOME 'Modules/Microsoft.PowerShell.Utility')

$ProgressPreference = 'SilentlyContinue'
$goVersion = '1.24.4'
$goRoot = Join-Path $BuildDirectory "go-$goVersion"
$marker = Join-Path $goRoot '.prepared'
New-Item -ItemType Directory -Force $BuildDirectory, $Destination | Out-Null
if (-not (Test-Path -LiteralPath $marker)) {
    $archive = Join-Path $BuildDirectory "go$goVersion.windows-amd64.zip"
    $versions = Invoke-RestMethod 'https://go.dev/dl/?mode=json&include=all'
    $package = $versions | Where-Object version -eq "go$goVersion" | ForEach-Object files |
        Where-Object { $_.os -eq 'windows' -and $_.arch -eq 'amd64' -and $_.kind -eq 'archive' } |
        Select-Object -First 1
    if (-not $package) { throw 'Pinned Go toolchain metadata was not found.' }
    if (-not (Test-Path -LiteralPath $archive)) {
        & curl.exe --fail --location --retry 2 --max-time 180 "https://dl.google.com/go/$($package.filename)" --output "$archive.tmp"
        if ($LASTEXITCODE -ne 0) { throw 'Go toolchain download failed.' }
        Move-Item -LiteralPath "$archive.tmp" -Destination $archive -Force
    }
    if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash.ToLowerInvariant() -ne $package.sha256) {
        throw 'Go archive SHA256 mismatch.'
    }
    $extract = Join-Path $BuildDirectory 'go-extract'
    New-Item -ItemType Directory -Force $extract | Out-Null
    & tar.exe -xf $archive -C $extract
    if ($LASTEXITCODE -ne 0) { throw 'Go toolchain extraction failed.' }
    if (Test-Path -LiteralPath $goRoot) { throw "Incomplete toolchain at $goRoot; use a fresh build directory." }
    Move-Item -LiteralPath (Join-Path $extract 'go') -Destination $goRoot
    $patch = Join-Path $PSScriptRoot 'goruntime-boottime-over-monotonic.diff'
    Push-Location $goRoot
    try {
        & git apply --check --ignore-space-change $patch
        if ($LASTEXITCODE -ne 0) { throw 'Go runtime patch validation failed.' }
        & git apply --ignore-space-change $patch
        if ($LASTEXITCODE -ne 0) { throw 'Go runtime patch failed.' }
        Set-Content -LiteralPath $marker -Value $package.sha256
    } finally { Pop-Location }
}
$env:GOROOT = $goRoot
$env:GOOS = 'android'
$env:GOARCH = 'arm64'
$env:CGO_ENABLED = '1'
$env:GOTOOLCHAIN = 'local'
$env:CC = $Compiler
$env:CGO_CFLAGS = "--target=$Target `"--sysroot=$Sysroot`" $CFlags `"-I$PSScriptRoot/vpn`""
$env:CGO_LDFLAGS = "--target=$Target `"--sysroot=$Sysroot`" " + ($LinkFlags -replace '-Wl,--build-id=\S+', '-Wl,--build-id=none') + ' -Wl,-soname=libam-go.so'
Push-Location $PSScriptRoot
try {
    & (Join-Path $goRoot 'bin/go.exe') build -tags linux,notest,cgo "-ldflags=-X github.com/amnezia-vpn/amneziawg-go/ipc.socketDirectory=/data/data/$PackageName/cache/amneziawg -buildid=" -v -trimpath -buildvcs=false -o (Join-Path $Destination 'libam-go.so') -buildmode c-shared
    if ($LASTEXITCODE -ne 0) { throw 'AmneziaWG Go build failed.' }
} finally { Pop-Location }

