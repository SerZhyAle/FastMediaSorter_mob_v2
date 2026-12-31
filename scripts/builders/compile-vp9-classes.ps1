<#
.SYNOPSIS
    Compiles the Media3 VP9 decoder module's Java half into classes.jar
    and writes the AAR manifest beside it, ready for build-libvpx-vp9.sh to package.

.DESCRIPTION
    androidx.media3 publishes no decoder extension artifact on any Maven repository -
    the group index lists media3-decoder and nothing else - so the VP9 Java half has to
    be compiled from the Media3 checkout matching the app's pin.

    Compilation runs on Windows because the WSL guest has neither a JDK nor a Linux
    Android SDK, and both already exist on this side.

    Output (consumed by build-libvpx-vp9.sh through VP9_STAGE_IN):
      <WSL>:~/vpx-build/stage-in/classes.jar
      <WSL>:~/vpx-build/stage-in/AndroidManifest.xml

.PARAMETER Media3Dir
    WSL path to the Media3 git checkout matching Media3Version. Defaults to '$HOME/media3-<Media3Version>'.

.PARAMETER CompileSdk
    Android SDK platform directory name providing android.jar. Defaults to 'android-37.0'.

.PARAMETER Media3Version
    Media3 version tag to clone/verify and resolve cached AARs against. Defaults to '1.11.1'.

.EXAMPLE
    pwsh -NoProfile -File scripts/builders/compile-vp9-classes.ps1

.NOTES
    Exit codes:
      0  classes.jar and AndroidManifest.xml were written to the staging directory.
      1  the JDK, android.jar or a required media3 artifact could not be located.
      2  the media3 checkout or its VP9 sources could not be copied out of WSL.
      3  javac failed.
      4  the jar could not be written, lacked LibvpxVideoRenderer, or staging into WSL failed.
#>

[CmdletBinding()]
param(
    [string]$Media3Dir = '',
    [string]$CompileSdk = 'android-37.0',
    [string]$Media3Version = '1.11.1'
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Get-FmsFileDoItemFact -Value Get-Item; Set-Alias -Name Save-FmsFileDoUrl -Value Invoke-WebRequest }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')
if ([string]::IsNullOrWhiteSpace($Media3Dir)) {
    $Media3Dir = "`$HOME/media3-$Media3Version"
}
. "$PSScriptRoot\..\utils\project-paths.ps1"
$ProjectRoot = Get-ProjectRoot

$Scratch = Join-Path $ProjectRoot 'temp\S5247\vp9'
$SrcDir = Join-Path $Scratch 'vp9-src'
$ClassesDir = Join-Path $Scratch 'vp9-classes'
$CpDir = Join-Path $Scratch 'vp9-classpath'
$JarPath = Join-Path $Scratch 'classes.jar'
$ManifestPath = Join-Path $Scratch 'AndroidManifest.xml'

New-FmsFileDoItem -ItemType Directory -Force -Path $Scratch | Out-Null

# ---- locate the toolchain -----------------------------------------------------
$javaHome = $env:JAVA_HOME
if (-not $javaHome -or -not (Test-FmsFileDoPath (Join-Path $javaHome 'bin\javac.exe'))) {
    Write-Error "JAVA_HOME does not point at a JDK with javac: '$javaHome'" -ErrorAction Continue
    exit 1
}
$javac = Join-Path $javaHome 'bin\javac.exe'
$jar = Join-Path $javaHome 'bin\jar.exe'

$sdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
$androidJar = Join-Path $sdkRoot "platforms\$CompileSdk\android.jar"
if (-not (Test-FmsFileDoPath $androidJar)) {
    Write-Error "android.jar not found for $CompileSdk at $androidJar" -ErrorAction Continue
    exit 1
}

# ---- gather the compile classpath --------------------------------------------
$gradleHome = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $env:USERPROFILE '.gradle' }
$cacheRoot = Join-Path $gradleHome 'caches\modules-2\files-2.1'
Remove-FmsFileDoItem -Path $CpDir -Permanent -IgnoreErrors
New-FmsFileDoItem -ItemType Directory -Force -Path $CpDir | Out-Null

$wanted = @('media3-decoder', 'media3-exoplayer', 'media3-common')
$cpEntries = @($androidJar)
foreach ($name in $wanted) {
    $dir = Join-Path $cacheRoot "androidx.media3\$name\$Media3Version"
    $aar = if (Test-FmsFileDoPath $dir) {
        Get-FmsFileDoChildItem -Path $dir -Filter '*.aar' -Recurse -ErrorAction SilentlyContinue -File | Select-Object -First 1
    } else { $null }
    $aarPath = if ($aar) {
        $aar.FullName
    } else {
        $dl = Join-Path $CpDir "$name-$Media3Version.aar"
        $url = "https://dl.google.com/dl/android/maven2/androidx/media3/$name/$Media3Version/$name-$Media3Version.aar"
        try {
            Save-FmsFileDoUrl -Uri $url -OutFile $dl
        } catch {
            Write-Error "artifact not in Gradle cache ($dir) and download failed: $_" -ErrorAction Continue
            exit 1
        }
        $dl
    }
    if (-not (Test-FmsFileDoPath $aarPath)) {
        Write-Error "artifact not found: ${name}:${Media3Version}" -ErrorAction Continue
        exit 1
    }
    $extract = Join-Path $CpDir $name
    New-FmsFileDoItem -ItemType Directory -Force -Path $extract | Out-Null
    Expand-FmsFileDoZip -Archive $aarPath -Destination $extract -Force
    $inner = Join-Path $extract 'classes.jar'
    if (-not (Test-FmsFileDoPath $inner)) {
        Write-Error "no classes.jar inside $aarPath" -ErrorAction Continue
        exit 1
    }
    $renamed = Join-Path $CpDir "$name.jar"
    Move-FmsFileDoItem -Source $inner -Destination $renamed -Replace -Permanent
    $cpEntries += $renamed
}

$annotationJar = $null
foreach ($annSub in @('androidx.annotation\annotation-jvm', 'androidx.annotation\annotation')) {
    $annRoot = Join-Path $cacheRoot $annSub
    if (Test-FmsFileDoPath $annRoot) {
        $annotationJar = Get-FmsFileDoChildItem -Path $annRoot -Filter '*.jar' -Recurse -ErrorAction SilentlyContinue -File |
            Where-Object { $_.Name -notmatch 'sources|javadoc' } |
            Sort-Object FullName -Descending |
            Select-Object -First 1
        if ($annotationJar) { break }
    }
}
if (-not $annotationJar) {
    $annVer = '1.9.1'
    $annPath = Join-Path $CpDir "annotation-jvm-$annVer.jar"
    try {
        Save-FmsFileDoUrl -Uri "https://dl.google.com/dl/android/maven2/androidx/annotation/annotation-jvm/$annVer/annotation-jvm-$annVer.jar" -OutFile $annPath
    } catch {
        Write-Error "annotation-jvm jar missing from cache and download failed: $_" -ErrorAction Continue
        exit 1
    }
    $cpEntries += $annPath
} else {
    $cpEntries += $annotationJar.FullName
}

foreach ($extraPkg in @('org.checkerframework\checker-qual', 'com.google.errorprone\error_prone_annotations')) {
    $pkgDir = Join-Path $cacheRoot $extraPkg
    if (Test-FmsFileDoPath $pkgDir) {
        $extraJar = Get-FmsFileDoChildItem -Path $pkgDir -Filter '*.jar' -Recurse -ErrorAction SilentlyContinue -File |
            Where-Object { $_.Name -notmatch 'sources|javadoc' } |
            Sort-Object FullName -Descending |
            Select-Object -First 1
        if ($extraJar) { $cpEntries += $extraJar.FullName }
    }
}

$guavaRoot = Join-Path $cacheRoot 'com.google.guava\guava'
$guavaJar = if (Test-FmsFileDoPath $guavaRoot) {
    Get-FmsFileDoChildItem -Path $guavaRoot -Filter 'guava-*-android.jar' -Recurse -ErrorAction SilentlyContinue -File |
        Where-Object { $_.Name -notmatch 'sources|javadoc' } |
        Sort-Object FullName -Descending |
        Select-Object -First 1
} else { $null }
if (-not $guavaJar -and (Test-FmsFileDoPath $guavaRoot)) {
    $guavaJar = Get-FmsFileDoChildItem -Path $guavaRoot -Filter 'guava-*.jar' -Recurse -ErrorAction SilentlyContinue -File |
        Where-Object { $_.Name -notmatch 'sources|javadoc' } |
        Sort-Object FullName -Descending |
        Select-Object -First 1
}
if (-not $guavaJar) {
    $guavaVer = '33.8.0-android'
    $guavaPath = Join-Path $CpDir "guava-$guavaVer.jar"
    try {
        Save-FmsFileDoUrl -Uri "https://repo1.maven.org/maven2/com/google/guava/guava/$guavaVer/guava-$guavaVer.jar" -OutFile $guavaPath
    } catch {
        Write-Error "guava jar missing from cache and download failed: $_" -ErrorAction Continue
        exit 1
    }
    $cpEntries += $guavaPath
} else {
    $cpEntries += $guavaJar.FullName
}

# ---- copy the sources out of WSL ---------------------------------------------
Remove-FmsFileDoItem -Path $SrcDir -Permanent -IgnoreErrors
New-FmsFileDoItem -ItemType Directory -Force -Path $SrcDir | Out-Null
wsl bash -c "[ -d $Media3Dir/.git ] || git clone -q --depth 1 --branch $Media3Version https://github.com/androidx/media.git $Media3Dir"
$tag = (wsl bash -c "git -C $Media3Dir describe --tags --exact-match" 2>$null)
if ($LASTEXITCODE -ne 0 -or $tag -ne $Media3Version) {
    Write-Error "media3 checkout $Media3Dir is at '$tag', expected $Media3Version" -ErrorAction Continue
    exit 2
}
$wslSrc = "$Media3Dir/libraries/decoder_vp9/src/main/java"
$wslDest = (wsl wslpath -a ($SrcDir -replace '\\', '/')) 2>$null
if (-not $wslDest) {
    Write-Error 'wslpath failed - is WSL running?' -ErrorAction Continue
    exit 2
}
wsl bash -c "cp -r '$wslSrc/.' '$wslDest/'"
if ($LASTEXITCODE -ne 0) {
    Write-Error "could not copy the VP9 sources out of $wslSrc" -ErrorAction Continue
    exit 2
}
$sources = Get-FmsFileDoChildItem -Path $SrcDir -Filter '*.java' -Recurse -File
if ($sources.Count -eq 0) {
    Write-Error "no .java sources landed in $SrcDir" -ErrorAction Continue
    exit 2
}
Write-Host "[INFO] $($sources.Count) source file(s) staged"

# ---- compile ------------------------------------------------------------------
Remove-FmsFileDoItem -Path $ClassesDir -Permanent -IgnoreErrors
New-FmsFileDoItem -ItemType Directory -Force -Path $ClassesDir | Out-Null
$cp = ($cpEntries -join ';')
$srcList = Join-Path $Scratch 'sources.txt'
$sources.FullName | Set-FmsFileDoContent -Path $srcList -Encoding UTF8

$javacExit = Invoke-FmsFileDoRunLogged -FilePath $javac -ArgumentList @(
    '-nowarn', '-source', '11', '-target', '11', '-encoding', 'UTF-8',
    '-classpath', $cp, '-d', $ClassesDir, "@$srcList"
) -LogPath (Join-Path $Scratch 'javac.log')
if ($javacExit -ne 0) {
    Write-Error "javac failed - see $Scratch\javac.log" -ErrorAction Continue
    exit 3
}

Remove-FmsFileDoItem -Path $JarPath -Permanent -IgnoreErrors
& $jar --create --file $JarPath -C $ClassesDir .
if ($LASTEXITCODE -ne 0 -or -not (Test-FmsFileDoPath $JarPath)) {
    Write-Error 'jar creation failed' -ErrorAction Continue
    exit 4
}
if (-not (& $jar --list --file $JarPath | Select-String -SimpleMatch 'androidx/media3/decoder/vp9/LibvpxVideoRenderer.class')) {
    Write-Error 'classes.jar lacks LibvpxVideoRenderer - DefaultRenderersFactory would never load it' -ErrorAction Continue
    exit 4
}

# ---- the AAR manifest ---------------------------------------------------------
@'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="androidx.media3.decoder.vp9">
    <uses-sdk android:minSdkVersion="23" />
</manifest>
'@ | Set-FmsFileDoContent -Path $ManifestPath -Encoding UTF8

# ---- hand both halves to the WSL builder --------------------------------------
wsl bash -c 'mkdir -p $HOME/vpx-build/stage-in'
$jarWsl = (wsl wslpath -a ($JarPath -replace '\\', '/'))
$manWsl = (wsl wslpath -a ($ManifestPath -replace '\\', '/'))
$stageIn = '$HOME/vpx-build/stage-in'
wsl bash -c ("cp '$jarWsl' " + $stageIn + "/classes.jar && cp '$manWsl' " + $stageIn + '/AndroidManifest.xml')
if ($LASTEXITCODE -ne 0) {
    Write-Error 'could not stage classes.jar into the WSL work directory' -ErrorAction Continue
    exit 4
}

Write-Host ''
Write-Host "[OK] classes.jar  : $JarPath ($([math]::Round((Get-FmsFileDoItemFact $JarPath).Length / 1KB, 1)) KB)"
Write-Host "[OK] manifest     : $ManifestPath"
Write-Host "[OK] staged into  : ~/vpx-build/stage-in/"
Write-Host ''
Write-Host 'Next: wsl bash scripts/builders/build-libvpx-vp9.sh <project mount>'
exit 0
