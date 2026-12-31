<#!
.SYNOPSIS
Compiles the Media3 AV1 extension Java sources for the S1059 native AAR builder.

.DESCRIPTION
Step one of two: clones the media3 checkout at the app's pin (when absent) into the WSL home,
compiles decoder_av1's Java half against the Gradle-cached media3 artifacts and stages
classes.jar + AndroidManifest.xml for scripts/builders/build-dav1d-av1.sh.

Exit codes:
  0  staged
  1  JDK, android.jar or a media3 artifact is missing
  2  the media3 checkout or its AV1 sources are unavailable
  3  javac failed
  4  jar creation or staging failed
#>
[CmdletBinding()]
param(
    [string]$Media3Dir = '',
    [string]$CompileSdk = 'android-37.0',
    [string]$Media3Version = '1.11.1'
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Save-FmsFileDoUrl -Value Invoke-WebRequest }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')
if ([string]::IsNullOrWhiteSpace($Media3Dir)) {
    $Media3Dir = "`$HOME/media3-$Media3Version"
}
. "$PSScriptRoot\..\utils\project-paths.ps1"
$ProjectRoot = Get-ProjectRoot
$Scratch = Join-Path $ProjectRoot 'temp\S1059'
$SrcDir = Join-Path $Scratch 'av1-src'
$ClassesDir = Join-Path $Scratch 'av1-classes'
$CpDir = Join-Path $Scratch 'av1-classpath'
$JarPath = Join-Path $Scratch 'classes.jar'
$ManifestPath = Join-Path $Scratch 'AndroidManifest.xml'

New-FmsFileDoItem -ItemType Directory -Force -Path $Scratch | Out-Null
$javaHome = $env:JAVA_HOME
if (-not $javaHome -or -not (Test-FmsFileDoPath (Join-Path $javaHome 'bin\javac.exe'))) {
    Write-Error "JAVA_HOME does not point at a JDK with javac: '$javaHome'" -ErrorAction Continue
    exit 1
}
$javac = Join-Path $javaHome 'bin\javac.exe'
$jar = Join-Path $javaHome 'bin\jar.exe'
$androidJar = Join-Path $env:LOCALAPPDATA "Android\Sdk\platforms\$CompileSdk\android.jar"
if (-not (Test-FmsFileDoPath $androidJar)) {
    Write-Error "android.jar not found for $CompileSdk at $androidJar" -ErrorAction Continue
    exit 1
}

$gradleHome = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $env:USERPROFILE '.gradle' }
$cacheRoot = Join-Path $gradleHome 'caches\modules-2\files-2.1'
Remove-FmsFileDoItem -Path $CpDir -Permanent -IgnoreErrors
New-FmsFileDoItem -ItemType Directory -Force -Path $CpDir | Out-Null
$wanted = @('media3-decoder', 'media3-exoplayer', 'media3-common')
$cpEntries = @($androidJar)
foreach ($name in $wanted) {
    $artifactDir = Join-Path $cacheRoot "androidx.media3\$name\$Media3Version"
    $aar = if (Test-FmsFileDoPath $artifactDir) {
        Get-FmsFileDoChildItem -Path $artifactDir -Filter '*.aar' -Recurse -ErrorAction SilentlyContinue -File | Select-Object -First 1
    } else { $null }
    $aarPath = if ($aar) {
        $aar.FullName
    } else {
        $dl = Join-Path $CpDir "$name-$Media3Version.aar"
        $url = "https://dl.google.com/dl/android/maven2/androidx/media3/$name/$Media3Version/$name-$Media3Version.aar"
        Save-FmsFileDoUrl -Uri $url -OutFile $dl
        $dl
    }
    if (-not (Test-FmsFileDoPath $aarPath)) {
        Write-Error "artifact missing and download failed: ${name}:${Media3Version}" -ErrorAction Continue
        exit 1
    }
    $extract = Join-Path $CpDir $name
    Expand-FmsFileDoZip -Archive $aarPath -Destination $extract -Force
    $classes = Join-Path $extract 'classes.jar'
    if (-not (Test-FmsFileDoPath $classes)) {
        Write-Error "no classes.jar inside $aarPath" -ErrorAction Continue
        exit 1
    }
    $cpEntries += $classes
}
$annotationJar = $null
foreach ($annSub in @('androidx.annotation\annotation-jvm', 'androidx.annotation\annotation')) {
    $annotationRoot = Join-Path $cacheRoot $annSub
    if (Test-FmsFileDoPath $annotationRoot) {
        $annotationJar = Get-FmsFileDoChildItem -Path $annotationRoot -Filter '*.jar' -Recurse -ErrorAction SilentlyContinue -File |
            Where-Object { $_.Name -notmatch 'sources|javadoc' } |
            Sort-Object FullName -Descending |
            Select-Object -First 1
        if ($annotationJar) { break }
    }
}
if (-not $annotationJar) {
    $annVer = '1.9.1'
    $annPath = Join-Path $CpDir "annotation-jvm-$annVer.jar"
    Save-FmsFileDoUrl -Uri "https://dl.google.com/dl/android/maven2/androidx/annotation/annotation-jvm/$annVer/annotation-jvm-$annVer.jar" -OutFile $annPath
    $cpEntries += $annPath
} else {
    $cpEntries += $annotationJar.FullName
}
# Dav1dDecoder imports Guava's Preconditions; resolve from Gradle cache or Maven Central.
$guavaRoot = Join-Path $cacheRoot 'com.google.guava\guava'
$guavaJar = if (Test-FmsFileDoPath $guavaRoot) {
    Get-FmsFileDoChildItem -Path $guavaRoot -Filter 'guava-*-android.jar' -Recurse -ErrorAction SilentlyContinue -File |
        Where-Object { $_.Name -notmatch 'sources|javadoc' } |
        Sort-Object FullName -Descending |
        Select-Object -First 1
} else { $null }
if (-not $guavaJar) {
    $guavaVer = '33.8.0-android'
    $guavaPath = Join-Path $CpDir "guava-$guavaVer.jar"
    Save-FmsFileDoUrl -Uri "https://repo1.maven.org/maven2/com/google/guava/guava/$guavaVer/guava-$guavaVer.jar" -OutFile $guavaPath
    $cpEntries += $guavaPath
} else {
    $cpEntries += $guavaJar.FullName
}

Remove-FmsFileDoItem -Path $SrcDir -Permanent -IgnoreErrors
New-FmsFileDoItem -ItemType Directory -Force -Path $SrcDir | Out-Null
# The checkout must match the app's media3 pin: 1.11.0 reflects Libdav1dVideoRenderer, which an
# older branch does not contain.
wsl bash -c "[ -d $Media3Dir/.git ] || git clone -q --depth 1 --branch $Media3Version https://github.com/androidx/media.git $Media3Dir"
$tag = (wsl bash -c "git -C $Media3Dir describe --tags --exact-match" 2>$null)
if ($LASTEXITCODE -ne 0 -or $tag -ne $Media3Version) {
    Write-Error "media3 checkout $Media3Dir is at '$tag', expected $Media3Version" -ErrorAction Continue
    exit 2
}
$wslSrc = "$Media3Dir/libraries/decoder_av1/src/main/java"
$wslDest = wsl wslpath -a ($SrcDir -replace '\\', '/')
if (-not $wslDest) {
    Write-Error 'wslpath failed' -ErrorAction Continue
    exit 2
}
wsl bash -c "cp -r '$wslSrc/.' '$wslDest/'"
if ($LASTEXITCODE -ne 0) {
    Write-Error "could not copy AV1 sources out of $wslSrc" -ErrorAction Continue
    exit 2
}
$sources = Get-FmsFileDoChildItem -Path $SrcDir -Filter '*.java' -Recurse -File
if ($sources.Count -eq 0) {
    Write-Error "no AV1 Java sources landed in $SrcDir" -ErrorAction Continue
    exit 2
}
Remove-FmsFileDoItem -Path $ClassesDir -Permanent -IgnoreErrors
New-FmsFileDoItem -ItemType Directory -Force -Path $ClassesDir | Out-Null
$sourceList = Join-Path $Scratch 'av1-sources.txt'
$sources.FullName | Set-FmsFileDoContent -Path $sourceList -Encoding UTF8
$javacExit = Invoke-FmsFileDoRunLogged -FilePath $javac -ArgumentList @(
    '-nowarn', '-source', '11', '-target', '11', '-encoding', 'UTF-8',
    '-classpath', ($cpEntries -join ';'), '-d', $ClassesDir, "@$sourceList"
) -LogPath (Join-Path $Scratch 'av1-javac.log')
if ($javacExit -ne 0) {
    Write-Error "javac failed - see $Scratch\av1-javac.log" -ErrorAction Continue
    exit 3
}
Remove-FmsFileDoItem -Path $JarPath -Permanent -IgnoreErrors
& $jar --create --file $JarPath -C $ClassesDir .
if ($LASTEXITCODE -ne 0 -or -not (Test-FmsFileDoPath $JarPath)) {
    Write-Error 'jar creation failed' -ErrorAction Continue
    exit 4
}
if (-not (& $jar --list --file $JarPath | Select-String -SimpleMatch 'androidx/media3/decoder/av1/Libdav1dVideoRenderer.class')) {
    Write-Error 'classes.jar lacks Libdav1dVideoRenderer - DefaultRenderersFactory would never load it' -ErrorAction Continue
    exit 4
}
@'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="androidx.media3.decoder.av1">
    <uses-sdk android:minSdkVersion="23" />
</manifest>
'@ | Set-FmsFileDoContent -Path $ManifestPath -Encoding UTF8
wsl bash -c 'mkdir -p $HOME/av1-build/stage-in'
$jarWsl = wsl wslpath -a ($JarPath -replace '\\', '/')
$manifestWsl = wsl wslpath -a ($ManifestPath -replace '\\', '/')
$stageIn = '$HOME/av1-build/stage-in'
wsl bash -c ("cp '$jarWsl' " + $stageIn + "/classes.jar && cp '$manifestWsl' " + $stageIn + '/AndroidManifest.xml')
if ($LASTEXITCODE -ne 0) {
    Write-Error 'could not stage AV1 classes in WSL' -ErrorAction Continue
    exit 4
}
Write-Host "[OK] staged $($sources.Count) AV1 source file(s) at $stageIn"
