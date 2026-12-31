#requires -Version 7.0
<#
.SYNOPSIS
    Contract suite for the agent-walk driver and its scenario files: the invocation refusals that need
    no device, the on-screen digest, and the shape every scenario must keep.

# Subject: scripts/devtest/walk.ps1, scripts/devtest/walks/*.md

.DESCRIPTION
    Hermetic: no adb call and no device. The invocation cases run walk.ps1 as a child process on
    arguments it refuses before it reaches a device. The digest cases extract Read-TreeNodes and
    Format-Digest from the script's own syntax tree and run them on a hand-written uiautomator tree,
    so the suite exercises the shipped functions and not a copy. The scenario cases read
    scripts/devtest/walks/*.md and hold each one to the format in scripts/devtest/walks/README.md.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/run-script-suites.ps1 -ChangedFiles "scripts/devtest/walk.ps1"

.NOTES
    Exit codes:
      0 - every case passed.
      1 - at least one case failed.
#>
$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$repoRoot = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
$walk = Join-Path $repoRoot 'scripts/devtest/walk.ps1'
$walksDir = Join-Path $repoRoot 'scripts/devtest/walks'

if (-not (Test-FmsFileDoPath -LiteralPath $walk)) {
    Write-Host "FAIL | not found: $walk" -ForegroundColor Red
    exit 1
}

$script:passed = 0
$script:failed = 0

function Assert-Equal {
    param($Expected, $Actual, [string]$Label)
    if ("$Expected" -eq "$Actual") {
        Write-Host "PASS | $Label"
        $script:passed++
        return
    }
    Write-Host "FAIL | $Label" -ForegroundColor Red
    Write-Host "     | expected: $Expected | actual: $Actual" -ForegroundColor Red
    $script:failed++
}

function Assert-True {
    param([bool]$Condition, [string]$Label)
    Assert-Equal $true $Condition $Label
}

function Invoke-Walk {
    param([string[]]$WalkArgs)
    $out = & pwsh -NoProfile -File $walk @WalkArgs 2>&1
    return [pscustomobject]@{ Exit = $LASTEXITCODE; Text = (($out | ForEach-Object { $_.ToString() }) -join "`n") }
}

# ---------------------------------------------------------------------------------------------------
# invocation refusals - all of them answered before a device is touched
# ---------------------------------------------------------------------------------------------------

$scenarioFiles = @(Get-FmsFileDoChildItem -LiteralPath $walksDir -Filter '*.md' -File | Where-Object { $_.BaseName -ne 'README' })
Assert-True ($scenarioFiles.Count -ge 1) 'the walks folder holds at least one scenario'

$list = Invoke-Walk @('list')
Assert-Equal 0 $list.Exit 'list exits 0'
foreach ($f in $scenarioFiles) {
    Assert-True ($list.Text -match [regex]::Escape($f.BaseName)) "list names scenario $($f.BaseName)"
}

Assert-Equal 1 (Invoke-Walk @('begin')).Exit 'begin without -Scenario exits 1'
Assert-Equal 1 (Invoke-Walk @('begin', '-Scenario', 'no-such-scenario')).Exit 'begin with an unknown scenario exits 1'
$firstId = $scenarioFiles[0].BaseName
Assert-Equal 1 (Invoke-Walk @('begin', '-Scenario', $firstId, '-Fresh')).Exit 'begin -Fresh without -Yes exits 1 before any device call'
Assert-Equal 1 (Invoke-Walk @('no-such-verb')).Exit 'an unknown verb exits 1'
Assert-Equal 1 (Invoke-Walk @('step')).Exit 'step without -Name exits 1'
Assert-Equal 1 (Invoke-Walk @('fs')).Exit 'fs without -Path exits 1'
Assert-Equal 2 (Invoke-Walk @('launch', '-DeviceId', 'nonexistent-test-serial')).Exit 'launch without an open run exits 2'
Assert-Equal 1 (Invoke-Walk @('act', '-Key', 'BACK', '-Repeat', '0')).Exit 'act -Repeat 0 exits 1'

# ---------------------------------------------------------------------------------------------------
# the digest, run on the shipped functions
# ---------------------------------------------------------------------------------------------------

$tokens = $null; $errors = $null
$ast = [System.Management.Automation.Language.Parser]::ParseFile($walk, [ref]$tokens, [ref]$errors)
Assert-Equal 0 $errors.Count 'walk.ps1 parses without errors'
$wanted = @('Strip-ZeroWidth', 'Resolve-ScreenSizeFromOutput', 'Test-WalkLogNoiseLine', 'Read-TreeNodes', 'Format-Digest', 'New-WalkSamplePdf', 'New-WalkSampleEpub')
$functions = $ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -in $wanted }, $true)
Assert-Equal $wanted.Count @($functions).Count 'all tested helper and digest functions are present in walk.ps1'
foreach ($fn in $functions) { . ([scriptblock]::Create($fn.Extent.Text)) }

$DIGEST_LABEL_CAP = 45
$DIGEST_LABEL_MAX_LEN = 160
$TAP_ID_INDEX_CAP = 20
$MIN_TARGET_DP = 44
$CRASH_TEXT = 'DEBUG CRASH|isn.t responding|keeps stopping|has stopped'

$treeXml = @'
<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node text="" resource-id="" content-desc="" clickable="false" enabled="true" bounds="[0,0][1080,2400]">
    <node text="Save" resource-id="com.x:id/btnSave" content-desc="" clickable="true" enabled="true" bounds="[100,100][300,260]">
      <node text="Save" resource-id="" content-desc="" clickable="false" enabled="true" bounds="[120,120][280,240]" />
    </node>
    <node text="Tiny" resource-id="com.x:id/btnTiny" content-desc="" clickable="true" enabled="true" bounds="[10,300][60,350]" />
    <node text="Tiny" resource-id="com.x:id/btnTiny" content-desc="" clickable="true" enabled="true" bounds="[10,400][60,450]" />
    <node text="Wide" resource-id="com.x:id/wide" content-desc="" clickable="false" enabled="true" bounds="[900,500][1200,600]" />
    <node text="" resource-id="" content-desc="Привет" clickable="false" enabled="true" bounds="[100,700][400,800]" />
    <node text="FastMediaSorter DEBUG CRASH" resource-id="" content-desc="" clickable="false" enabled="true" bounds="[100,900][900,1000]" />
  </node>
</hierarchy>
'@
$treeFile = Join-Path ([System.IO.Path]::GetTempPath()) ('walk-suite-' + [guid]::NewGuid().ToString('N') + '.xml')
(Write-FmsFileDoText ($treeFile) ($treeXml) ([System.Text.UTF8Encoding]::new($false)))
try {
    $nodes = @(Read-TreeNodes $treeFile)
    Assert-Equal 8 $nodes.Count 'every node with bounds is read'
    $digest = Format-Digest -Nodes $nodes -Density 420 -Header 'STEP 00 fixture'
    $text = ($digest.Lines -join "`n")
    Assert-True ($text -match 'labels \(6 of 8 nodes\)') 'the wrapped duplicate label is dropped from the listing'
    Assert-True ($text -match 'Привет') 'a Cyrillic content-description survives the read'
    Assert-True ($text -notmatch '<>') 'a node without an id prints no empty id'
    Assert-Equal 1 @($digest.Flags | Where-Object { $_ -like 'small-target: ''Tiny''*x2' }).Count 'two identical undersized targets collapse into one flag with a count'
    Assert-True (@($digest.Flags | Where-Object { $_ -like 'off-screen: ''Wide''*' }).Count -eq 1) 'a label running past the screen edge is flagged off-screen'
    Assert-True (@($digest.Flags | Where-Object { $_ -like 'crash-text:*' }).Count -eq 1) 'crash text on screen is flagged'
    Assert-True (@($digest.Flags | Where-Object { $_ -like 'small-target: ''Save''*' }).Count -eq 0) 'a button of ordinary size is not flagged small'
    Assert-True ($text -match 'tap by id:') 'clickable nodes are listed by id'
    Assert-True (($text -match 'btnTiny -Index 1') -and ($text -match 'btnTiny -Index 2')) 'a repeated id is listed once per instance with the -Index that taps it'
    Assert-True ($text -match "btnTiny -Index 2  near '") 'a repeated id names the nearest label'
    $bottom = Format-Digest -Nodes $nodes -Density 420 -Header 'STEP 00 fixture' -Cap 2 -Bottom
    Assert-True (($bottom.Lines -join "`n") -match 'earlier label') '-Bottom says how many earlier labels it left out'
    $sliver = @'
<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node text="" resource-id="" content-desc="" clickable="false" enabled="true" bounds="[0,0][1080,2400]">
    <node text="Cut row" resource-id="com.x:id/btnCut" content-desc="" clickable="true" enabled="true" bounds="[100,2398][400,2400]" />
  </node>
</hierarchy>
'@
    $sliverFile = $treeFile + '.sliver.xml'
    (Write-FmsFileDoText ($sliverFile) ($sliver) ([System.Text.UTF8Encoding]::new($false)))
    try {
        $cut = Format-Digest -Nodes @(Read-TreeNodes $sliverFile) -Density 420 -Header 'STEP 00 sliver'
        Assert-Equal 0 @($cut.Flags | Where-Object { $_ -like 'small-target:*' }).Count 'a row sliced by the scroll edge is not reported as a small button'
    }
    finally {
        Remove-FmsFileDoItem -Path $sliverFile -Permanent -IgnoreErrors
    }
}
finally {
    Remove-FmsFileDoItem -Path $treeFile -Permanent -IgnoreErrors
}

$thin = Format-Digest -Nodes @() -Density 420 -Header 'STEP 00 empty'
Assert-True (@($thin.Flags | Where-Object { $_ -like 'thin-tree:*' }).Count -eq 1) 'an empty tree is flagged as thin, not read as a clean screen'

# ---- S5321: screen size, log noise filter, and Format-Digest enhancements ----
$landSz = Resolve-ScreenSizeFromOutput -DisplaysText '  mDisplayInfo=DisplayInfo{"Built-in", cur=2424x1080, app=2424x1080}' -WmSizeText 'Physical size: 1080x2424'
Assert-Equal 2424 $landSz.Width 'Resolve-ScreenSizeFromOutput uses landscape cur width over portrait wm size'
Assert-Equal 1080 $landSz.Height 'Resolve-ScreenSizeFromOutput uses landscape cur height over portrait wm size'
$ovrSz = Resolve-ScreenSizeFromOutput -DisplaysText '' -WmSizeText "Physical size: 1080x2400`nOverride size: 720x1280"
Assert-Equal 720 $ovrSz.Width 'Resolve-ScreenSizeFromOutput falls back to Override size'

Assert-True (Test-WalkLogNoiseLine '01-01 12:00:00.000  100  100 E SystemUI: Timeout while waiting for metadata to sync') 'filters SystemUI metadata timeout'
Assert-True (Test-WalkLogNoiseLine '01-01 12:00:00.000  100  100 E BufferPoolAccessor2.0: bufferpool error') 'filters Codec2 BufferPoolAccessor noise'
Assert-True (-not (Test-WalkLogNoiseLine '01-01 12:00:00.000  100  100 E FastMediaSorter: Real crash in player')) 'keeps real app error lines'

$zws = [char]0x200B
$longText = 'A' * 80
$s5321Xml = @"
<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node text="" resource-id="" content-desc="" clickable="false" enabled="true" bounds="[0,0][1080,2400]">
    <node text="Enable feature" resource-id="com.x:id/rowSwitch" content-desc="" clickable="true" enabled="true" checkable="false" checked="false" bounds="[0,100][1080,200]">
      <node text="" resource-id="com.x:id/switchWidget" content-desc="" clickable="true" enabled="true" checkable="true" checked="true" bounds="[900,120][1020,180]" />
    </node>
    <node text="" resource-id="com.x:id/cardTile" content-desc="" clickable="true" enabled="true" focused="true" bounds="[40,220][500,420]">
      <node text="Focused Resource" resource-id="com.x:id/tvTitle" content-desc="" clickable="false" enabled="true" bounds="[60,240][480,300]" />
    </node>
    <node text="$longText" resource-id="com.x:id/tvLong" content-desc="" clickable="false" enabled="true" bounds="[40,440][1000,500]" />
    <node text="" resource-id="com.x:id/crumbWrap" content-desc="" clickable="true" enabled="true" bounds="[40,520][300,580]">
      <node text="Download" resource-id="com.x:id/crumbText" content-desc="" clickable="false" enabled="false" bounds="[50,530][290,570]" />
    </node>
    <node text="" resource-id="com.x:id/btnRow" content-desc="" clickable="true" enabled="true" bounds="[10,600][80,604]" />
    <node text="" resource-id="com.x:id/btnRow" content-desc="" clickable="true" enabled="true" bounds="[10,610][110,690]" />
    <node text="walk_${zws}b01.png" resource-id="com.x:id/tvFileName" content-desc="" clickable="false" enabled="true" bounds="[120,610][500,690]" />
    <node text="" resource-id="com.x:id/btnRow" content-desc="" clickable="true" enabled="true" bounds="[10,800][110,880]" />
    <node text="walk_b02.png" resource-id="com.x:id/tvFileName" content-desc="" clickable="false" enabled="true" bounds="[120,800][500,880]" />
    <node text="v2.61" resource-id="com.x:id/tvVersion" content-desc="" clickable="false" enabled="true" bounds="[20,2320][200,2380]" />
    <node text="Clipped" resource-id="com.x:id/btnEdge" content-desc="" clickable="true" enabled="true" bounds="[1074,700][1080,780]" />
  </node>
</hierarchy>
"@
$s5321File = Join-Path ([System.IO.Path]::GetTempPath()) ('walk-s5321-' + [guid]::NewGuid().ToString('N') + '.xml')
(Write-FmsFileDoText ($s5321File) ($s5321Xml) ([System.Text.UTF8Encoding]::new($false)))
try {
    $sNodes = @(Read-TreeNodes $s5321File)
    $sDigest = Format-Digest -Nodes $sNodes -Density 420 -Header 'STEP 01 s5321'
    $sText = ($sDigest.Lines -join "`n")
    Assert-True ($sText -match 'toggles:') 'unlabelled checkable switch emits toggles section'
    Assert-True ($sText -match '\[checked\]\s+<switchWidget>') 'unlabelled switch reports [checked]'
    Assert-True ($sText -match "focused:\s*`n\s+<cardTile>\s+'Focused Resource'") 'unlabelled focused card reports focused section with inner title'
    Assert-True ($sText -match [regex]::Escape($longText)) '80-char label is not truncated at 60 chars'
    Assert-True ($sText -notmatch 'Download.*\[disabled\]') 'non-clickable text inside clickable enabled breadcrumb omits [disabled]'
    Assert-True ($sText -match "btnRow -Index 1\s+near 'walk_b01\.png'") 'sliver skipped in index and zero-width space stripped so visible btnRow is -Index 1 near walk_b01.png'
    Assert-True ($sText -notmatch "near 'v2\.61'") 'version footer v2.61 does not hijack near label'
    Assert-True (@($sDigest.Flags | Where-Object { $_ -like 'clipped-edge:*btnEdge*6x80px*' }).Count -eq 1) '6 px edge node is flagged as clipped-edge'
}
finally {
    Remove-FmsFileDoItem -Path $s5321File -Permanent -IgnoreErrors
}

# ---- S5475: own labels, breadcrumbs, scrolled-off text, noise, -ShotAt ----
$s5475Xml = @"
<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node text="" resource-id="" content-desc="" clickable="false" enabled="true" bounds="[0,0][1080,2400]">
    <node text="" resource-id="com.x:id/cell" content-desc="All Images, browse" clickable="true" enabled="true" bounds="[11,1184][275,1448]" />
    <node text="" resource-id="com.x:id/cell" content-desc="Add resource" clickable="true" enabled="true" bounds="[11,1448][275,1712]" />
    <node text="sdk_phone" resource-id="com.google.android.documentsui:id/breadcrumb_text" content-desc="" clickable="false" enabled="false" bounds="[0,257][157,383]" />
    <node text="" resource-id="com.x:id/list" content-desc="" clickable="false" enabled="true" scrollable="true" bounds="[0,2000][1080,2400]">
      <node text="half_title.png" resource-id="com.x:id/tvName" content-desc="" clickable="false" enabled="true" bounds="[20,2392][500,2400]" />
    </node>
  </node>
</hierarchy>
"@
$s5475File = Join-Path ([System.IO.Path]::GetTempPath()) ('walk-s5475-' + [guid]::NewGuid().ToString('N') + '.xml')
(Write-FmsFileDoText ($s5475File) ($s5475Xml) ([System.Text.UTF8Encoding]::new($false)))
try {
    $d = Format-Digest -Nodes @(Read-TreeNodes $s5475File) -Density 420 -Header 'STEP 01 s5475'
    $dText = ($d.Lines -join "`n")
    Assert-True ($dText -match "cell -Index 2  near 'Add resource'") 'a repeated id with its own distinct label is named by it'
    Assert-True ($dText -notmatch 'sdk_phone.*\[disabled\]') 'a DocumentsUI breadcrumb is not marked disabled'
    Assert-True (@($d.Flags | Where-Object { $_ -like 'clipped-edge:*half_title*' }).Count -eq 0) 'text half scrolled out of a list is not flagged clipped-edge'
}
finally {
    Remove-FmsFileDoItem -Path $s5475File -Permanent -IgnoreErrors
}
Assert-True (Test-WalkLogNoiseLine '12-10 10:39:19.332  1506  4582 E Backup  : java.lang.SecurityException: GoogleCertificatesRslt: not allowed') 'filters the Backup certificate refusal'
Assert-True (Test-WalkLogNoiseLine '12-10 10:39:19.332  4000  4000 E EGL_emulation: eglQueryContext 32c0  EGL_BAD_ATTRIBUTE') 'filters emulator EGL noise'
Assert-Equal 1 (Invoke-Walk @('step', '-Name', 'x', '-ShotAt', 'soon')).Exit '-ShotAt with a non-number exits 1 before any device call'

# Large grid (>20 items) lists indexed slice instead of collapsing to bare xN
$gridNodes = New-Object System.Collections.Generic.List[string]
$gridNodes.Add('<node text="" resource-id="" content-desc="" clickable="false" enabled="true" bounds="[0,0][1080,2400]">')
for ($gi = 1; $gi -le 25; $gi++) {
    $gy = 100 + ($gi * 80)
    $gridNodes.Add("  <node text=`"item_$gi.jpg`" resource-id=`"com.x:id/tvName`" content-desc=`"`" clickable=`"false`" enabled=`"true`" bounds=`"[100,$gy][500,$($gy+60)]`" />")
    $gridNodes.Add("  <node text=`"`" resource-id=`"com.x:id/ivThumb`" content-desc=`"`" clickable=`"true`" enabled=`"true`" bounds=`"[20,$gy][90,$($gy+60)]`" />")
}
$gridNodes.Add('</node>')
$gridXml = "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>`n<hierarchy rotation=`"0`">`n" + ($gridNodes -join "`n") + "`n</hierarchy>"
$gridFile = Join-Path ([System.IO.Path]::GetTempPath()) ('walk-grid-' + [guid]::NewGuid().ToString('N') + '.xml')
(Write-FmsFileDoText ($gridFile) ($gridXml) ([System.Text.UTF8Encoding]::new($false)))
try {
    $gDigest = Format-Digest -Nodes @(Read-TreeNodes $gridFile) -Density 420 -Header 'STEP 02 grid'
    $gText = ($gDigest.Lines -join "`n")
    Assert-True ($gText -match 'ivThumb -Index 1\s+near') 'large grid lists indexed items instead of collapsing to bare x25'
    Assert-True ($gText -match 'ivThumb -Index 20\s+near') 'large grid lists up to 20 indexed items'
    Assert-True ($gText -match '\.\. \+5 more ivThumb \(total 25') 'large grid reports remaining count and -Near hint'
}
finally {
    Remove-FmsFileDoItem -Path $gridFile -Permanent -IgnoreErrors
}

# S5519: opt-in -WithDocs fixture helpers produce valid 2-page PDF and 2-chapter EPUB
$docsTmp = Join-Path ([System.IO.Path]::GetTempPath()) ('walk-docs-' + [guid]::NewGuid().ToString('N'))
$null = New-FmsFileDoItem -ItemType Directory -Path $docsTmp -Force
try {
    $pdfFile = Join-Path $docsTmp 'walk_sample.pdf'
    $epubFile = Join-Path $docsTmp 'walk_sample.epub'
    New-WalkSamplePdf -OutFile $pdfFile
    New-WalkSampleEpub -OutFile $epubFile
    $pdfRaw = (Read-FmsFileDoText ($pdfFile) ([System.Text.Encoding]::ASCII))
    Assert-True ($pdfRaw.StartsWith('%PDF-1.4') -and $pdfRaw -match '/Count 2' -and $pdfRaw -match 'xref' -and $pdfRaw.TrimEnd().EndsWith('%%EOF')) 'New-WalkSamplePdf writes a valid 2-page PDF'
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($epubFile)
    try {
        $entryNames = @($zip.Entries | ForEach-Object { $_.FullName })
        Assert-True (($entryNames -contains 'mimetype') -and ($entryNames -contains 'META-INF/container.xml') -and ($entryNames -contains 'OEBPS/content.opf') -and ($entryNames -contains 'OEBPS/ch1.xhtml') -and ($entryNames -contains 'OEBPS/ch2.xhtml')) 'New-WalkSampleEpub writes a valid 2-chapter EPUB archive'
    } finally { $zip.Dispose() }
}
finally {
    Remove-FmsFileDoItem -Path $docsTmp -Permanent -IgnoreErrors
}

# ---------------------------------------------------------------------------------------------------
# scenario shape (scripts/devtest/walks/README.md)
# ---------------------------------------------------------------------------------------------------

$ids = @($scenarioFiles | ForEach-Object { $_.BaseName })
foreach ($f in $scenarioFiles) {
    $lines = @(Get-FmsFileDoContent -LiteralPath $f.FullName -Encoding UTF8)
    $id = $f.BaseName
    # The closure stamps a registered document with a first line of its own, so the title is the first real line.
    $titleLine = @($lines | Where-Object { $_ -and $_ -notmatch '^<sub class="doc-stamp">' })[0]
    Assert-True ($titleLine -match '^# \S') "$id starts with a title"
    $requires = @($lines | Where-Object { $_ -match '^- requires:\s*\S' })
    Assert-Equal 1 $requires.Count "$id declares requires once"
    if ($requires.Count -eq 1) {
        $needs = @(($requires[0] -replace '^- requires:\s*', '') -split ',' | ForEach-Object { $_.Trim() } | Where-Object { $_ -and $_ -ne 'none' })
        foreach ($need in $needs) { Assert-True ($need -in $ids) "$id requires a scenario that exists ($need)" }
    }
    Assert-Equal 1 @($lines | Where-Object { $_ -match '^- flavor:\s*\S' }).Count "$id declares its flavor once"
    Assert-Equal 1 @($lines | Where-Object { $_ -eq '## Intent' }).Count "$id has one Intent section"
    Assert-Equal 1 @($lines | Where-Object { $_ -eq '## Walk' }).Count "$id has one Walk section"

    $checkpoints = @($lines | Where-Object { $_ -match '^### \d+\. ' })
    Assert-True ($checkpoints.Count -ge 1) "$id has at least one checkpoint"
    $names = New-Object System.Collections.Generic.List[string]
    $current = $null
    $blocks = @{}
    foreach ($l in $lines) {
        if ($l -match '^### (\d+)\. (\S+) - ') { $current = "$($Matches[1]) $($Matches[2])"; $blocks[$current] = New-Object System.Collections.Generic.List[string]; continue }
        if ($l -match '^##? ') { $current = $null; continue }
        if ($current) { $blocks[$current].Add($l) }
    }
    Assert-Equal $checkpoints.Count $blocks.Count "$id checkpoint headings are all of the form '### N. <slug> - <what>'"
    foreach ($key in $blocks.Keys) {
        $body = $blocks[$key] -join "`n"
        Assert-True ($body -match '(?m)^- Do:') "$id checkpoint $key has a Do"
        Assert-True ($body -match '(?m)^- (Expect|Truth):') "$id checkpoint $key has an Expect or a Truth"
        $slug = ($key -split ' ', 2)[1]
        Assert-True ($slug -match '^[a-z0-9]+\.[a-z0-9-]+$') "$id checkpoint $key slug is <scenario>.<name>"
    }
    foreach ($m in [regex]::Matches((Get-FmsFileDoContent -LiteralPath $f.FullName -Raw -Encoding UTF8), 'walk\.ps1 (?:step|act)[^\r\n`]*?-Name ([A-Za-z0-9._-]+)')) {
        $names.Add($m.Groups[1].Value)
    }
    $dupes = @($names | Group-Object | Where-Object { $_.Count -gt 1 } | ForEach-Object { $_.Name })
    Assert-Equal 0 $dupes.Count "$id uses each frame name once ($($dupes -join ', '))"
}

Write-Host ''
Write-Host "walk.tests: $(if ($script:failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:passed + $script:failed) skipped=0)"
if ($script:failed -gt 0) { exit 1 }
exit 0
