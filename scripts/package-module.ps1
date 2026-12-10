param(
    [string]$ApkPath = "app\build\outputs\apk\debug\app-debug.apk",
    [string]$OutZip = "build\AnyIMS-PoC1-module.zip"
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$absApk = Join-Path $root $ApkPath
$absOut = Join-Path $root $OutZip
$stage = Join-Path $root "build\module-stage"

if (!(Test-Path $absApk)) {
    throw "APK not found at $absApk. Build :app:assembleDebug first."
}

if (Test-Path $stage) { Remove-Item -Recurse -Force $stage }
New-Item -ItemType Directory -Force -Path $stage | Out-Null
Copy-Item -Recurse -Force (Join-Path $root "module\*") $stage

# Ensure UNIX LF line endings for all Android shell scripts, XMLs & module.prop
Get-ChildItem -Recurse -File $stage | Where-Object {
    $_.Extension -in @(".sh", ".xml", ".prop")
} | ForEach-Object {
    $text = [System.IO.File]::ReadAllText($_.FullName).Replace("`r`n", "`n")
    [System.IO.File]::WriteAllText($_.FullName, $text, (New-Object System.Text.UTF8Encoding($false)))
}

$apkDir = Join-Path $stage "system\system_ext\priv-app\AnyIMS"
New-Item -ItemType Directory -Force -Path $apkDir | Out-Null
Copy-Item -Force $absApk (Join-Path $apkDir "AnyIMS.apk")

$outDir = Split-Path -Parent $absOut
if (!(Test-Path $outDir)) { New-Item -ItemType Directory -Force -Path $outDir | Out-Null }
if (Test-Path $absOut) { Remove-Item -Force $absOut }

# Build standard ZIP with forward slashes (important for Android unzip / KSU / Magisk!)
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($absOut, [System.IO.Compression.ZipArchiveMode]::Create)
try {
    $files = Get-ChildItem -Recurse -File $stage
    foreach ($file in $files) {
        $relPath = $file.FullName.Substring($stage.Length + 1).Replace('\', '/')
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $file.FullName, $relPath, [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
    }
} finally {
    $zip.Dispose()
}

Write-Output "Packaged module: $absOut ($([math]::Round((Get-Item $absOut).Length / 1KB, 1)) KB)"
