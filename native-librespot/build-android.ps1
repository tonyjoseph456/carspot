$ErrorActionPreference = "Stop"

$ndkBin = "C:\Program Files\Unity\Hub\Editor\6000.4.4f1-x86_64\Editor\Data\PlaybackEngines\AndroidPlayer\NDK\toolchains\llvm\prebuilt\windows-x86_64\bin"

if (-not (Test-Path "$ndkBin\clang.exe")) {
    throw "Android NDK clang not found at $ndkBin"
}

$dlltoolDir = Join-Path $env:TEMP "carspot-dlltool"
New-Item -ItemType Directory -Force -Path $dlltoolDir | Out-Null
$srcDlltool = Join-Path $ndkBin "llvm-dlltool.exe"
$dstDlltool = Join-Path $dlltoolDir "dlltool.exe"
if (-not (Test-Path $dstDlltool) -or ((Get-Item $srcDlltool).Length -ne (Get-Item $dstDlltool).Length)) {
    Copy-Item -Force $srcDlltool $dstDlltool
}
foreach ($dll in @("libwinpthread-1.dll", "libxml2.dll")) {
    $srcDll = Join-Path $ndkBin $dll
    $dstDll = Join-Path $dlltoolDir $dll
    if ((Test-Path $srcDll) -and (-not (Test-Path $dstDll) -or ((Get-Item $srcDll).Length -ne (Get-Item $dstDll).Length))) {
        Copy-Item -Force $srcDll $dstDll
    }
}

$env:PATH = "$env:USERPROFILE\.cargo\bin;$dlltoolDir;$env:PATH"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$jniLibsRoot = Join-Path (Split-Path -Parent $scriptDir) "app\src\main\jniLibs"

Push-Location $scriptDir
try {
    # arm64-v8a
    $env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = "$ndkBin\aarch64-linux-android26-clang.cmd"
    $env:CC_aarch64_linux_android = "$ndkBin\clang.exe"
    $env:CFLAGS_aarch64_linux_android = "--target=aarch64-linux-android26"
    $env:AR_aarch64_linux_android = "$ndkBin\llvm-ar.exe"
    $env:RANLIB_aarch64_linux_android = "$ndkBin\llvm-ranlib.exe"

    Write-Host "Building libcarspot_native.so for aarch64-linux-android..."
    cargo build --release --target aarch64-linux-android
    if ($LASTEXITCODE -ne 0) { throw "arm64-v8a build failed with exit code $LASTEXITCODE" }

    $arm64Out = Join-Path $jniLibsRoot "arm64-v8a"
    New-Item -ItemType Directory -Force -Path $arm64Out | Out-Null
    Copy-Item -Force "target\aarch64-linux-android\release\libcarspot_native.so" (Join-Path $arm64Out "libcarspot_native.so")

    # armeabi-v7a
    $env:CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER = "$ndkBin\armv7a-linux-androideabi26-clang.cmd"
    $env:CC_armv7_linux_androideabi = "$ndkBin\clang.exe"
    $env:CFLAGS_armv7_linux_androideabi = "--target=armv7a-linux-androideabi26"
    $env:AR_armv7_linux_androideabi = "$ndkBin\llvm-ar.exe"
    $env:RANLIB_armv7_linux_androideabi = "$ndkBin\llvm-ranlib.exe"

    Write-Host "Building libcarspot_native.so for armv7-linux-androideabi..."
    cargo build --release --target armv7-linux-androideabi
    if ($LASTEXITCODE -ne 0) { throw "armeabi-v7a build failed with exit code $LASTEXITCODE" }

    $armv7Out = Join-Path $jniLibsRoot "armeabi-v7a"
    New-Item -ItemType Directory -Force -Path $armv7Out | Out-Null
    Copy-Item -Force "target\armv7-linux-androideabi\release\libcarspot_native.so" (Join-Path $armv7Out "libcarspot_native.so")

    Write-Host "Built and copied native libraries successfully."
}
finally {
    Pop-Location
}
