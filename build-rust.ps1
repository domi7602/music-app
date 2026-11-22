$ErrorActionPreference = "Stop"

$env:PATH = [System.Environment]::GetEnvironmentVariable("Path", "Machine") + ";" + [System.Environment]::GetEnvironmentVariable("Path", "User")
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_JAR = "$env:ANDROID_HOME\platforms\android-35\android.jar"
$env:ANDROID_NDK_HOME = "$env:ANDROID_HOME\ndk\29.0.14206865"

Push-Location "$PSScriptRoot\rust"
try {
    cargo ndk -t arm64-v8a -t x86_64 -o ..\app\src\main\jniLibs build --release
}
finally {
    Pop-Location
}
