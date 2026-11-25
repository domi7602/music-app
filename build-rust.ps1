param(
    [string[]]$Abi = @("arm64-v8a", "x86_64")
)

$ErrorActionPreference = "Stop"

$env:PATH = [System.Environment]::GetEnvironmentVariable("Path", "Machine") + ";" + [System.Environment]::GetEnvironmentVariable("Path", "User")
$cargoBin = Join-Path $env:USERPROFILE ".cargo\bin"
if (Test-Path $cargoBin) {
    $env:PATH = "$cargoBin;$env:PATH"
}

$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:ANDROID_JAR = "$env:ANDROID_HOME\platforms\android-35\android.jar"
$env:ANDROID_NDK_HOME = "$env:ANDROID_HOME\ndk\29.0.14206865"

if (-not (Get-Command dlltool.exe -ErrorAction SilentlyContinue)) {
    $toolsDir = Join-Path $PSScriptRoot "rust\.tools"
    $dlltoolShim = Join-Path $toolsDir "dlltool.exe"
    if (-not (Test-Path $dlltoolShim)) {
        $llvmDlltool = Join-Path $env:ANDROID_NDK_HOME "toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-dlltool.exe"
        if (Test-Path $llvmDlltool) {
            New-Item -ItemType Directory -Force -Path $toolsDir | Out-Null
            Copy-Item $llvmDlltool $dlltoolShim -Force
        }
    }
    if (Test-Path $dlltoolShim) {
        $env:PATH = "$toolsDir;$env:PATH"
    }
}

$selectedAbis = @()
foreach ($entry in $Abi) {
    foreach ($part in ($entry -split ",")) {
        $trimmed = $part.Trim()
        if ($trimmed -and ($selectedAbis -notcontains $trimmed)) {
            $selectedAbis += $trimmed
        }
    }
}
if ($selectedAbis.Count -eq 0) {
    throw "No target ABI specified."
}

$libraryName = "libklang_offline_rust.so"
$buildId = [Guid]::NewGuid().ToString("N")
$buildRoot = Join-Path $PSScriptRoot "rust\target\jniLibs-build-$buildId"
$buildOutputDir = Join-Path $buildRoot "output"
$jniLibsDir = Join-Path $PSScriptRoot "app\src\main\jniLibs"
$jniLibsParent = Split-Path -Parent $jniLibsDir
$stageDir = Join-Path $jniLibsParent ".jniLibs-stage-$buildId"
$backupDir = Join-Path $jniLibsParent ".jniLibs-backup-$buildId"
$installed = $false
$backedUp = $false

function Assert-SelectedAbiLibraries {
    param(
        [string]$Root,
        [string[]]$Abis
    )

    foreach ($targetAbi in $Abis) {
        $libraryPath = Join-Path (Join-Path $Root $targetAbi) $libraryName
        if (-not (Test-Path -LiteralPath $libraryPath -PathType Leaf)) {
            throw "Missing native library for ABI '$targetAbi': $libraryPath"
        }
        if ((Get-Item -LiteralPath $libraryPath).Length -eq 0) {
            throw "Empty native library for ABI '$targetAbi': $libraryPath"
        }
    }
}

$ndkArgs = @()
foreach ($a in $selectedAbis) {
    $ndkArgs += @("-t", $a)
}
$ndkArgs += @("-o", $buildOutputDir, "build", "--release")

New-Item -ItemType Directory -Path $buildRoot -Force | Out-Null
try {
    Push-Location "$PSScriptRoot\rust"
    try {
        & cargo ndk @ndkArgs
        if ($LASTEXITCODE -ne 0) {
            throw "cargo ndk failed with exit code $LASTEXITCODE"
        }
    }
    finally {
        Pop-Location
    }

    Assert-SelectedAbiLibraries -Root $buildOutputDir -Abis $selectedAbis

    New-Item -ItemType Directory -Path $jniLibsParent -Force | Out-Null
    New-Item -ItemType Directory -Path $stageDir -Force | Out-Null
    foreach ($targetAbi in $selectedAbis) {
        Copy-Item -LiteralPath (Join-Path $buildOutputDir $targetAbi) -Destination $stageDir -Recurse -Force
    }
    Assert-SelectedAbiLibraries -Root $stageDir -Abis $selectedAbis

    $stagedAbis = @(Get-ChildItem -LiteralPath $stageDir -Directory | Select-Object -ExpandProperty Name)
    if ($stagedAbis.Count -ne $selectedAbis.Count) {
        throw "Staged ABI directories do not match the selected ABIs."
    }

    if (Test-Path -LiteralPath $jniLibsDir) {
        Move-Item -LiteralPath $jniLibsDir -Destination $backupDir
        $backedUp = $true
    }
    Move-Item -LiteralPath $stageDir -Destination $jniLibsDir
    $installed = $true

    Write-Host "Installed native libraries for $($selectedAbis -join ', ') in $jniLibsDir"
}
finally {
    if ($backedUp -and (Test-Path -LiteralPath $backupDir)) {
        if ($installed) {
            try { Remove-Item -LiteralPath $backupDir -Recurse -Force -ErrorAction Stop }
            catch { Write-Warning "Backup konnte nicht entfernt werden: $($_.Exception.Message)" }
        }
        elseif (-not (Test-Path -LiteralPath $jniLibsDir)) {
            try { Move-Item -LiteralPath $backupDir -Destination $jniLibsDir -ErrorAction Stop }
            catch { Write-Warning "Backup konnte nicht wiederhergestellt werden: $($_.Exception.Message)" }
        }
    }
    try {
        if (Test-Path -LiteralPath $stageDir) {
            Remove-Item -LiteralPath $stageDir -Recurse -Force -ErrorAction Stop
        }
    }
    catch { Write-Warning "Stage-Verzeichnis konnte nicht entfernt werden: $($_.Exception.Message)" }
    try {
        if (Test-Path -LiteralPath $buildRoot) {
            Remove-Item -LiteralPath $buildRoot -Recurse -Force -ErrorAction Stop
        }
    }
    catch { Write-Warning "Build-Verzeichnis konnte nicht entfernt werden: $($_.Exception.Message)" }
}
