$ErrorActionPreference = "Stop"

$nativeDir = $PSScriptRoot
$repoRoot = (Resolve-Path (Join-Path $nativeDir "..\..")).Path
$benchDir = Join-Path $nativeDir "bench"
$jniDir = Join-Path $nativeDir "jni"
$outDir = Join-Path $nativeDir "build\bench"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

# Locate JDK home (prefer platform-specific entries over generic JAVA_HOME)
$javaHome = $null
$localProps = Join-Path $repoRoot "local.properties"
$propPlatform = @()
$propGeneric = @()
if (Test-Path $localProps) {
    foreach ($line in Get-Content $localProps) {
        if ($line -match '^\s*JAVA_HOME_WINDOWS_X64\s*=\s*(.+)$') {
            $propPlatform += ($Matches[1].Trim() -replace '\\:', ':' -replace '\\\\', '\')
        } elseif ($line -match '^\s*JAVA_HOME\s*=\s*(.+)$') {
            $propGeneric += ($Matches[1].Trim() -replace '\\:', ':' -replace '\\\\', '\')
        }
    }
}
$candidates = @($env:JAVA_HOME_WINDOWS_X64, $env:JAVA_HOME) + $propPlatform + $propGeneric
foreach ($bin in @("javac", "java")) {
    $cmd = Get-Command $bin -ErrorAction SilentlyContinue
    if ($cmd) { $candidates += (Split-Path (Split-Path $cmd.Source -Parent) -Parent) }
}
foreach ($c in $candidates) {
    if ($c -and (Test-Path (Join-Path $c "include\jni.h")) -and (Test-Path (Join-Path $c "lib\jvm.lib"))) {
        $javaHome = $c
        break
    }
}
if (-not $javaHome) {
    throw "Cannot locate JDK (need include\jni.h and lib\jvm.lib). Set JAVA_HOME."
}

$outExe = Join-Path $outDir "jni_bench_runner.exe"
$sources = @(Get-ChildItem -Path $benchDir -Filter "*.c" | Sort-Object Name | ForEach-Object { $_.FullName })
$sources += (Join-Path $jniDir "jni_string_util.c")

$cArgs = @(
    "-std=gnu99", "-Os", "-DNDEBUG", "-Wall", "-Wextra",
    "-I$jniDir",
    "-I$benchDir",
    "-I$(Join-Path $javaHome 'include')",
    "-I$(Join-Path $javaHome 'include\win32')"
) + $sources + @(
    "-L$(Join-Path $javaHome 'lib')",
    "-ljvm",
    "-o", $outExe
)

if (Get-Command zig -ErrorAction SilentlyContinue) {
    & zig cc -target x86_64-windows-gnu -fno-sanitize=undefined @cArgs
} elseif (Get-Command clang -ErrorAction SilentlyContinue) {
    & clang @cArgs
} elseif (Get-Command gcc -ErrorAction SilentlyContinue) {
    & gcc @cArgs
} else {
    throw "No C compiler found (tried zig, clang, gcc)."
}
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$prevPath = $env:PATH
try {
    $env:PATH = "$(Join-Path $javaHome 'bin\server');$(Join-Path $javaHome 'bin');$prevPath"
    & $outExe
    exit $LASTEXITCODE
} finally {
    $env:PATH = $prevPath
}
