#!/usr/bin/env pwsh
<#
.SYNOPSIS
    S2380 - walk the declared phone screen catalog across the run matrix, capture a frame plus a
    node tree for every screen in every combination, and journal an explicit outcome for each row.

.DESCRIPTION
    Three data files drive this script and none of the matrix lives in it:

      ui-sweep-matrix.json     the four dimensions - profile, language, theme, orientation - their
                               values, and the named subsets of a shortened run (step 04.1)
      ui-sweep-profiles.json   the bench each profile value is asserted against (Phase 01)
      ui-sweep-screens.json    the screen catalog: reach fields, expected tokens, expand nodes,
                               setup and teardown (Phase 03)

    Per combination the walker first BRINGS THE DEVICE TO THE DECLARED STATE and refuses to walk
    with a state it could not confirm (step 04.2): the bench geometry is asserted through the
    Phase 01 script, the theme is set through the Phase 02 debug broadcast and the APPLIED
    ACKNOWLEDGEMENT CODE is compared - `am broadcast` exits 0 whether or not a receiver ran, so
    only the result code distinguishes "applied" from "this build has no hook" - the language is
    set per-app before the catalog pass begins (a locale switch recreates the activity, so it
    never happens inside the per-screen loop), and the orientation is a settings write that is
    read back. An unconfirmable step records its own refusal outcome for the whole combination
    instead of photographing frames labelled with settings they do not have.

    Before the first combination of a bench, the walker runs the catalog's setup once: it reaches
    the secure-sensitive-screens toggle IN GENERAL SETTINGS BY RESOURCE ID and reads its checked
    state from the node tree before tapping, so a switch already in the target position is never
    flipped past it; it enables the Streams sub-program the same way; and it configures one local
    resource over the seeded root through the system folder picker. If the secure toggle cannot be
    reached, the sweep does not fail - the four secure surfaces are recorded with their own refusal
    outcome and everything else is walked. Teardown runs on every exit path, including an aborted
    run: the toggle is put back, the locale and theme are restored, and the device state journal is
    closed (step 04.3).

    Each screen is reached by resource id or by resolved label - never by a remembered coordinate -
    with a scroll hunt for controls below the fold; the expected token is asserted from the node
    tree; a screenshot and the tree dump are stored under a name that carries BOTH the combination
    key and the screen id (step 04.4); then the declared expand nodes are opened one by one and
    each expanded state is captured in turn (collapsed again before the next).

    Five outcomes come from the wear walker's taxonomy plus the run-level refusals this walk adds
    (step 04.5):

      observed       the expected token is in the tree
      failed         the screen opened and the token is absent - a product defect
      unreachable    the control was never found, so the screen was never opened or judged
      manual         nothing could be decided: the dump failed, a foreign window is on top, or the
                     screen is state-dependent and its absence proves nothing
      skipped        an `optional` or `stateDependent` entry whose control is absent - the state it
                     belongs to is not this run's state
      refused-state  run-level: the combination's device state could not be confirmed (bench
                     mismatch, theme broadcast not acknowledged, language not confirmed, rotation
                     not confirmed), so no frame was captured
      refused-secure run-level: the secure-sensitive-screens toggle could not be switched off, so
                     the four FLAG_SECURE surfaces are not photographed

    A lost position is recovered the only way the phone allows - no internal screen can be launched
    directly, so the recovery force-stops the app, launches the entry point and replays the stack
    of tapped levels, reporting how many were actually restored. It fires when the app leaves the
    foreground or when consecutive unreachable outcomes accumulate.

    The journal lands beside the raw corpus: one row per screen per combination, carrying the
    outcome, the artifact paths and the reason where there is one (step 04.6). The run asserts the
    row-count identity - rows equal screens times combinations - before it scores itself.

.PARAMETER DeviceId
    Serial used for every profile. For a matrix covering several profiles pass -DeviceMap instead;
    one attached device can only ever assert one bench.

.PARAMETER DeviceMap
    Per-profile serials, 'profile=serial' pairs separated by ';' or ','.

.PARAMETER Subset
    Name of a subset declared in the matrix. Omit for the full matrix.

.PARAMETER Only
    Walk a single screen id - the narrow run that proves capture mechanics. Skips setup.

.PARAMETER OutDir
    Corpus root: screenshots, tree dumps and the journal land here. Pass a dated directory per run
    (temp/S2380/runs/<date>/sweep) so corpora accumulate instead of overwriting each other.

.PARAMETER MaxScrollFrames
    Per screen, how many further pages the scroll pass captures after the first frame (`__sNN`
    frames). The pass stops earlier at the end of the content, which is read as two consecutive
    identical trees. A screen with `scrollPass: false` in the catalog is not scrolled (surfaces where
    a swipe means something: a player, a game, a drawing canvas).

.PARAMETER Lean
    Collect, do not judge: one tree read per screen instead of up to two, and no marker hunt (the
    scrolling search for the expected token). A screen whose token is not on the first read keeps
    the outcome of that read. Every action and frame is stamped in `timeline.jsonl` beside the
    corpus (one JSON line each: time, kind, detail), which is how a later review ties a frame to the
    moment in the run it was taken - the walk itself decides nothing about what the frames show.

.PARAMETER SkipSetup
    Do not run the catalog's setup and teardown: the device already went through them once (the app
    keeps the toggles they flip). For repeat runs on a prepared emulator; a fresh one needs one full run.

.PARAMETER NoUserActions
    Skip the user-like layer - the scroll pass and the catalog's `inputs` (typed text, opened value
    pickers) - and walk only screens and expand nodes, the pre-2026-10-03 behaviour.

.PARAMETER Detach
    Re-launch this walk in a hidden console of its own and wait for it, forwarding every other
    parameter. Use it for any run started from an agent or a background task: the launching console
    can disappear mid-run, and from then on no child process starts (four runs died that way on
    2026-10-03, after 8 to 62 minutes). The walk's console output lands in `walk-console.log` and
    `walk-console.err.log` in -OutDir, and this process exits with the walk's own exit code.

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/ui-sweep-walk.ps1 -Subset quick -DeviceId emulator-5554

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/ui-sweep-walk.ps1 -Subset quick -DeviceId emulator-5554 -Detach -OutDir temp/S2380/runs/20261008-quick/sweep

.NOTES
    Exit codes:
      0 - every declared combination walked: every row observed or legitimately skipped
      1 - at least one product defect observed - a screen opened and its expected token was absent
      2 - could not verify: at least one row is unreachable, manual or a run-level refusal
          (unconfirmed combination state, unreachable control, unreadable tree, foreign window,
          secure surfaces left unphotographed), or the row-count identity failed, or the matrix
          itself could not be read, or no device could be asserted for a profile. Distinct from 1
          on purpose: "the app is broken here" and "the walk never got to judge" call for opposite
          reactions.
#>
[CmdletBinding()]
param(
    [string]$DeviceId,
    [string]$DeviceMap,
    [string]$Subset,
    [string]$Only,
    [string]$OutDir = 'temp/S2380/sweep',
    [string]$Matrix,
    [string]$Profiles,
    [string]$Screens,
    [int]$SettleMs = 1200,
    [int]$MaxScrolls = 12,
    [int]$MaxScrollFrames = 5,
    [switch]$NoUserActions,
    [switch]$Lean,
    [switch]$SkipSetup,
    [int]$RehomeAfterUnreachable = 2,
    [switch]$Detach,
    [switch]$Json
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$adbWrapper = Join-Path $repoRoot 'scripts/devtest/adb.ps1'
$benchScript = Join-Path $PSScriptRoot 'ui-sweep-bench.ps1'
if (-not $Matrix) { $Matrix = Join-Path $PSScriptRoot 'ui-sweep-matrix.json' }
if (-not $Profiles) { $Profiles = Join-Path $PSScriptRoot 'ui-sweep-profiles.json' }
if (-not $Screens) { $Screens = Join-Path $PSScriptRoot 'ui-sweep-screens.json' }

$APP_PACKAGE = 'com.sza.fastmediasorter'
# The acknowledgement codes ThemeTestHooks answers with. Compared against the broadcast's result
# code - never against the process exit code, which is 0 whether or not a receiver ran.
$THEME_ACK_APPLIED = 2380
$THEME_ACK_REJECTED = 2381

$result = [ordered]@{
    ok        = $false
    exitCode  = 2
    subset    = $Subset
    devices   = $null
    outDir    = $null
    combinations = @()
    counts    = $null
    reason    = $null
}

# An unhandled terminating error must not leave the caller reading silence as success: this whole
# script is consumed by its exit code, and the one crash it has had - an assignment to $PID, which
# PowerShell holds read-only - produced a stack trace and no verdict at all. 2, not 1: a crash is
# "the walk never got to judge", never "the app is broken here".
trap {
    # The line, because the message alone does not say which of eighty functions threw it: the four
    # 2026-10-03 crashes printed only "No process is on the other end of the pipe".
    $where = "$(Split-Path -Leaf $_.InvocationInfo.ScriptName):$($_.InvocationInfo.ScriptLineNumber)"
    Write-Error "ui-sweep-walk: the run stopped on an unhandled error at ${where}: $($_.Exception.Message)" -ErrorAction Continue
    exit 2
}

function Stop-Run {
    param([int]$Code, [string]$Reason)
    $result.exitCode = $Code
    $result.ok = ($Code -eq 0)
    $result.reason = $Reason
    if ($Json) { [pscustomobject]$result | ConvertTo-Json -Depth 8 -Compress }
    else { Write-Error "ui-sweep-walk: $Reason" -ErrorAction Continue }
    exit $Code
}

# Console notes, the timeline, adb.ps1 child calls and node-tree reads live in a sibling file,
# dot-sourced so they share this script's scope ($script:dev, $adbWrapper, $repoRoot, Stop-Run).
. (Join-Path $PSScriptRoot 'lib/ui-sweep-device-io.ps1')

if ($Detach) {
    # A console of its own: Start-Process without -NoNewWindow gives the child a new hidden console,
    # so the walk no longer shares the fate of the one it was launched from.
    $detachOut = if ([System.IO.Path]::IsPathRooted($OutDir)) { $OutDir } else { Join-Path $repoRoot $OutDir }
    New-FmsFileDoItem -ItemType Directory -Path $detachOut -Force | Out-Null
    $forward = [System.Collections.Generic.List[string]]::new()
    $forward.AddRange([string[]]@('-NoProfile', '-File', ('"{0}"' -f $PSCommandPath)))
    foreach ($name in $PSBoundParameters.Keys) {
        if ($name -eq 'Detach') { continue }
        $value = $PSBoundParameters[$name]
        if ($value -is [System.Management.Automation.SwitchParameter]) {
            if ($value.IsPresent) { $forward.Add("-$name") }
            continue
        }
        # Start-Process joins the list with spaces and quotes nothing, so every value is quoted here.
        $forward.Add("-$name")
        $forward.Add(('"{0}"' -f $value))
    }
    $consoleLog = Join-Path $detachOut 'walk-console.log'
    $consoleErr = Join-Path $detachOut 'walk-console.err.log'
    $child = Start-Process -FilePath ([Environment]::ProcessPath) -ArgumentList $forward -WindowStyle Hidden `
        -RedirectStandardOutput $consoleLog -RedirectStandardError $consoleErr -PassThru
    # Touching Handle now is what keeps ExitCode readable after the exit; without it a process
    # object from Start-Process can report no exit code at all.
    $null = $child.Handle
    Write-Note "ui-sweep-walk: detached as PID $($child.Id); console log $consoleLog"
    # WaitForExit on the process alone: Start-Process -Wait also waits for every descendant, and the
    # adb server a child may start outlives the walk by design.
    $child.WaitForExit()
    Write-Note "ui-sweep-walk: detached walk exited $($child.ExitCode); see $consoleLog and $consoleErr"
    exit $child.ExitCode
}

foreach ($required in @($adbWrapper, $benchScript, $Matrix, $Profiles, $Screens)) {
    if (-not (Test-FmsFileDoPath -LiteralPath $required)) { Stop-Run 2 "required file not found: $required" }
}

try {
    $matrixJson = Get-FmsFileDoContent -LiteralPath $Matrix -Raw -Encoding UTF8 | ConvertFrom-Json
    $screensDoc = Get-FmsFileDoContent -LiteralPath $Screens -Raw -Encoding UTF8 | ConvertFrom-Json
    $profilesJson = Get-FmsFileDoContent -LiteralPath $Profiles -Raw -Encoding UTF8 | ConvertFrom-Json
}
catch { Stop-Run 2 "a declared data file is not readable JSON: $($_.Exception.Message)" }

$dimensions = @($matrixJson.dimensions)
if ($dimensions.Count -lt 4) { Stop-Run 2 "the matrix declares fewer than the four dimensions" }
$pkg = $matrixJson.package
$seedRoot = $matrixJson.seedRoot
$seedFolderName = Split-Path -Leaf ($seedRoot -replace '/$', '')

$screensAll = @($screensDoc.screens)
if ($screensAll.Count -eq 0) { Stop-Run 2 "the screen catalog declares no screen" }
$screenById = @{}
foreach ($s in $screensAll) { $screenById[$s.id] = $s }
if ($Only) {
    $walkScreens = @($screensAll | Where-Object { $_.id -eq $Only })
    if ($walkScreens.Count -eq 0) { Stop-Run 2 "-Only '$Only' names no screen in the catalog" }
}
else { $walkScreens = $screensAll }
# Named $walkScreens and NOT $screens on purpose: PowerShell names are case-insensitive, so a local
# $screens IS the -Screens parameter, which is [string]. Assigning the 43-record array into it
# collapsed the whole catalog to one string, and the run swept a single nameless screen and still
# passed its own row-count identity, because both sides of that check read the same collapsed value
# (measured emulator-5554, 2026-09-20: rows 2/2, screens 1, every row's screen id null).

# --- expand the matrix into combinations ---------------------------------------------------------

function Get-DimensionValues {
    param($Dim, $Filter)
    $ids = [System.Collections.Generic.List[object]]::new()
    foreach ($v in @($Dim.values)) {
        $id = if ($v -is [string]) { $v } else { [string]$v.id }
        if (-not $Filter -or @($Filter) -contains $id) { $ids.Add($v) }
    }
    return $ids
}

$subsetFilter = $null
if ($Subset) {
    $subsetFilter = $matrixJson.subsets.$Subset
    if (-not $subsetFilter) { Stop-Run 2 "unknown subset '$Subset'. Declared: $((($matrixJson.subsets.PSObject.Properties.Name)))" }
}
$dimByName = @{}
foreach ($d in $dimensions) { $dimByName[$d.id] = $d }
foreach ($required in @('profile', 'language', 'theme', 'orientation')) {
    if (-not $dimByName.ContainsKey($required)) { Stop-Run 2 "the matrix declares no '$required' dimension" }
}
$profileValues = Get-DimensionValues $dimByName['profile'] $subsetFilter.profile
$languageValues = Get-DimensionValues $dimByName['language'] $subsetFilter.language
$themeValues = Get-DimensionValues $dimByName['theme'] $subsetFilter.theme
$orientationValues = Get-DimensionValues $dimByName['orientation'] $subsetFilter.orientation

$combinations = @()
foreach ($p in $profileValues) {
    foreach ($l in $languageValues) {
        foreach ($t in $themeValues) {
            foreach ($o in $orientationValues) {
                $profileId = if ($p -is [string]) { $p } else { [string]$p.id }
                $lid = if ($l -is [string]) { $l } else { [string]$l.id }
                $tid = if ($t -is [string]) { $t } else { [string]$t.id }
                $oid = if ($o -is [string]) { $o } else { [string]$o.id }
                $combinations += ,@{
                    key         = "${profileId}_${lid}_${tid}_${oid}"
                    profile     = $profileId
                    language    = $l
                    theme       = $tid
                    orientation = $o
                }
            }
        }
    }
}
if ($combinations.Count -eq 0) { Stop-Run 2 "the matrix expanded to zero combinations" }
$result.combinations = @($combinations | ForEach-Object { $_.key })

# --- device map ----------------------------------------------------------------------------------

$deviceForProfile = @{}
foreach ($p in $profileValues) {
    $profileId = if ($p -is [string]) { $p } else { [string]$p.id }
    if ($DeviceId) { $deviceForProfile[$profileId] = $DeviceId }
}
if ($DeviceMap) {
    foreach ($pair in ($DeviceMap -split '[;,]')) {
        if ($pair -notmatch '^\s*([^=]+)=(.+)\s*$') { Stop-Run 2 "-DeviceMap entry '$pair' is not profile=serial" }
        $deviceForProfile[$Matches[1].Trim()] = $Matches[2].Trim()
    }
}
foreach ($p in $profileValues) {
    $profileId = if ($p -is [string]) { $p } else { [string]$p.id }
    if (-not $deviceForProfile.ContainsKey($profileId)) {
        Stop-Run 2 "no device for profile '$profileId' - pass -DeviceId (single bench) or -DeviceMap ${profileId}=<serial>"
    }
}
$result.devices = [ordered]@{}
foreach ($k in $deviceForProfile.Keys) { $result.devices[$k] = $deviceForProfile[$k] }

# --- output --------------------------------------------------------------------------------------

$outPath = if ([System.IO.Path]::IsPathRooted($OutDir)) { $OutDir } else { Join-Path $repoRoot $OutDir }
New-FmsFileDoItem -ItemType Directory -Path $outPath -Force | Out-Null
$result.outDir = $outPath
$script:timelinePath = Join-Path $outPath 'timeline.jsonl'

# --- device plumbing -----------------------------------------------------------------------------

$script:dev = $null

# --- string resources ----------------------------------------------------------------------------

$script:resCache = @{}

function Get-ResourceValue {
    # The drawn text of one string resource in the CURRENT combination's language. The sweep runs in
    # two languages, so both reach labels and expected tokens are resolved per language from the
    # module's own resource files - never hardcoded, and never taken from the key name.
    param([string]$Folder, [string]$Name)
    if (-not $Name) { return $null }
    $cacheKey = "$Folder/$Name"
    if ($script:resCache.ContainsKey($cacheKey)) { return $script:resCache[$cacheKey] }
    # EVERY strings file in the folder, not strings.xml alone: app_v2 splits its resources across
    # about thirty strings_*.xml files, and the settings tab labels - which the setup and teardown
    # entries reach by - live in strings_settings.xml. Reading one file resolved those labels to
    # nothing, and the walk reported it as "the app never reached its start screen": a marker that
    # cannot be resolved is indistinguishable from a marker that is not on screen (measured
    # emulator-5554, 2026-09-20, where it refused the whole matrix before the first frame).
    $resDir = Join-Path $repoRoot "app_v2/src/main/res/$Folder"
    if (-not (Test-FmsFileDoPath -LiteralPath $resDir)) { $script:resCache[$cacheKey] = $null; return $null }
    $value = $null
    foreach ($resFile in (Get-FmsFileDoChildItem -LiteralPath $resDir -Filter 'strings*.xml' -File -ErrorAction SilentlyContinue | Sort-Object Name)) {
        try {
            $xml = [xml](Get-FmsFileDoContent -LiteralPath $resFile.FullName -Raw -Encoding UTF8)
            $node = $xml.SelectNodes("//string[@name='$Name']") | Select-Object -First 1
            if ($node) { $value = $node.InnerText; break }
        }
        catch { continue }
    }
    if ($value) {
        # Android escapes in the source what the device draws unescaped.
        $value = $value -replace "\\'", "'" -replace '\\"', '"' -replace '\\n', ' '
    }
    $script:resCache[$cacheKey] = $value
    return $value
}

function Resolve-StepLabel {
    param([string]$Label, [string]$Arg)
    if (-not $Label) { return $null }
    if ($Label.StartsWith('@string/')) {
        $name = $Label.Substring(8)
        $resolved = Get-ResourceValue -Folder $script:lang.resFolder -Name $name
        if (-not $resolved) { $resolved = Get-ResourceValue -Folder 'values' -Name $name }
        if ($resolved -and $Arg) { $resolved = $resolved -replace '%(?:1\$)?s', $Arg }
        return $resolved
    }
    return $Label
}

function Get-MarkerTexts {
    # The tokens that prove the destination opened. The catalog's `expect` is authored against the
    # English value; in the other language the same expectRes draws its own value, so both are
    # acceptable and the localized one is tried first.
    param($Record)
    $markers = @()
    # An `expectId` wins over both text forms where the catalog declares one: a resource-id is not
    # translated and does not collapse with the screen width, which a label does on both counts. Main
    # is why the field exists - its declared marker was the add-resource button's LABEL, which is
    # drawn only while the button has room for it; at 360 dp the button is icon-only, so the walk
    # refused the whole matrix reporting that the app never reached its start screen, on a device
    # that was sitting on the start screen (measured emulator-5554, 2026-09-20). Matching it is
    # Get-Haystack's job, and it reads the raw tree for ids precisely because a container id never
    # reaches the parsed node list.
    if ($Record.expectId) { $markers += [string]$Record.expectId }
    $localized = Get-ResourceValue -Folder $script:lang.resFolder -Name $Record.expectRes
    if ($localized) { $markers += $localized }
    if ($Record.expect -and -not $markers.Contains([string]$Record.expect)) { $markers += [string]$Record.expect }
    return ,$markers
}

# --- scrolling -----------------------------------------------------------------------------------

$script:screenW = 1080
$script:screenH = 2400

function Read-ScreenSize {
    # The CURRENT size, rotation applied. `wm size` reports the natural size, so in landscape a
    # 720x1280 bench kept swiping from y=960 on a 720-high screen - below the edge, scrolling nothing -
    # and every hunt on a long settings page gave up (emulator-5562, 2026-09-25, headerAudio).
    $displays = Invoke-Shell 'dumpsys window displays'
    if ($displays.Exit -eq 0) {
        $cur = [regex]::Match([string]($displays.Output -join ' '), '\bcur=(\d+)x(\d+)')
        if ($cur.Success) {
            $script:screenW = [int]$cur.Groups[1].Value
            $script:screenH = [int]$cur.Groups[2].Value
            return
        }
    }
    $sizeProbe = Invoke-Shell 'wm size'
    if ($sizeProbe.Exit -ne 0) { return }
    $text = [string]($sizeProbe.Output -join ' ')
    $m = [regex]::Match($text, 'Override size:\s*(\d+)x(\d+)')
    if (-not $m.Success) { $first = [regex]::Match($text, '(\d+)x(\d+)'); if ($first.Success) { $m = $first } }
    if ($m.Success) {
        $script:screenW = [int]$m.Groups[1].Value
        $script:screenH = [int]$m.Groups[2].Value
    }
}

function Invoke-ScrollDown {
    # 1200 ms, not 400: a fast swipe flings, and on a 576 px landscape viewport one fling carried the page past a 96 px row no read ever saw (rowSecureSensitiveScreens, emulator-5560, 2026-10-03). The drag stays between 30% and 62% of the height because a dialog is shorter than the screen: a swipe starting on the scrim scrolls nothing, which made the Select Folder dialog look unscrollable to the walk.
    Invoke-AdbVerb -Arguments @('swipe', '-X', ([int]($script:screenW / 2)), '-Y', ([int]($script:screenH * 0.62)), '-X2', ([int]($script:screenW / 2)), '-Y2', ([int]($script:screenH * 0.30)), '-Duration', '1200') | Out-Null
}

function Invoke-ScrollUp {
    Invoke-AdbVerb -Arguments @('swipe', '-X', ([int]($script:screenW / 2)), '-Y', ([int]($script:screenH * 0.30)), '-X2', ([int]($script:screenW / 2)), '-Y2', ([int]($script:screenH * 0.62)), '-Duration', '1200') | Out-Null
}

function Reset-ListToTop {
    # One upward settle pass so every hunt starts from a known position: the hunt travels one way
    # only, so a control above the previous entry's stopping point is unreachable without it.
    $before = Read-UiDump
    for ($i = 0; $i -lt (2 * $MaxScrolls); $i++) {
        Invoke-ScrollUp
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
        $after = Read-UiDump
        if ($before -and $after -and (Get-Haystack $before) -eq (Get-Haystack $after)) { break }
        $before = $after
    }
}

function Find-OnScreenOrHunt {
    # The current screen first, the top-down hunt only when the control is not on it. An unconditional
    # reset before every section read made one expand node cost six full-page hunts, and a 14-section
    # settings screen took 40 minutes (measured emulator-5562, 2026-09-25).
    param([Parameter(Mandatory)][string]$ResourceId)
    $dump = Invoke-ScrollToVisible -ResourceId $ResourceId -Cap 0
    if ($dump) { return $dump }
    Reset-ListToTop
    return (Invoke-ScrollToVisible -ResourceId $ResourceId -Cap $MaxScrolls)
}

# --- reaching controls ---------------------------------------------------------------------------

function Invoke-FastTap {
    # One tree read, then one raw tap at the centre of the matching node. The verbs (tap-id,
    # tap-label) each read the tree themselves through a second process: 6.3 s per tap against about
    # 2.5 s here (measured over 63 taps, emulator-5560, 2026-10-03, where taps and tree reads were
    # 70% of the run). The coordinate comes from the tree read an instant before, never from memory,
    # so the rule against remembered coordinates still holds. Falls back to the verbs when the raw
    # path is unavailable; a node that is simply not on screen answers exit 8 at once.
    param([string]$ResourceId, [string]$Label, [switch]$Exact, [int]$Index = 1)
    $dump = Read-UiDumpFast
    if ($dump -and (Dismiss-ImmersiveClingIfPresent -DumpFile $dump.file)) {
        $dump = Read-UiDumpFast
    }
    if (-not $dump) {
        if ($ResourceId) {
            $verbArgs = @('tap-id', '-ResourceId', $ResourceId, '-Exact')
            if ($Index -gt 1) { $verbArgs += @('-Index', "$Index") }
            return (Invoke-AdbVerb -Arguments $verbArgs)
        }
        $verbArgs = @('tap-label', '-Label', $Label)
        if ($Exact) { $verbArgs += '-Exact' }
        return (Invoke-AdbVerb -Arguments $verbArgs)
    }
    $xmlText = Get-FmsFileDoContent -LiteralPath $dump.file -Raw -Encoding UTF8
    $hits = [System.Collections.Generic.List[object]]::new()
    $disabledHit = $false
    foreach ($m in [regex]::Matches($xmlText, '<node [^>]*>')) {
        $tag = $m.Value
        $bounds = [regex]::Match($tag, 'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
        if (-not $bounds.Success) { continue }
        $match = $false
        if ($ResourceId) {
            $rid = ([regex]::Match($tag, ' resource-id="([^"]*)"')).Groups[1].Value
            $match = ($rid -eq $ResourceId -or $rid.EndsWith(":id/$ResourceId"))
        }
        else {
            $text = [System.Net.WebUtility]::HtmlDecode(([regex]::Match($tag, ' text="([^"]*)"')).Groups[1].Value)
            $desc = [System.Net.WebUtility]::HtmlDecode(([regex]::Match($tag, ' content-desc="([^"]*)"')).Groups[1].Value)
            foreach ($candidate in @($text, $desc)) {
                if (-not $candidate) { continue }
                if ($Exact) { if ($candidate -ieq $Label) { $match = $true } }
                elseif ($candidate.IndexOf($Label, [StringComparison]::OrdinalIgnoreCase) -ge 0) { $match = $true }
            }
        }
        if (-not $match) { continue }
        if ($tag -match ' enabled="false"') { $disabledHit = $true; continue }
        $l = [int]$bounds.Groups[1].Value; $t = [int]$bounds.Groups[2].Value
        $r = [int]$bounds.Groups[3].Value; $b = [int]$bounds.Groups[4].Value
        if ($r -le $l -or $b -le $t) { continue }
        $hits.Add([pscustomobject]@{ X = [int](($l + $r) / 2); Y = [int](($t + $b) / 2) })
    }
    $what = if ($ResourceId) { "the resource-id '$ResourceId'" } else { "the label '$Label'" }
    if ($hits.Count -lt $Index) {
        if ($disabledHit) {
            return [pscustomobject]@{ Exit = 8; Output = "FAIL (8) - node carrying $what is disabled - nothing was tapped. The tree is at $($dump.file)" }
        }
        return [pscustomobject]@{ Exit = 8; Output = "FAIL (8) - no visible node carries $what - nothing was tapped. The tree is at $($dump.file)" }
    }
    $hit = $hits[$Index - 1]
    $tapped = Invoke-Shell "input tap $($hit.X) $($hit.Y)"
    Write-Timeline -Kind 'tap' -Detail "$(if ($ResourceId) { $ResourceId } else { $Label })" -Extra @{ x = $hit.X; y = $hit.Y; device = $script:dev }
    return [pscustomobject]@{ Exit = $tapped.Exit; Output = "TAP-FAST $what at $($hit.X),$($hit.Y)" }
}

function Invoke-TapOnce {
    # One reach attempt: the `via` control first (a popup's opener), then the record's own control.
    # Only tap-id and tap-label are ever used - a remembered coordinate is how a tap lands on the
    # neighbouring row of a list that scrolled.
    param($Record)
    if ($Record.via) {
        $via = Invoke-FastTap -ResourceId ([string]$Record.via)
        if ($via.Exit -ne 0) { return $via }
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
    }
    elseif ($Record.viaLabel) {
        # A per-row opener: the resource card's overflow button carries no distinguishing id, only a
        # description naming its row, and the first overflow on Main belongs to a virtual resource
        # whose menu has no Edit item.
        $via = Invoke-FastTap -Label (Resolve-StepLabel -Label $Record.viaLabel -Arg ([string]$Record.viaLabelArg)) -Exact
        if ($via.Exit -ne 0) { return $via }
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
    }
    if ($Record.itemId) {
        # `tap-first-item`: the first ROW of a list, by the id its rows share. Tapping the list's own
        # id lands on its centre, which is whatever row or gap happens to sit there - on 2026-09-25 it
        # ticked a select checkbox and the player was scored failed on a browse screen.
        return (Invoke-FastTap -ResourceId ([string]$Record.itemId) -Index 1)
    }
    if ($Record.resourceId) {
        return (Invoke-FastTap -ResourceId ([string]$Record.resourceId))
    }
    $label = Resolve-StepLabel -Label $Record.label
    if (-not $label) {
        return [pscustomobject]@{ Exit = 8; Output = "label '$($Record.label)' resolved to nothing in '$($script:lang.id)'" }
    }
    # `exactLabel` is for a screen where one string is a substring of another: the system grant
    # dialog's own title contains the word the ALLOW button carries, and a substring match tapped the
    # TITLE, leaving the dialog open and the walk stalled three steps later on a control the dialog
    # was covering (measured emulator-5554, 2026-09-20).
    return (Invoke-FastTap -Label $label -Exact:([bool]$Record.exactLabel))
}

function Invoke-ReachControl {
    # Tap one control, hunting for it with scroll passes when it is not on screen yet. A settings
    # tab or a popup item can sit below the fold, and a tap verb only sees what is rendered.
    param($Record, [int]$Cap)
    $tap = Invoke-TapOnce -Record $Record
    if ($tap.Exit -eq 0) { return $tap }
    Reset-ListToTop
    $lastSeen = $null
    for ($try = 0; $try -lt $Cap -and $tap.Exit -ne 0; $try++) {
        Invoke-ScrollDown
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
        $tap = Invoke-TapOnce -Record $Record
        if ($tap.Exit -eq 0) { break }
        $current = Read-UiDump
        if ($current) {
            $h = Get-Haystack $current
            if ($h -eq $lastSeen) { break }
            $lastSeen = $h
        }
    }
    return $tap
}

function Invoke-ScrollToVisible {
    # Scroll until a control is rendered, WITHOUT tapping it: the prelude to reading a toggle's
    # state, where the tap itself is the action being decided on.
    param([Parameter(Mandatory)][string]$ResourceId, [int]$Cap)
    for ($try = 0; $try -le $Cap; $try++) {
        $dump = Read-UiDump
        if ($dump) {
            $hit = @($dump.nodes | Where-Object { $_.resIdShort -eq $ResourceId })
            # The parsed list carries only nodes that draw text or a description, and a toggle ROW is
            # a container - its title and its switch are the labelled nodes, not the row. Read the raw
            # tree as well, or a row that is on screen reads as never reached; the caller then scrolls
            # a settings page to its end and reports a present control missing (measured
            # emulator-5554, 2026-09-20, rowSecureSensitiveScreens).
            if ($hit.Count -eq 0 -and $dump.file -and (Test-FmsFileDoPath -LiteralPath $dump.file)) {
                $rawTree = Get-FmsFileDoContent -LiteralPath $dump.file -Raw -Encoding UTF8
                if ($rawTree -match ('resource-id="[^"]*/' + [regex]::Escape($ResourceId) + '"')) { return $dump }
            }
            if ($hit.Count -gt 0) { return $dump }
        }
        if ($try -eq $Cap) { return $null }
        Invoke-ScrollDown
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
    }
    return $null
}

function Test-SettingsTabSelected {
    # True when the node drawing $Label, or one of its three nearest ancestors (the TabView that owns
    # the custom tab text), carries selected="true" in the raw tree.
    param([string]$DumpFile, [string]$Label)
    try { $xml = [xml](Get-FmsFileDoContent -LiteralPath $DumpFile -Raw -Encoding UTF8) } catch { return $false }
    foreach ($node in @($xml.SelectNodes('//node') | Where-Object { $_.GetAttribute('text') -eq $Label })) {
        $cursor = $node
        for ($depth = 0; $depth -le 3 -and $cursor -is [System.Xml.XmlElement]; $depth++) {
            if ($cursor.GetAttribute('selected') -eq 'true') { return $true }
            $cursor = $cursor.ParentNode
        }
    }
    return $false
}

function Invoke-SelectSettingsTab {
    # Settings reopens on the tab it last remembered, so a tab tap is judged by the tab strip's own
    # selected state, never assumed. The label is matched exactly: a substring match can land on a
    # row of the current page that merely contains the tab's word. Returns $null or a reason.
    param($Record)
    $label = Resolve-StepLabel -Label $Record.label
    if (-not $label) { return "tab label '$($Record.label)' resolved to nothing in '$($script:lang.id)'" }
    for ($attempt = 1; $attempt -le 2; $attempt++) {
        $tap = Invoke-AdbVerb -Arguments @('tap-label', '-Label', $label, '-Exact')
        if ($tap.Exit -ne 0) { return "the '$label' settings tab could not be tapped: $($tap.Output)" }
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
        $dump = Read-UiDump
        if ($dump -and $dump.file -and (Test-SettingsTabSelected -DumpFile $dump.file -Label $label)) {
            Reset-ListToTop
            return $null
        }
    }
    return "the '$label' settings tab was tapped twice and never read back as selected"
}

function Invoke-ReachRecord {
    # A catalog record whose parent is `settings` is a tab, reached and CONFIRMED through the tab
    # strip; every other record is a control hunted on the current screen. Same result shape either way.
    param($Record, [int]$Cap)
    if ($Record.section) {
        # The control lives inside a collapsible section, and a collapsed section's rows are GONE:
        # no amount of scrolling reveals them (2026-09-25, eight Management-tab dialogs unreachable).
        $sectionReason = Set-SectionState -HeaderId ([string]$Record.section) -ContainerId ([string]$Record.sectionContainer) -Open $true
        if ($sectionReason) { return [pscustomobject]@{ Exit = 8; Output = $sectionReason } }
    }
    if ($Record.enableToggle) {
        Set-SweepDevicePrep -Package $pkg
        $toggleReason = Invoke-SetToggleRow -RowId ([string]$Record.enableToggle) -Want $true
        if ($toggleReason) { return [pscustomobject]@{ Exit = 8; Output = $toggleReason } }
    }
    if (Test-SectionRecord $Record) {
        $openReason = Set-SectionState -HeaderId ([string]$Record.resourceId) -ContainerId ([string]$Record.containerId) -Open $true
        if ($openReason) { return [pscustomobject]@{ Exit = 8; Output = $openReason } }
        # Back to the header, so the marker hunt below starts where the section's content begins.
        $null = Find-OnScreenOrHunt -ResourceId ([string]$Record.resourceId)
        return [pscustomobject]@{ Exit = 0; Output = 'section opened' }
    }
    if ($Record.from -ne 'settings') { return (Invoke-ReachControl -Record $Record -Cap $Cap) }
    $reason = Invoke-SelectSettingsTab -Record $Record
    if ($reason) { return [pscustomobject]@{ Exit = 8; Output = $reason } }
    return [pscustomobject]@{ Exit = 0; Output = 'tab selected' }
}

# --- position tracking and recovery --------------------------------------------------------------

# The stack of opened levels. A level is REAL when its surface answers BACK presses (an activity or
# a dialog); a settings tab or an in-page section header only switches what is rendered inside the
# activity, so it is popped silently - one BACK from a settings tab exits the whole activity, not
# one tab.
$script:pos = [System.Collections.Generic.List[object]]::new()
$script:consecutiveUnreachable = 0
$script:rehomeCount = 0

function Test-LevelReal {
    param($Record)
    return ($Record.from -ne 'settings' -and $Record.from -ne 'settings-media')
}

function Push-Level {
    param($Record)
    if ($Record.id -eq 'main') { return }
    $script:pos.Add([pscustomobject]@{ rec = $Record; real = (Test-LevelReal $Record) })
}

function Pop-RealLevels {
    # Press BACK once per real level popped; silent levels ride along without a press.
    param([int]$Count)
    while ($Count -gt 0 -and $script:pos.Count -gt 0) {
        $top = $script:pos[$script:pos.Count - 1]
        $script:pos.RemoveAt($script:pos.Count - 1)
        if ($top.real) {
            Invoke-AdbVerb -Arguments @('key', '-Key', 'BACK') | Out-Null
            Wait-FmsFileDoDuration -Milliseconds $SettleMs
            $Count--
        }
    }
}

function Pop-UntilId {
    param([string]$Id)
    while ($script:pos.Count -gt 0 -and $script:pos[$script:pos.Count - 1].rec.id -ne $Id) {
        $top = $script:pos[$script:pos.Count - 1]
        $script:pos.RemoveAt($script:pos.Count - 1)
        if ($top.real) {
            Invoke-AdbVerb -Arguments @('key', '-Key', 'BACK') | Out-Null
            Wait-FmsFileDoDuration -Milliseconds $SettleMs
        }
    }
}

function Pop-UntilMain {
    Pop-UntilId '<never-matches>'
}

function Invoke-NavigateTo {
    # Stand where the entry's `from` says the walk should stand, before reaching for its control.
    # The catalog's declared order keeps the walk on the right parent most of the time; the tab
    # switches and the occasional re-climb it does not carry are navigation, and navigation is done
    # HERE rather than scored as an unreachable screen.
    param([string]$FromId)
    if (-not $FromId -or $FromId -eq 'main' -or $FromId -eq $screenById['main'].id) {
        if ($script:pos.Count -gt 0) { Pop-UntilMain }
        return
    }
    $fromRec = $screenById[$FromId]
    if (-not $fromRec) { return }
    if ($script:pos.Count -gt 0 -and $script:pos[$script:pos.Count - 1].rec.id -eq $FromId) { return }
    if ($fromRec.from -eq 'settings') {
        # A settings tab: reachable by tapping its label from inside SettingsActivity, never by BACK.
        Pop-UntilId 'settings'
        if ($script:pos.Count -eq 0 -or $script:pos[$script:pos.Count - 1].rec.id -ne 'settings') {
            $settingsTap = Invoke-ReachControl -Record $screenById['settings'] -Cap $MaxScrolls
            if ($settingsTap.Exit -ne 0) { return }
            Push-Level $screenById['settings']
            Wait-FmsFileDoDuration -Milliseconds $SettleMs
        }
        $tabTap = Invoke-ReachRecord -Record $fromRec -Cap $MaxScrolls
        if ($tabTap.Exit -ne 0) { return }
        Push-Level $fromRec
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
        return
    }
    $inStack = $false
    foreach ($level in $script:pos) { if ($level.rec.id -eq $FromId) { $inStack = $true; break } }
    if ($inStack) { Pop-UntilId $FromId; return }
    # Not in the stack: climb the declared chain from a known position instead of guessing taps.
    Pop-UntilMain
    $chain = [System.Collections.Generic.List[object]]::new()
    $cursor = $fromRec
    while ($cursor -and $cursor.id -ne 'main' -and $cursor.from) {
        $chain.Insert(0, $cursor)
        $cursor = $screenById[$cursor.from]
    }
    foreach ($anc in $chain) {
        $null = Invoke-ReachRecord -Record $anc -Cap $MaxScrolls
        Push-Level $anc
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
    }
}

function Test-AppInFront {
    $current = Invoke-AdbVerb -Arguments @('current')
    return ($current.Exit -eq 0 -and $current.Output -match [regex]::Escape($APP_PACKAGE))
}

function Get-ForeignWindowPackage {
    # The package drawn on top when it is not the app, from the window that actually holds focus. A
    # system dialog is a window, not an activity, so the app-in-front guard cannot see it - and a
    # control read "not found" behind such a window is not a lost walk and not a broken screen.
    $dump = Invoke-Shell 'dumpsys window'
    if ($dump.Exit -ne 0) { return $null }
    $m = [regex]::Match($dump.Output, 'mCurrentFocus=Window\{[^}]*u0?\s([\w.]+)/')
    if (-not $m.Success) {
        if ($dump.Output -match 'mCurrentFocus=Window\{[^}]*ImmersiveModeConfirmation') { return 'android:ImmersiveModeConfirmation' }
        return $null
    }
    $pkg = $m.Groups[1].Value
    if ($pkg.StartsWith($APP_PACKAGE)) { return $null }
    return $pkg
}

function Restore-WalkPosition {
    # Force-stop, launch the entry point, replay the tracked stack. The relaunch is the point: a
    # task left alive resumes wherever it was, and no phone screen can be launched directly to skip
    # the stack. Returns how many levels were actually re-entered, which is what tells "the control
    # is not where the list says" from "the walk is still lost".
    param([int]$SettleFor)
    Invoke-AdbVerb -Arguments @('stop') | Out-Null
    Wait-FmsFileDoDuration -Milliseconds $SettleFor
    Invoke-AdbVerb -Arguments @('launch') | Out-Null
    Wait-FmsFileDoDuration -Milliseconds $SettleFor
    $restored = 0
    foreach ($level in $script:pos) {
        $step = Invoke-ReachRecord -Record $level.rec -Cap $MaxScrolls
        if ($step.Exit -ne 0) { break }
        Wait-FmsFileDoDuration -Milliseconds $SettleFor
        $restored++
    }
    return $restored
}

$script:mainRefusalSeq = 0
$script:mainRefusalNote = ''

function Save-MainScreenRefusal {
    # What the walk SAW at the moment it gave up: the tree, the window that actually held focus, and
    # the markers it was looking for, written beside the corpus. None of that survives the run
    # otherwise, and three wrong causes were already talked into S2380 by reasoning from the refusal
    # TEXT instead of from the screen. Returns a short note naming the artifact for the reason string.
    param($Dump, [string[]]$Markers)
    $script:mainRefusalSeq++
    $stamp = '{0:d2}' -f $script:mainRefusalSeq
    $treePath = $null
    if ($Dump -and $Dump.file -and (Test-FmsFileDoPath -LiteralPath $Dump.file)) {
        $treePath = Join-Path $outPath "refusal-main-screen-$stamp.xml"
        Copy-FmsFileDoItem -Source $Dump.file -Destination $treePath -Replace -Permanent
    }
    $current = Invoke-AdbVerb -Arguments @('current')
    $focus = Get-ForeignWindowPackage
    $nodeInfo = if ($Dump) { "$(@($Dump.nodes).Count)" } else { 'none - the dump verb returned no tree' }
    $treeInfo = if ($treePath) { $treePath } else { 'not captured' }
    $focusInfo = if ($focus) { $focus } else { 'none - the app held focus, or the window dump was unreadable' }
    $notePath = Join-Path $outPath "refusal-main-screen-$stamp.txt"
    @(
        'refusal:  the app never reached its start screen',
        "attempt:  $stamp",
        "at:       $((Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ'))",
        "markers:  $($Markers -join ' | ')",
        "nodes:    $nodeInfo",
        "tree:     $treeInfo",
        "current:  $($current.Output)",
        "focus:    $focusInfo"
    ) -join [Environment]::NewLine | Set-FmsFileDoContent -LiteralPath $notePath -Encoding UTF8
    return "diagnostic: $notePath"
}

function Wait-ForMainScreen {
    # The one position the walk can verify it reached: the entry point's own marker, in the current
    # combination's language. The wizard's title shares the marker string with the button label on
    # Main, so a wizard still open - a setup that did not finish by itself - is backed out of rather
    # than accepted as the start screen.
    param([int]$Attempts = 10)
    $main = $screenById['main']
    $markers = Get-MarkerTexts -Record $main
    $lastDump = $null
    for ($i = 0; $i -lt $Attempts; $i++) {
        Wait-FmsFileDoDuration -Milliseconds 1000
        $dump = Read-UiDump
        if ($dump) {
            $lastDump = $dump
            $h = Get-Haystack $dump
            if ($h -match 'cardLocalFolder') {
                Invoke-AdbVerb -Arguments @('key', '-Key', 'BACK') | Out-Null
                continue
            }
            foreach ($mk in $markers) { if (Test-HaystackHasToken $h $mk) { return $true } }
        }
    }
    $script:mainRefusalNote = Save-MainScreenRefusal -Dump $lastDump -Markers $markers
    return $false
}

# --- evidence ------------------------------------------------------------------------------------

function Save-Shot {
    # One screenshot, moved under the combination-and-screen name. A frame under FLAG_SECURE comes
    # back black BY DESIGN; the tree the shot verb pulls beside it is the evidence then, and the
    # caller scores `manual`, never `failed`.
    param([Parameter(Mandatory)][string]$Name, [switch]$SkipRotationAssert)
    # Re-assert the rotation immediately before the capture. Every tree read opens a UiAutomation
    # connection, and that connection restores the rotation state it cached when it closes - so a
    # combination that rotated correctly at its start drifts back to portrait somewhere inside a long
    # screen list. Measured emulator-5554 2026-09-20: a two-screen run rotated, and the 43-screen run
    # right after it produced 44 landscape-labelled frames of which 0 were wide.
    if ($null -ne $script:userRotation -and -not $SkipRotationAssert) {
        Invoke-Shell "settings put system user_rotation $($script:userRotation)" | Out-Null
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
    }
    $shot = Invoke-AdbJson -Arguments @('shot', '-Json')
    if (-not $shot -or -not $shot.file) { return $null }
    $dest = Join-Path $outPath "$Name.png"
    Move-FmsFileDoItem -Source $shot.file -Destination $dest -Replace -Permanent -NoUndo
    Write-Timeline -Kind 'shot' -Detail $Name -Extra @{ file = (Split-Path -Leaf $dest); device = $script:dev }
    $out = [ordered]@{ file = $dest; secure = [bool]$shot.secureWindow; treeFile = $null; rotationMismatch = $false }
    # The frame's own pixels decide, not the setting's read-back: a mislabelled frame is the one
    # artifact this sweep cannot recover from, because every later stage trusts the name.
    if ($null -ne $script:userRotation) {
        try {
            Add-Type -AssemblyName System.Drawing
            $probe = [System.Drawing.Bitmap]::FromFile($dest)
            $isWide = $probe.Width -gt $probe.Height
            $probe.Dispose()
            $wantWide = ($script:userRotation -ne 0)
            if ($isWide -ne $wantWide) { $out.rotationMismatch = $true }
        } catch {
            # Unreadable here means the compression stage will classify it too; leaving the flag
            # false keeps that one verdict in one place rather than splitting it across two stages.
        }
    }
    if ($shot.secureWindow -and $shot.treeFile -and (Test-FmsFileDoPath -LiteralPath $shot.treeFile)) {
        $treeDest = Join-Path $outPath "$Name.flagsecure.xml"
        Move-FmsFileDoItem -Source $shot.treeFile -Destination $treeDest -Replace -Permanent -NoUndo
        $out.treeFile = $treeDest
    }
    return $out
}

function Save-Tree {
    param([Parameter(Mandatory)][string]$DumpFile, [Parameter(Mandatory)][string]$Name)
    if (-not (Test-FmsFileDoPath -LiteralPath $DumpFile)) { return $null }
    $dest = Join-Path $outPath "$Name.xml"
    Copy-FmsFileDoItem -Source $DumpFile -Destination $dest -Replace -Permanent
    return $dest
}

# --- combination state (step 04.2) ---------------------------------------------------------------

$script:lang = $languageValues[0]
if ($script:lang -is [string]) { $script:lang = @{ id = $script:lang; resFolder = 'values'; appLocale = $script:lang } }

function Assert-Bench {
    param([string]$ProfileId, [string]$Serial)
    $benchArgs = @('-Assert', '-Profile', $ProfileId, '-DeviceId', $Serial)
    $null = & pwsh -NoProfile -File $benchScript @benchArgs 2>&1
    return ($LASTEXITCODE -eq 0)
}

function Set-ThemeBroadcast {
    # Returns $null on success, a reason string otherwise. The comparison is against the hook's
    # result code - the one channel that distinguishes "applied" from "no receiver" - never against
    # the exit code of the broadcast.
    param([string]$Theme)
    # --include-stopped-packages: a force-stopped package is excluded from implicit delivery by
    # default, so after a cold `stop` the broadcast answered result=0 and the combination was refused
    # as "no hook" on a build that carries one (emulator-5554, 2026-09-20). The flag starts the
    # process for the receiver; the stored value is read by the next Activity onCreate.
    $call = Invoke-Shell "am broadcast --include-stopped-packages -a com.sza.fastmediasorter.debug.THEME_TEST_SET --es theme $Theme -p $pkg"
    if ($call.Exit -ne 0) { return "the theme broadcast failed: $($call.Output)" }
    $m = [regex]::Match($call.Output, 'result=(-?\d+)')
    if (-not $m.Success) { return "the theme broadcast printed no result code: $($call.Output)" }
    $code = [int]$m.Groups[1].Value
    if ($code -eq $THEME_ACK_APPLIED) { return $null }
    if ($code -eq $THEME_ACK_REJECTED) { return "the hook rejected '$Theme' - not one of the nine values" }
    return "no theme hook answered (result=$code) - this build carries no ThemeTestReceiver"
}

function Set-Language {
    # Per-app locale, outside the per-screen loop by construction: this runs once per combination,
    # before any screen is reached, because the switch recreates the activity.
    param([string]$Locale)
    $set = Invoke-Shell "cmd locale set-app-locales $pkg --locales $Locale"
    if ($set.Exit -ne 0) { return "setting the app locale to $Locale failed: $($set.Output)" }
    Wait-FmsFileDoDuration -Milliseconds $SettleMs
    $get = Invoke-Shell "cmd locale get-app-locales $pkg"
    if ($get.Exit -ne 0) { return "reading back the app locale failed: $($get.Output)" }
    if ($get.Output -notmatch [regex]::Escape($Locale)) { return "the app locale read back as '$($get.Output.Trim())', not $Locale" }
    return $null
}

function Set-Orientation {
    param([int]$UserRotation)
    $script:userRotation = $UserRotation
    $a = Invoke-Shell 'settings put system accelerometer_rotation 0'
    if ($a.Exit -ne 0) { return "switching accelerometer rotation off failed: $($a.Output)" }
    $u = Invoke-Shell "settings put system user_rotation $UserRotation"
    if ($u.Exit -ne 0) { return "writing user_rotation failed: $($u.Output)" }
    Wait-FmsFileDoDuration -Milliseconds $SettleMs
    $check = Invoke-Shell 'settings get system user_rotation'
    if ($check.Exit -ne 0) { return "reading back user_rotation failed: $($check.Output)" }
    if ($check.Output.Trim() -ne [string]$UserRotation) { return "user_rotation read back as '$($check.Output.Trim())', not $UserRotation" }
    return $null
}

function Invoke-CombinationState {
    # Bring the device to the declared combination and CONFIRM each step. Returns $null when every
    # step is confirmed, otherwise the reason the walk refuses the combination - a frame labelled
    # with settings it does not have is the one artifact this sweep cannot recover from.
    param($Combo, [string]$Serial)
    if (-not (Assert-Bench -ProfileId $Combo.profile -Serial $Serial)) {
        return "the attached device does not match the '$($Combo.profile)' bench (ui-sweep-bench -Assert failed)"
    }
    $themeReason = Set-ThemeBroadcast -Theme $Combo.theme
    if ($themeReason) { return $themeReason }
    $langReason = Set-Language -Locale $Combo.language.appLocale
    if ($langReason) { return $langReason }
    $rotReason = Set-Orientation -UserRotation ([int]$Combo.orientation.userRotation)
    if ($rotReason) { return $rotReason }
    Read-ScreenSize
    Set-SweepDevicePrep -Package $pkg
    return $null
}

# --- setup / teardown (step 04.3) ----------------------------------------------------------------

$script:secureAvailable = $true

function Invoke-SetToggleRow {
    # Read the switch, tap only when it differs, read again. Returns $null on success, a reason
    # otherwise. A blind tap would flip a switch already in place - and teardown, whose job is to
    # put the protection back, would then switch it OFF.
    param([string]$RowId, [bool]$Want)
    $dump = Invoke-ScrollToVisible -ResourceId $RowId -Cap $MaxScrolls
    if (-not $dump) { return "the '$RowId' row never became visible" }
    $checked = Get-CheckedState -DumpFile $dump.file -RowId $RowId
    if ($null -eq $checked) { return "no readable checked state on '$RowId'" }
    if ($checked -ne $Want) {
        # The switch, not the row: a row's centre lands on whatever sits mid-width, and on a 360 dp
        # bench that is the row's help button, so the tap opened the mini-game's help and left the
        # switch off (rowEmbeddedGame, emulator-5570, 2026-10-08).
        $point = Get-ToggleTapPoint -DumpFile $dump.file -RowId $RowId
        $tap = if ($point) {
            Write-Timeline -Kind 'tap' -Detail "$RowId switch" -Extra @{ x = $point.X; y = $point.Y; device = $script:dev }
            Invoke-Shell "input tap $($point.X) $($point.Y)"
        }
        else { Invoke-AdbVerb -Arguments @('tap-id', '-ResourceId', $RowId, '-Exact') }
        if ($tap.Exit -ne 0) { return "tapping '$RowId' failed: $($tap.Output)" }
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
        $after = Read-UiDump
        if (-not $after) { return "the tree could not be re-read after tapping '$RowId'" }
        $nowChecked = Get-CheckedState -DumpFile $after.file -RowId $RowId
        if ($null -eq $nowChecked -or $nowChecked -ne $Want) {
            return "'$RowId' read back $(if ($null -eq $nowChecked) { 'unreadable' } else { $nowChecked }) after the tap, wanted $Want"
        }
    }
    return $null
}

function Invoke-ExpandSection {
    # Read the state, then act on it - the same rule the toggle rows already follow, and for the same
    # reason. A collapsible settings section PERSISTS its expanded state across app restarts, so a
    # blind tap on the header closes a section a previous run left open, and the row underneath then
    # reports "never became visible" on a screen that was showing it one run earlier. Measured
    # emulator-5554 2026-09-20 on headerStreams and headerAuthorization both, in consecutive runs.
    # The container is the readable signal, not the row: an expanded row can still be below the fold
    # and absent from the tree, while the container sits next to its own header.
    param([Parameter(Mandatory)][string]$HeaderId, [string]$ContainerId)
    return (Set-SectionState -HeaderId $HeaderId -ContainerId $ContainerId -Open $true)
}

function Get-NodeBottom {
    # The bottom edge in pixels of the first node carrying $Id, read from the raw tree; $null if absent.
    param([string]$DumpFile, [string]$Id)
    if (-not $DumpFile -or -not (Test-FmsFileDoPath -LiteralPath $DumpFile)) { return $null }
    $raw = Get-FmsFileDoContent -LiteralPath $DumpFile -Raw -Encoding UTF8
    $m = [regex]::Match($raw, 'resource-id="[^"]*/' + [regex]::Escape($Id) + '"[^>]*bounds="\[\d+,\d+\]\[\d+,(\d+)\]"')
    if (-not $m.Success) { return $null }
    return [int]$m.Groups[1].Value
}

function Get-SectionOpen {
    # Whether a collapsible section is open, judged by its container. The header draws its state only
    # as an accessibility stateDescription, which the tree dump does not carry. Returns $true, $false,
    # or $null when the header itself was never found. A container is GONE while collapsed, so its
    # absence is the collapsed signal - but only once the screen has room below the header: a header
    # on the bottom edge hides an OPEN container too, so the page is moved up one step before the
    # absence is believed.
    param([string]$HeaderId, [string]$Target)
    $dump = Find-OnScreenOrHunt -ResourceId $HeaderId
    if (-not $dump) { return $null }
    if (Test-HaystackHasToken (Get-Haystack $dump) $Target) { return $true }
    $bottom = Get-NodeBottom -DumpFile $dump.file -Id $HeaderId
    if ($null -ne $bottom -and $bottom -gt ($script:screenH * 0.6)) {
        Invoke-ScrollDown
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
        $again = Read-UiDump
        if ($again -and (Test-HaystackHasToken (Get-Haystack $again) $Target)) { return $true }
    }
    return $false
}

function Set-SectionState {
    # Read, then tap only when the section is not already where it is wanted. A section header is a
    # toggle whose state persists across restarts, and every blind tap in this walk has at some point
    # closed a section it meant to open: on 2026-09-25 five Media sub-sections scored `failed` because
    # a run before had left them open. Returns $null on success, a reason otherwise.
    param([Parameter(Mandatory)][string]$HeaderId, [string]$ContainerId, [bool]$Open)
    $target = if ($ContainerId) { $ContainerId } else { $HeaderId -replace '^header', 'container' }
    for ($attempt = 1; $attempt -le 2; $attempt++) {
        $state = Get-SectionOpen -HeaderId $HeaderId -Target $target
        if ($null -eq $state) { return "the section header '$HeaderId' never became visible" }
        if ($state -eq $Open) { return $null }
        # Get-SectionOpen may have moved the page up one step, so the header is found again, not assumed.
        $tap = Invoke-ReachControl -Record @{ resourceId = $HeaderId } -Cap $MaxScrolls
        if ($tap.Exit -ne 0) { return "tapping the section header '$HeaderId' failed: $($tap.Output)" }
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
    }
    $final = Get-SectionOpen -HeaderId $HeaderId -Target $target
    if ($final -eq $Open) { return $null }
    return "'$HeaderId' was tapped twice and '$target' is still $(if ($Open) { 'absent' } else { 'present' }) - the section did not $(if ($Open) { 'open' } else { 'close' })"
}

function Test-SectionRecord {
    # A catalog record whose control is a collapsible section header rather than a screen opener.
    param($Record)
    return ([string]$Record.resourceId -match '^header' -and $Record.from -ne 'settings')
}

function Invoke-CatalogEntrySteps {
    # The interpreter for the catalog's setup and teardown arrays. The entries are data - reach
    # fields, toggle actions, the folder pick - and this walks them in the declared order.
    param($Entry)
    if ($Entry.skipWhenSeedOnMain) {
        # Adding the seeded folder is not idempotent: every run added one more card over the same
        # root (three on emulator-5562 by 2026-09-25), and the extra rows push later Main controls
        # below the fold. A card already drawing the folder name means the resource exists.
        $mainDump = Read-UiDump
        if ($mainDump -and (Test-HaystackHasToken (Get-Haystack $mainDump) $seedFolderName)) {
            Write-Note "setup: $($Entry.id) skipped - Main already lists '$seedFolderName'"
            return $null
        }
    }
    foreach ($step in @($Entry.steps)) {
        if ($step.action -eq 'pick-local-folder') {
            $reason = Invoke-SafFolderPick -FolderName $seedFolderName
            if ($reason) { return $reason }
            continue
        }
        if ($step.action -eq 'confirm') {
            $tap = Invoke-ReachControl -Record @{ resourceId = 'btnAddToResources' } -Cap $MaxScrolls
            if ($tap.Exit -ne 0) { return "the add-resource confirm button never appeared: $($tap.Output)" }
            Wait-FmsFileDoDuration -Milliseconds (2 * $SettleMs)
            continue
        }
        if ($step.action -eq 'toggle-off') {
            $r = Invoke-SetToggleRow -RowId $step.resourceId -Want $false
            if ($r) { return $r }
            continue
        }
        if ($step.action -eq 'toggle-on') {
            $r = Invoke-SetToggleRow -RowId $step.resourceId -Want $true
            if ($r) { return $r }
            continue
        }
        if ($step.action -eq 'select-tab') {
            $r = Invoke-SelectSettingsTab -Record $step
            if ($r) { return $r }
            continue
        }
        if ($step.action -eq 'expand') {
            $r = Invoke-ExpandSection -HeaderId ([string]$step.resourceId) -ContainerId ([string]$step.containerId)
            if ($r) { return $r }
            continue
        }
        $tap = Invoke-TapOnce -Record $step
        if ($tap.Exit -ne 0) { return "setup step ($($step.resourceId)$($step.label)) failed: $($tap.Output)" }
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
    }
    $backAfter = if ($null -ne $Entry.backAfter) { [int]$Entry.backAfter } else { 1 }
    for ($b = 0; $b -lt $backAfter; $b++) {
        Invoke-AdbVerb -Arguments @('key', '-Key', 'BACK') | Out-Null
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
    }
    return $null
}

function Invoke-SafFolderPick {
    # The system folder picker no build setting can route around on a flavor without all-files
    # access. The wizard's own two controls are reached by id; DocumentsUI is driven by its stable
    # labels - the picker speaks the SYSTEM language, so those are literals and are never resolved
    # through the app's resources.
    param([Parameter(Mandatory)][string]$FolderName)
    $steps = @(
        # The wizard opens on the resource-TYPE chooser, not on the local-folder page: measured
        # emulator-5554 2026-09-20, where btnAddManually was absent and the tree carried six
        # cardXxx choices instead. Optional, because a build offering a single type would land on
        # the page directly and a hard tap here would then refuse a wizard that is working.
        @{ name = 'resource-type-local'; id = 'cardLocalFolder'; optional = $true },
        @{ name = 'add-manually'; id = 'btnAddManually' },
        # btnRoot is the second door: a build whose manifest cannot obtain all-files access draws no
        # SAF button, and the quick-root button then launches the same picker. It lost the grant
        # until S3354 made it dismiss the dialog first, so a build older than that fix lists nothing
        # after the pick - the resource-list screens then fail as observed defects, not silently.
        @{ name = 'browse-with-saf'; ids = @('btnBrowseWithSAF', 'btnRoot') },
        # The breadcrumb, read before anything scrolls: the picker reopened three levels down
        # (Download > FastMediaSorter_Test > Docs) and the 'Show roots' hunt scrolled the list, which
        # collapsed the app bar and took the breadcrumb with it - so 'Download' was on screen when
        # the picker opened and gone by the time it was looked for (emulator-5570, 2026-10-08).
        # Cap 0: this step taps what is already there or nothing.
        @{ name = 'breadcrumb-download'; labels = @('Download'); exact = $true; optional = $true; cap = 0; skipWhenAt = $true; skipWhenInDownload = $true },
        # Optional: the picker opens on the device root already listing Download, DCIM and the rest,
        # so the roots drawer is needed only when it opens somewhere else - Recent, or a folder a
        # previous grant left it in. Refusing here would refuse a picker showing the destination.
        # The picker reopens where the last grant left it, so both navigation steps are skipped when
        # the breadcrumb already ends in the seed folder (emulator-5560, 2026-09-24: it opened inside
        # FastMediaSorter_UiSweep and the walk refused, looking for Download).
        @{ name = 'show-roots'; labels = @('Show roots'); optional = $true; skipWhenAt = $true; skipWhenInDownload = $true },
        # Both spellings: the roots drawer says 'Downloads', the file list says 'Download', and which
        # of the two the walk meets depends on the step above it having been needed at all.
        @{ name = 'downloads'; labels = @('Download', 'Downloads'); skipWhenAt = $true; skipWhenInDownload = $true },
        @{ name = 'seed-folder'; labels = @($FolderName); skipWhenAt = $true },
        @{ name = 'use-this-folder'; labels = @('USE THIS FOLDER', 'SELECT FOLDER') },
        # The grant dialog the system raises after the folder is chosen - 'Allow <app> to access
        # files in <folder>?'. Optional, because a tree already granted is handed back without it,
        # so a second run on the same emulator never sees this dialog at all.
        @{ name = 'allow-access'; labels = @('ALLOW', 'Allow'); optional = $true; exact = $true }
    )
    # Every step writes down what it tapped and where the screen went. The picker crosses two
    # processes and a system grant dialog, so a step that "succeeded" on the wrong screen looks
    # exactly like one that worked, and the failure then surfaces three steps later on a control
    # nobody expected to be missing (measured emulator-5554, 2026-09-20).
    $trace = [System.Collections.Generic.List[string]]::new()
    $tracePath = Join-Path $outPath 'saf-folder-pick.log'
    $atSeed = $false
    $inDownload = $false
    foreach ($step in $steps) {
        if ($step.skipWhenAt -and $atSeed) {
            $trace.Add("$($step.name): skipped - the picker already stands in $FolderName")
            continue
        }
        if ($step.skipWhenInDownload -and $inDownload) {
            $trace.Add("$($step.name): skipped - the picker already stands in Download")
            continue
        }
        $cap = if ($null -ne $step.cap) { [int]$step.cap } else { $MaxScrolls }
        $tap = $null
        $ids = @(if ($step.ids) { $step.ids } elseif ($step.id) { @($step.id) } else { @() })
        if ($ids.Count -gt 0) {
            # Reached, not merely tapped: a control can sit below the fold on a 360 dp screen, and a
            # bare tap-id exits 8 on a screen that is working. Several ids are alternatives, tried in
            # order - the first one the screen actually carries wins.
            foreach ($id in $ids) {
                $tap = Invoke-ReachControl -Record @{ resourceId = $id } -Cap $cap
                if ($tap.Exit -eq 0) { break }
            }
        }
        else {
            foreach ($label in $step.labels) {
                $tap = Invoke-ReachControl -Record @{ label = $label; exactLabel = $step.exact } -Cap $cap
                if ($tap.Exit -eq 0) { break }
            }
        }
        $verdict = if (-not $tap) { 'no candidate tried' } elseif ($tap.Exit -eq 0) { 'tapped' } else { "exit $($tap.Exit)" }
        $trace.Add("$($step.name): $verdict :: $(($tap.Output -replace '\s+', ' '))")
        if (-not $tap -or $tap.Exit -ne 0) {
            if ($step.optional) { continue }
            $trace -join [Environment]::NewLine | Set-FmsFileDoContent -LiteralPath $tracePath -Encoding UTF8
            return "the folder picker stalled at '$($step.name)' (trace: $tracePath): $($tap.Output)"
        }
        Wait-FmsFileDoDuration -Milliseconds (2 * $SettleMs)
        $after = Read-UiDump
        if ($after) {
            $where = @($after.nodes | Where-Object { $_.resIdShort -in @('header_title', 'breadcrumb_text', 'alertTitle') } |
                ForEach-Object { $_.label }) -join ' | '
            $trace.Add("  -> $where")
            $crumbs = @($after.nodes | Where-Object { $_.resIdShort -eq 'breadcrumb_text' } | ForEach-Object { $_.label })
            $titles = @($after.nodes | Where-Object { $_.resIdShort -eq 'header_title' } | ForEach-Object { [string]$_.label })
            $atSeed = (($crumbs.Count -gt 0 -and $crumbs[-1] -eq $FolderName) -or
                @($titles | Where-Object { $_.EndsWith(" $FolderName") }).Count -gt 0)
            $inDownload = (($crumbs.Count -gt 0 -and $crumbs[-1] -in @('Download', 'Downloads')) -or
                @($titles | Where-Object { $_ -match ' Downloads?$' }).Count -gt 0)
        }
    }
    $trace -join [Environment]::NewLine | Set-FmsFileDoContent -LiteralPath $tracePath -Encoding UTF8
    return $null
}

function Invoke-Setup {
    # Once per bench, before its first combination: secure surfaces photographable, Streams present,
    # one resource configured. A setup step that fails names its refusal; only the secure toggle's
    # failure changes how the catalog is walked (its four surfaces get refused-secure), the rest
    # surface later as honest screen outcomes.
    param([string]$Serial, $Language)
    $script:dev = $Serial
    # Before the first hunt: the swipe geometry defaults to 1080x2400 until read, and on a 720x1280
    # bench that swipe starts below the screen, scrolls nothing, and every setup row reads as absent
    # (emulator-5560, 2026-09-24, rowSecureSensitiveScreens and headerStreams both).
    Read-ScreenSize
    Set-SweepDevicePrep -Package $pkg
    # Setup reaches tabs and rows by label, so the app is put in the language those labels are
    # resolved in before anything is tapped. Without it setup inherited whatever locale an earlier
    # run or a person left behind: the app stood in Russian and setup looked for 'General'
    # (emulator-5570, 2026-10-08).
    $script:lang = if ($Language -is [string]) { @{ id = $Language; resFolder = 'values'; appLocale = $Language } } else { $Language }
    $langReason = Set-Language -Locale $script:lang.appLocale
    if ($langReason) { return "setup could not put the app in its first combination's language: $langReason" }
    # The system picker runs in its own task, so stopping the app leaves a picker an aborted run
    # opened standing on top, and the relaunch never reaches Main (emulator-5560, 2026-09-24).
    Invoke-Shell 'am force-stop com.google.android.documentsui' | Out-Null
    Invoke-AdbVerb -Arguments @('stop') | Out-Null
    Wait-FmsFileDoDuration -Milliseconds $SettleMs
    Invoke-AdbVerb -Arguments @('launch') | Out-Null
    if (-not (Wait-ForMainScreen)) { return "the app never reached its start screen after launch ($script:mainRefusalNote)" }

    foreach ($entry in @($screensDoc.setup)) {
        $reason = Invoke-CatalogEntrySteps -Entry $entry
        if ($reason) {
            if ($entry.id -eq 'setup-disable-secure-screens') {
                $script:secureAvailable = $false
                Write-Note "setup: secure toggle unreachable - the four secure surfaces will be refused ($reason)" -Color Yellow
                # Back to a known position for the next setup entry: force-stop and relaunch rather
                # than guessing how many BACK presses the failed navigation left outstanding.
                Invoke-AdbVerb -Arguments @('stop') | Out-Null
                Wait-FmsFileDoDuration -Milliseconds $SettleMs
                Invoke-AdbVerb -Arguments @('launch') | Out-Null
                $null = Wait-ForMainScreen
                continue
            }
            return $reason
        }
        if ($entry.id -eq 'setup-disable-secure-screens') { $script:secureAvailable = $true }
    }
    if (-not (Wait-ForMainScreen)) { return "the walk is not on the start screen after setup ($script:mainRefusalNote)" }
    return $null
}

function Invoke-Teardown {
    # Runs on every exit path. The read-then-toggle form is what makes this a restore: a switch
    # already back in place is left alone, so teardown is safe to re-run and repairs what an
    # aborted run left behind the next time anything runs.
    param([string]$Serial)
    $script:dev = $Serial
    try {
        Read-ScreenSize
        # Always from a cold Main: an aborted setup leaves the app in front but inside Settings, with
        # no tracked stack for Pop-UntilMain to unwind, and the restore then cannot find btnSettings.
        Invoke-Shell 'am force-stop com.google.android.documentsui' | Out-Null
        Invoke-AdbVerb -Arguments @('stop') | Out-Null
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
        Invoke-AdbVerb -Arguments @('launch') | Out-Null
        $null = Wait-ForMainScreen
        $script:pos.Clear()
        foreach ($entry in @($screensDoc.teardown)) {
            $reason = Invoke-CatalogEntrySteps -Entry $entry
            if ($reason) { Write-Note "teardown: $($entry.id) failed: $reason" -Color Yellow }
        }
    }
    catch {
        Write-Note "teardown: interrupted: $($_.Exception.Message)" -Color Yellow
    }
}

# --- the walk ------------------------------------------------------------------------------------

$script:rows = [System.Collections.Generic.List[object]]::new()
$script:localeOriginal = @{}

function Add-Row {
    param($Row)
    Write-Timeline -Kind 'screen-end' -Detail "$($Row.screen)" -Extra @{ combination = $Row.combination; outcome = $Row.outcome; reason = $Row.detail }
    $script:rows.Add($Row)
}

function Save-Frame {
    # Tree plus screenshot for one extra state of a screen (a scrolled page, a typed field). Same
    # secure and rotation scoring as the base frame, so an extra frame is never better evidence than
    # the base frame it belongs to.
    param([Parameter(Mandatory)][string]$Name, $Dump, [switch]$SkipRotationAssert)
    $rec = [ordered]@{ name = $Name; outcome = 'observed'; detail = $null; shot = $null; tree = $null }
    if ($Dump) { $rec.tree = Save-Tree -DumpFile $Dump.file -Name $Name }
    $s = Save-Shot -Name $Name -SkipRotationAssert:$SkipRotationAssert
    if (-not $s) {
        $rec.outcome = 'manual'
        $rec.detail = 'the screenshot could not be captured'
    }
    else {
        $rec.shot = $s.file
        if ($s.secure) {
            $rec.outcome = 'manual'
            $rec.detail = 'captured under FLAG_SECURE; the tree beside the black frame is the evidence'
            if ($s.treeFile) { $rec.tree = $s.treeFile }
        }
        elseif ($s.rotationMismatch) {
            $rec.outcome = 'manual'
            $rec.detail = 'the frame does not carry the orientation its combination declares'
        }
    }
    return [pscustomobject]$rec
}

function Invoke-ScrollPass {
    # What a person does first on a long screen: reads on. Each page that still shows new content is
    # one frame. The end of the content is two identical reads in a row - one overscroll swipe is the
    # price of knowing, which is also the swipe that has opened a row under the finger on Home, so the
    # catalog opts non-list surfaces out with `scrollPass: false`.
    # Lean on purpose: a page is one screenshot and the end of the content is two identical
    # screenshots, because a UI-tree read costs 2-6 s against 0.7 s for a frame (measured
    # emulator-5560, 2026-10-03) and a scrolled page is corpus material, not a verdict. The rotation
    # re-assert is skipped too - no tree read runs inside the pass, so nothing can drift it.
    param($Screen, [string]$Key, [string]$BaseShotFile)
    $pages = [System.Collections.Generic.List[object]]::new()
    $previousHash = if ($BaseShotFile -and (Test-FmsFileDoPath -LiteralPath $BaseShotFile)) { (Get-FmsFileDoHash -Path $BaseShotFile -Algorithm MD5 -Upper) } else { $null }
    for ($page = 1; $page -le $MaxScrollFrames; $page++) {
        Invoke-ScrollDown
        Wait-FmsFileDoDuration -Milliseconds 400
        $name = "${Key}__$($Screen.id)__s$('{0:d2}' -f $page)"
        $frame = Save-Frame -Name $name -Dump $null -SkipRotationAssert
        if (-not $frame.shot) { break }
        $hash = (Get-FmsFileDoHash -Path $frame.shot -Algorithm MD5 -Upper)
        if ($hash -eq $previousHash) {
            Remove-FmsFileDoItem -Path $frame.shot -Permanent -IgnoreErrors
            break
        }
        $pages.Add($frame)
        $previousHash = $hash
    }
    # Back up by counting the swipes made, not by reading the tree until it stops changing: the
    # tree-driven reset costs a dump per step, which was most of this pass's price. One extra swipe
    # absorbs a fling that fell short; overscrolling at the top is harmless.
    for ($up = 0; $up -le $pages.Count; $up++) {
        Invoke-ScrollUp
        Wait-FmsFileDoDuration -Milliseconds 300
    }
    return @($pages)
}

function Test-KeyboardShown {
    $ime = Invoke-Shell 'dumpsys input_method'
    return ([string]($ime.Output -join ' ') -match 'mInputShown=true')
}

function Hide-Keyboard {
    # BACK closes a shown keyboard, but with none showing it closes the dialog or screen under it, so
    # the keyboard's own state is read first. The frame is taken with the keyboard down: the emulator
    # offers host clipboard contents as suggestion chips on it, and those must not reach a corpus.
    if (Test-KeyboardShown) {
        Invoke-AdbVerb -Arguments @('key', '-Key', 'BACK') | Out-Null
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
    }
}

function Invoke-InputStep {
    # One catalog `inputs` record: the thing a user does on a screen after reading it - focus a field
    # and type, or open a picker. Reached by id or label like every other control, captured, then
    # undone so the next screen is not judged against a typed value. Never touches a coordinate.
    #   text       typed into the focused field (ASCII only - `input text` cannot type Cyrillic)
    #   submit     press ENTER after typing (a search box that filters on submit)
    #   closeWith  'back' presses BACK afterwards (an opened picker or dialog)
    #   closeWithId  tap this control afterwards instead (a search bar with its own close button)
    #   via        a control tapped first to open the field (the search icon)
    #   noRestore  leave the typed text (a field that clears itself)
    param($Input, [string]$Key, [string]$ScreenId, [int]$Number)
    $rec = [ordered]@{
        id = if ($Input.resourceId) { [string]$Input.resourceId } else { [string]$Input.label }
        outcome = 'manual'; detail = $null; shot = $null; tree = $null; text = $Input.text
    }
    $reach = Invoke-ReachControl -Record $Input -Cap $MaxScrolls
    if ($reach.Exit -ne 0) {
        if ($Input.optional -or $Input.stateDependent) { $rec.outcome = 'skipped'; $rec.detail = 'its control is not on screen in this run' }
        else { $rec.outcome = 'unreachable'; $rec.detail = [string]$reach.Output }
        return [pscustomobject]$rec
    }
    Wait-FmsFileDoDuration -Milliseconds $SettleMs
    if ($Input.text) {
        $typed = Invoke-AdbVerb -Arguments @('text', '-Text', [string]$Input.text)
        if ($typed.Exit -ne 0) {
            $rec.detail = "typing into '$($rec.id)' failed: $($typed.Output)"
            return [pscustomobject]$rec
        }
        if ($Input.submit) {
            Invoke-AdbVerb -Arguments @('key', '-Key', 'ENTER') | Out-Null
        }
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
    }
    Hide-Keyboard
    $dump = Read-UiDump
    $markers = Get-MarkerTexts -Record $Input
    $rec.outcome = 'observed'
    if ($dump -and $markers.Count -gt 0) {
        $haystack = Get-Haystack $dump
        $hit = $false
        foreach ($mk in $markers) { if (Test-HaystackHasToken $haystack $mk) { $hit = $true; break } }
        if (-not $hit) { $rec.outcome = 'failed'; $rec.detail = "after the input, expected '$($markers[0])' is not on screen" }
    }
    elseif (-not $dump) { $rec.outcome = 'manual'; $rec.detail = 'the tree could not be read after the input' }
    $frame = Save-Frame -Name "${Key}__${ScreenId}__i$('{0:d2}' -f $Number)" -Dump $dump
    $rec.shot = $frame.shot
    $rec.tree = $frame.tree
    if ($frame.outcome -ne 'observed' -and $rec.outcome -eq 'observed') { $rec.outcome = $frame.outcome; $rec.detail = $frame.detail }

    if ($Input.text -and -not $Input.noRestore -and -not $Input.submit) {
        # MOVE_END then enough DELs for the typed text plus slack: the field may have held a value.
        $dels = (1..(([string]$Input.text).Length + 4) | ForEach-Object { '67' }) -join ' '
        Invoke-Shell 'input keyevent 123' | Out-Null
        Invoke-Shell "input keyevent $dels" | Out-Null
        Hide-Keyboard
    }
    if ($Input.closeWithId) {
        # A search bar that BACK would not close, or that closes the whole activity instead.
        Invoke-AdbVerb -Arguments @('tap-id', '-ResourceId', [string]$Input.closeWithId, '-Exact') | Out-Null
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
    }
    elseif ($Input.closeWith -eq 'back') {
        Invoke-AdbVerb -Arguments @('key', '-Key', 'BACK') | Out-Null
        Wait-FmsFileDoDuration -Milliseconds $SettleMs
    }
    return [pscustomobject]$rec
}

function Invoke-WalkScreen {
    # One catalog record in one combination: navigate, reach, assert, capture, expand, back out.
    param($Screen, [hashtable]$Combo, [string]$Key)

    $row = [ordered]@{
        combination = $Combo.key
        screen      = $Screen.id
        name        = $Screen.name
        outcome     = 'manual'
        detail      = $null
        shot        = $null
        tree        = $null
        expanded    = @()
        scrolled    = @()
        inputs      = @()
        rehomed     = $false
    }

    Write-Timeline -Kind 'screen-begin' -Detail "$($Screen.id)" -Extra @{ combination = $Combo.key; device = $script:dev }
    $entrySettleMs = if ($null -ne $Screen.settleMs) { [int]$Screen.settleMs } else { $SettleMs }
    Wait-FmsFileDoDuration -Milliseconds $entrySettleMs

    if (-not $script:secureAvailable -and $Screen.secure) {
        $row.outcome = 'refused-secure'
        $row.detail = 'the secure-sensitive-screens toggle could not be switched off, so this FLAG_SECURE surface was not photographed'
        Add-Row $row
        return
    }

    # Two reasons to re-home, one recovery for both: the app left the foreground, or consecutive
    # unreachable outcomes say the walk is standing somewhere no declared control can be found.
    $cascade = ($RehomeAfterUnreachable -gt 0 -and $script:consecutiveUnreachable -ge $RehomeAfterUnreachable)
    if (-not (Test-AppInFront) -or $cascade) {
        $wanted = $script:pos.Count
        $restored = Restore-WalkPosition -SettleFor $entrySettleMs
        $script:rehomeCount++
        $script:consecutiveUnreachable = 0
        $row.rehomed = $true
        $row['rehomeRestored'] = "$restored/$wanted"
        if (-not (Test-AppInFront)) {
            $row.outcome = 'manual'
            $row.detail = "the app is not in front and did not come back on relaunch (restored $restored/$wanted)"
            Add-Row $row
            return
        }
    }

    Invoke-NavigateTo -FromId $Screen.from

    $tap = $null
    if ($Screen.resourceId -or $Screen.label) {
        $scrolls = if ($null -ne $Screen.maxScrolls) { [int]$Screen.maxScrolls } else { $MaxScrolls }
        $tap = Invoke-ReachRecord -Record $Screen -Cap $scrolls
    }

    if ($tap -and $tap.Exit -ne 0) {
        if ($Screen.optional -or $Screen.stateDependent) {
            $row.outcome = 'skipped'
            $row.detail = 'its control is not on screen in this run, and the entry declares that legitimate'
            Add-Row $row
            return
        }
        $foreign = Get-ForeignWindowPackage
        if ($foreign) {
            $row.outcome = 'manual'
            $row.detail = "a foreign window is on top ($foreign); the control was not found because the app is behind it"
            Add-Row $row
            return
        }
        $row.outcome = 'unreachable'
        $row.detail = "the control was never found, so the screen was never opened or judged: $($tap.Output)"
        # A popup-reached entry may leave its popup open; close it so the next entry is not judged
        # against a menu. The app-in-front guard above self-corrects the case where there was no
        # popup to close and this BACK left the app instead.
        if ($Screen.via) {
            Invoke-AdbVerb -Arguments @('key', '-Key', 'BACK') | Out-Null
            Wait-FmsFileDoDuration -Milliseconds $SettleMs
        }
        Add-Row $row
        $script:consecutiveUnreachable = $script:consecutiveUnreachable + 1
        return
    }

    Push-Level $Screen
    $script:consecutiveUnreachable = 0

    # Settle, then read, then read once more: the screen is still animating when the tap returns,
    # and a tree read mid-transition describes the screen being left.
    $settleMs = if ($null -ne $Screen.settleMs) { [int]$Screen.settleMs } else { $SettleMs }
    $dump = $null
    $haystack = $null
    $markers = Get-MarkerTexts -Record $Screen
    $present = $false
    $readAttempts = if ($Lean) { 1 } else { 2 }
    for ($attempt = 1; $attempt -le $readAttempts; $attempt++) {
        Wait-FmsFileDoDuration -Milliseconds $settleMs
        $dump = Read-UiDump
        if (-not $dump) { continue }
        $haystack = Get-Haystack $dump
        foreach ($mk in $markers) {
            if (Test-HaystackHasToken $haystack $mk) { $present = $true; break }
        }
        if ($present) { break }
    }

    # Hunt for the marker the way the tap hunts for its control: a marker chosen to belong to the
    # destination can sit below the fold, and judging by the visible slice is how a present screen
    # reads as failed.
    if (-not $Lean -and -not $present -and $dump -and $Screen.scrollPass -ne $false) {
        $found = $false
        for ($pass = 0; $pass -lt 2 -and -not $found; $pass++) {
            for ($i = 0; $i -lt $MaxScrolls -and -not $found; $i++) {
                if ($pass -eq 0) { Invoke-ScrollDown } else { Invoke-ScrollUp }
                Wait-FmsFileDoDuration -Milliseconds $settleMs
                $huntDump = Read-UiDump
                if (-not $huntDump) { continue }
                $dump = $huntDump
                $haystack = Get-Haystack $dump
                foreach ($mk in $markers) { if (Test-HaystackHasToken $haystack $mk) { $present = $true; break } }
                if ($present) { $found = $true }
            }
        }
    }

    if (-not $dump) {
        $row.detail = 'the UI tree could not be read on any attempt'
        Add-Row $row
        # The screen OPENED (the tap answered), so the declared climb-out is still owed even though
        # nothing could be judged on it - skipping it would leave the next entry one level off.
        $backAfter = if ($null -ne $Screen.backAfter) { [int]$Screen.backAfter } else { 1 }
        if ($backAfter -gt 0) { Pop-RealLevels -Count $backAfter }
        return
    }

    if ($present) {
        $row.outcome = 'observed'
    }
    elseif ($Screen.stateDependent) {
        $row.detail = "expected '$($markers[0])' absent, and the entry is state-dependent - a human must judge it"
    }
    else {
        $row.outcome = 'failed'
        $row.detail = "the screen opened but expected '$($markers[0])' is not on it"
    }

    # The frame name carries the screen id as well as the combination: without it every screen in a
    # combination writes the same file and only the last one survives, which is also the link the
    # compressed corpus joins an observation back to (strategic 11 criterion 4).
    $frameName = "${Key}__$($Screen.id)"
    $row.tree = Save-Tree -DumpFile $dump.file -Name $frameName
    $shot = Save-Shot -Name $frameName
    if ($shot) {
        $row.shot = $shot.file
        if ($shot.secure) {
            $row.outcome = 'manual'
            $row.detail = 'the frame came back under FLAG_SECURE; the tree pulled beside it is the evidence'
            if ($shot.treeFile) { $row.tree = $shot.treeFile }
        }
        elseif ($shot.rotationMismatch -and $Screen.ownsOrientation) {
            # Declared in the catalog: the surface ignores a forced rotation by design, so the
            # portrait frame is the correct behaviour and not a display that failed to hold.
            $row.outcome = 'skipped'
            $row.detail = "the surface owns its orientation: $($Screen.ownsOrientation)"
        }
        elseif ($shot.rotationMismatch) {
            # Scored, not silently kept: a frame whose pixels contradict the orientation in its own
            # name would be read by the review as evidence about a layout it never photographed.
            $row.outcome = 'manual'
            $row.detail = 'the frame does not carry the orientation its combination declares - the display did not hold the rotation'
        }
    }
    elseif (-not $row.detail) {
        $row.detail = 'the screenshot could not be captured'
    }

    # Read on past the first screenful: one frame per further page, then back to the top so the
    # expand nodes below are hunted from a known position.
    if (-not $NoUserActions -and $Screen.scrollPass -ne $false -and -not ($shot -and $shot.secure)) {
        $row.scrolled = @(Invoke-ScrollPass -Screen $Screen -Key $Key -BaseShotFile $row.shot)
    }

    # The declared expand nodes, each captured on its own and collapsed again.
    $expandNo = 0
    $expandResults = [System.Collections.Generic.List[object]]::new()
    foreach ($exp in @($Screen.expand)) {
        if (-not $exp) { continue }
        $expandNo++
        $expRow = [ordered]@{ id = $exp.resourceId; outcome = 'manual'; detail = $null; shot = $null; tree = $null }
        $isSectionNode = ([string]$exp.resourceId -match '^header')
        if ($isSectionNode) {
            $openReason = Set-SectionState -HeaderId ([string]$exp.resourceId) -ContainerId ([string]$exp.containerId) -Open $true
            $expTap = if ($openReason) { [pscustomobject]@{ Exit = 8; Output = $openReason } } else { [pscustomobject]@{ Exit = 0; Output = 'section opened' } }
            if (-not $openReason) { $null = Find-OnScreenOrHunt -ResourceId ([string]$exp.resourceId) }
        }
        else { $expTap = Invoke-ReachControl -Record $exp -Cap $MaxScrolls }
        if ($expTap.Exit -ne 0) {
            if ($exp.stateDependent -or $exp.optional) { $expRow.outcome = 'skipped'; $expRow.detail = 'not present in this build/state' }
            else { $expRow.outcome = 'unreachable'; $expRow.detail = $expTap.Output }
            $expandResults.Add([pscustomobject]$expRow)
            continue
        }
        Wait-FmsFileDoDuration -Milliseconds $settleMs
        $expDump = Read-UiDump
        $expPresent = $false
        $expMarkers = Get-MarkerTexts -Record $exp
        if ($expDump) {
            $eh = Get-Haystack $expDump
            foreach ($mk in $expMarkers) { if (Test-HaystackHasToken $eh $mk) { $expPresent = $true; break } }
        }
        $expName = "${Key}__$($Screen.id)__x$('{0:d2}' -f $expandNo)"
        if ($expDump) { $expRow.tree = Save-Tree -DumpFile $expDump.file -Name $expName }
        if (-not $expDump) { $expRow.outcome = 'manual'; $expRow.detail = 'the tree could not be read after expanding' }
        elseif ($expPresent) { $expRow.outcome = 'observed' }
        elseif ($exp.stateDependent -or $exp.optional) { $expRow.outcome = 'skipped'; $expRow.detail = "expanded state not reached - expected '$($expMarkers[0])' absent" }
        else { $expRow.outcome = 'failed'; $expRow.detail = "expanded but expected '$($expMarkers[0])' is not on it" }
        $expShot = Save-Shot -Name $expName
        if ($expShot) {
            $expRow.shot = $expShot.file
            # A secure frame is black by design; it overrides an otherwise clean verdict because the
            # IMAGE is not evidence - the tree pulled beside it is.
            if ($expShot.secure) {
                $expRow.outcome = 'manual'
                $expRow.detail = 'captured under FLAG_SECURE; the tree beside the black frame is the evidence'
                if ($expShot.treeFile) { $expRow.tree = $expShot.treeFile }
            }
        }
        $expandResults.Add([pscustomobject]$expRow)
        # Collapse, so the next expand node is judged against the screen it was declared on.
        if ($isSectionNode) {
            $null = Set-SectionState -HeaderId ([string]$exp.resourceId) -ContainerId ([string]$exp.containerId) -Open $false
        }
        elseif ($exp.closeWith -eq 'back') {
            # An opened picker or dialog is not a toggle: tapping its opener again does nothing, BACK closes it.
            $null = Invoke-AdbVerb -Arguments @('key', '-Key', 'BACK')
            Wait-FmsFileDoDuration -Milliseconds $settleMs
        }
        else {
            $null = Invoke-AdbVerb -Arguments @('tap-id', '-ResourceId', [string]$exp.resourceId, '-Exact')
            Wait-FmsFileDoDuration -Milliseconds $settleMs
        }
    }
    $row.expanded = @($expandResults)

    # What a user types and picks on this screen, one declared step at a time.
    if (-not $NoUserActions -and $Screen.inputs) {
        $inputNo = 0
        $inputResults = [System.Collections.Generic.List[object]]::new()
        foreach ($inp in @($Screen.inputs)) {
            if (-not $inp) { continue }
            $inputNo++
            $inputResults.Add((Invoke-InputStep -Input $inp -Key $Key -ScreenId ([string]$Screen.id) -Number $inputNo))
        }
        $row.inputs = @($inputResults)
    }

    Add-Row $row

    # A section opened as a screen is closed again: left open, every later section on the page sits
    # one section lower, and the hunt for it runs out of scrolls on a 640 dp screen.
    if (Test-SectionRecord $Screen) {
        $null = Set-SectionState -HeaderId ([string]$Screen.resourceId) -ContainerId ([string]$Screen.containerId) -Open $false
    }

    # Climb out by the declared count, popping one real level per BACK.
    $backAfter = if ($null -ne $Screen.backAfter) { [int]$Screen.backAfter } else { 1 }
    if ($backAfter -gt 0) { Pop-RealLevels -Count $backAfter }
    if ($Screen.enableToggle) {
        $null = Invoke-SetToggleRow -RowId ([string]$Screen.enableToggle) -Want $false
    }
}

# --- run -----------------------------------------------------------------------------------------

$runStarted = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')

# Two walks on one device share the remote tree path, so each deletes the other's dump between dump and
# pull and both read "the pull produced no file" (emulator-5560, 2026-09-24: an orphaned walk from a
# dead session ran under a fresh one for twenty minutes and every symptom pointed at the device).
# The parent is excluded: under -Detach it is this same walk, waiting for it.
$shells = @(Get-FmsFileDoProcesses -Name 'pwsh.exe' -Details)
$parentPid = @($shells | Where-Object ProcessId -EQ $PID | ForEach-Object ParentProcessId)
$otherWalks = @($shells |
    Where-Object { $_.ProcessId -ne $PID -and $_.ProcessId -notin $parentPid -and $_.CommandLine -match 'ui-sweep-walk\.ps1' })
if ($otherWalks.Count -gt 0) {
    Stop-Run 2 ("another ui-sweep-walk is already running (PID $(@($otherWalks.ProcessId) -join ', ')) - two walks " +
        "on one bench corrupt each other's tree reads; wait for it to exit")
}

foreach ($p in $profileValues) {
    $profileId = if ($p -is [string]) { $p } else { [string]$p.id }
    $serial = $deviceForProfile[$profileId]
    $script:dev = $serial

    try {
        $null = Invoke-AdbVerb -Arguments @('state-begin')
        $loc = Invoke-Shell "cmd locale get-app-locales $pkg"
        # The answer is a sentence - "Locales for <pkg> for user 0 are [ru]" - and only the bracketed
        # list is a locale; storing the sentence made teardown send it back verbatim as the locale
        # (emulator-5570, 2026-10-08). An empty list is "no per-app locale"; $null is "never read".
        $script:localeOriginal[$serial] = if ($loc.Exit -eq 0 -and $loc.Output -match '\[([^\]]*)\]') { $Matches[1].Trim() } else { $null }

        if ($SkipSetup) {
            # The app keeps the settings setup flips, so a device that has been through setup once is
            # already in the state the walk needs; the secure-screens toggle in particular stays off.
            $script:dev = $serial
            Read-ScreenSize
            Invoke-AdbVerb -Arguments @('launch') | Out-Null
            $null = Wait-ForMainScreen
        }
        elseif (-not $Only) {
            $firstLanguage = @($combinations | Where-Object { $_.profile -eq $profileId })[0].language
            $setupReason = Invoke-Setup -Serial $serial -Language $firstLanguage
            if ($setupReason -and $Lean) {
                # A collecting walk takes what the app shows in the state it is in: a setup step that
                # did not stick costs the screens behind it, not the whole run, and the timeline says which.
                Write-Note "setup: $setupReason - continuing, lean mode collects what is reachable" -Color Yellow
                Write-Timeline -Kind 'setup-failed' -Detail $setupReason -Extra @{ device = $serial }
                $script:dev = $serial
                $null = Wait-ForMainScreen
            }
            elseif ($setupReason) { Stop-Run 2 "setup failed on ${profileId}: $setupReason" }
        }

        foreach ($combo in $combinations | Where-Object { $_.profile -eq $profileId }) {
            $script:dev = $serial
            $script:lang = $combo.language
            if ($script:lang -is [string]) { $script:lang = @{ id = $script:lang; resFolder = 'values'; appLocale = $script:lang } }
            $script:pos = [System.Collections.Generic.List[object]]::new()
            $script:consecutiveUnreachable = 0
            $key = $combo.key

            $stateReason = Invoke-CombinationState -Combo $combo -Serial $serial
            if ($stateReason) {
                # The refusal is its own outcome for the whole combination: every screen gets a row,
                # and not one frame is captured under a label that was never confirmed.
                foreach ($s in $walkScreens) {
                    Add-Row ([ordered]@{
                        combination = $key; screen = $s.id; name = $s.name
                        outcome = 'refused-state'; detail = $stateReason
                        shot = $null; tree = $null; expanded = @(); rehomed = $false
                    })
                }
                if (-not $Json) { Write-Note "walk: combination $key -> refused-state ($stateReason)" -Color Yellow }
                continue
            }

            Invoke-AdbVerb -Arguments @('stop') | Out-Null
            Wait-FmsFileDoDuration -Milliseconds $SettleMs
            Invoke-AdbVerb -Arguments @('launch') | Out-Null
            if (-not (Wait-ForMainScreen)) {
                foreach ($s in $walkScreens) {
                    Add-Row ([ordered]@{
                        combination = $key; screen = $s.id; name = $s.name
                        outcome = 'refused-state'; detail = 'the app never reached its start screen after the combination launch'
                        shot = $null; tree = $null; expanded = @(); rehomed = $false
                    })
                }
                if (-not $Json) { Write-Note "walk: combination $key -> refused-state (no start screen)" -Color Yellow }
                continue
            }

            foreach ($s in $walkScreens) {
                Invoke-WalkScreen -Screen $s -Combo $combo -Key $key
            }

            # Whatever the declared `backAfter` chain left open, the next combination starts from a
            # force-stop anyway - but the journal is written per run, so leave the device tidy.
            Pop-UntilMain
            if (-not $Json) {
                $soFar = @($script:rows | Where-Object { $_.combination -eq $key })
                $observed = @($soFar | Where-Object { $_.outcome -eq 'observed' }).Count
                Write-Note "walk: combination $key done - $observed/$($walkScreens.Count) observed" -Color Cyan
            }
        }
    }
    finally {
        $script:dev = $serial
        # Put back what the run changed, including on an aborted run: the secure protection, the
        # theme (research 01's residual - a sticky accent would greet the next human tester), the
        # per-app locale, the rotation, and the device state journal.
        if (-not $SkipSetup) { Invoke-Teardown -Serial $serial }
        $null = Set-ThemeBroadcast -Theme 'AUTO'
        if ($script:localeOriginal.ContainsKey($serial)) {
            $original = $script:localeOriginal[$serial]
            if ($original) {
                $null = Invoke-Shell "cmd locale set-app-locales $pkg --locales $original"
            }
            elseif ($null -ne $original) {
                # Without --locales the command sets the empty list: back to following the system.
                $null = Invoke-Shell "cmd locale set-app-locales $pkg"
            }
        }
        $null = Invoke-Shell 'settings put system accelerometer_rotation 1'
        $null = Invoke-AdbVerb -Arguments @('state-check')
    }
}

# --- journal and verdict (step 04.6) -------------------------------------------------------------

$expectedRows = $walkScreens.Count * $combinations.Count
$rowCount = $script:rows.Count

$counts = [ordered]@{
    observed       = @($script:rows | Where-Object { $_.outcome -eq 'observed' }).Count
    failed         = @($script:rows | Where-Object { $_.outcome -eq 'failed' }).Count
    unreachable    = @($script:rows | Where-Object { $_.outcome -eq 'unreachable' }).Count
    manual         = @($script:rows | Where-Object { $_.outcome -eq 'manual' }).Count
    skipped        = @($script:rows | Where-Object { $_.outcome -eq 'skipped' }).Count
    refusedState   = @($script:rows | Where-Object { $_.outcome -eq 'refused-state' }).Count
    refusedSecure  = @($script:rows | Where-Object { $_.outcome -eq 'refused-secure' }).Count
    rehomes        = $script:rehomeCount
}
$result.counts = $counts

$journal = [ordered]@{
    ticket       = 'S2380'
    started      = $runStarted
    finished     = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
    matrix       = (Split-Path -Leaf $Matrix)
    subset       = $Subset
    only         = $Only
    devices      = $result.devices
    combinations = $result.combinations
    screens      = $walkScreens.Count
    expectedRows = $expectedRows
    rowCount     = $rowCount
    counts       = $counts
    rows         = $script:rows
}
$journalPath = Join-Path $outPath 'sweep-journal.json'
$journal | ConvertTo-Json -Depth 8 | Set-FmsFileDoContent -LiteralPath $journalPath -Encoding UTF8

if ($rowCount -ne $expectedRows) {
    Stop-Run 2 "the row-count identity failed: $rowCount rows for $($walkScreens.Count) screens x $($combinations.Count) combinations = $expectedRows; journal: $journalPath"
}

$verdict = if ($counts.failed -gt 0) { 1 }
           elseif (($counts.unreachable + $counts.manual + $counts.refusedState + $counts.refusedSecure) -gt 0) { 2 }
           else { 0 }

$result.exitCode = $verdict
$result.ok = ($verdict -eq 0)
$result['journal'] = $journalPath

if ($Json) { [pscustomobject]$result | ConvertTo-Json -Depth 8 -Compress }
else {
    Write-Note ("ui-sweep-walk: observed $($counts.observed), failed $($counts.failed), unreachable $($counts.unreachable), manual $($counts.manual), skipped $($counts.skipped), refusedState $($counts.refusedState), refusedSecure $($counts.refusedSecure), rehomes $script:rehomeCount; rows $rowCount/$expectedRows; journal $journalPath") -Color Cyan
}
exit $verdict
