#requires -Version 7.0
<#
.SYNOPSIS
    S1595: run the REAL detekt over just the changed files, outside gradle.

.DESCRIPTION
    The expensive gate (assert-detekt.ps1) analyses whole modules through gradle and costs ~87 s
    per run. detekt's CLI accepts an explicit --input list, so the same analyser, the same
    config and the same baseline can judge only the files a change actually touched - measured at
    1.3-2.5 s.

    This exists because the alternative was tried and failed. detekt-preflight.ps1 reimplements
    three rules lexically; measured over the transcript corpus it fires on 35.7% of attributable
    gate failures and fully covers 13.9%, and a lexical reproduction of the size rules is not
    possible at all - the classes detekt flags and the classes it does not overlap by a 240-line
    band under every line metric tried (S1595 research 01 and 04). Approximating the analyser does
    not converge; running it does.

    NOT a replacement for the gate. This runs without type resolution on a narrowed input, so the
    gate stays the project-wide verdict. What this buys is that a finding in YOUR file is named
    seconds after you make it, not after a gradle round-trip.

    Deliberately does NOT take temp/BUILD.LOCK: no gradle process is involved, and a cheap step
    that queues on the build lock inherits exactly the wait it exists to avoid.

    Report path: temp/detekt-scoped/<module>.xml, never <module>/build/reports/detekt/detekt.xml.
    assert-detekt.ps1 narrows a project-wide failure against the latter and judges its staleness by
    mtime, so a second writer there would make an unrelated gate blame the wrong ticket. Each pass
    below parses that report immediately, so the -Fix mode's three passes may share the one path.

    The detekt version is read from build.gradle.kts at run time rather than hardcoded, so this
    tracks the build's own pin instead of drifting away from it.

.PARAMETER ChangedFiles
    Repo-relative or absolute paths. Pass ONE comma-joined argument: `pwsh -File` binds a
    [string[]] parameter to its first element only, which is why every consumer in this repo
    comma-splits (S1184).

.PARAMETER Fix
    Housekeeping mode. See the "Fix mode" note below: it judges first, corrects only files that
    carry a finding, and restores any file the correction made worse.

.PARAMETER ReportDir
    Directory for the per-module XML report, repo-relative or absolute. Default temp/detekt-scoped.
    A caller running beside other sessions passes a private one.

.PARAMETER Json
    Emit the findings as JSON instead of human-readable lines.

.NOTES
    Exit codes:
      0 - the analyser ran and found nothing new in the named files (or there were none to check).
      1 - the analyser ran and found at least one new finding; each is printed. Never returned in
          -Fix mode: formatting is housekeeping, not a verdict, so a fix run always exits 0 and
          leaves the FAIL to the preflight that runs after it.
      2 - COULD NOT VERIFY. java missing, classpath incomplete, config or baseline absent, a named
          file absent, or the analyser produced no readable report. Never reported as 0: "could
          not check" and "checked and found nothing" are different facts, and collapsing them
          certifies unchecked work.

    Fix mode (S2116). The housekeeping pass may only touch a file whose verdict it improves.
    Before this, -Fix ran ktlint auto-correct over every named file unconditionally and never
    judged what it left on disk, so it created findings the very next step then refused and the
    closure could not converge - measured 2026-08-27 on S2104, 74 findings over 54 files that a
    judge run had called clean seconds earlier, three runs running, and reproduced in isolation on
    one file (PASS with 0 findings, then FAIL with 4 after -Fix). Two properties made those
    findings unfixable by the formatter that made them: wrapping a baselined single-line call
    changes the declaration text the baseline id is addressed by, and the wrap leaves a bare
    string literal longer than the limit, which no further formatting can shorten.

    So -Fix is three passes: judge the whole set, hand the corrector ONLY the files that carry a
    finding, then re-judge those and restore, byte for byte, any file that came back with a finding
    it did not have before. A clean set therefore costs exactly one analyser pass and leaves every
    file untouched.

    "A finding it did not have before" (S5228) is matched one for one on the rule and the text of
    the finding's line with all whitespace removed. A count comparison is not enough: on S5228 the
    corrector traded two ArgumentListWrapping findings for a LargeClass and a MaxLineLength, and the
    equal count kept the file. A file the corrector rewrote and nothing re-judged (the second
    judging pass could not run) is restored as well.

    -VerdictPath receives JSON: status 'clean' (nothing found, nothing corrected) or 'corrected',
    plus 'rewritten', the repo-relative paths whose bytes this run left changed.
#>
[CmdletBinding()]
param(
    [string[]] $ChangedFiles,
    [string]   $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path,
    [string]   $ConfigPath,
    [string]   $CacheRoot = $(if ($env:GRADLE_USER_HOME) { Join-Path $env:GRADLE_USER_HOME 'caches/modules-2/files-2.1' } else { Join-Path $env:USERPROFILE '.gradle/caches/modules-2/files-2.1' }),
    # S1949-follow-up: rewrite what the formatting ruleset can fix by itself instead of reporting it.
    # Import order, a blank line before a brace, a missing trailing newline - findings that cost a
    # full closure round-trip to report and one keystroke to fix. With -Fix this script corrects them
    # in place and always exits 0: formatting is never a verdict, it is housekeeping done before one.
    [switch]   $Fix,
    # -Fix only: where to record the outcome. status 'clean' lets the caller skip the separate
    # preflight, which re-runs this same analyser over these same files; 'rewritten' names the
    # sources left changed on disk, so the caller cannot report that nothing was written.
    [string]   $VerdictPath,
    # S4190: where the per-module XML report goes. A caller that runs beside other sessions (the
    # PostToolUse hook observe-kt-edit-detekt.ps1) passes a private directory, because two runs
    # sharing temp/detekt-scoped/<module>.xml would read each other's findings.
    [string]   $ReportDir,
    [switch]   $Json
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoLines { param([string]$Path,[string[]]$Lines,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllLines($Path,[string[]]@($Lines),$Encoding) } else { [IO.File]::WriteAllLines($Path,[string[]]@($Lines)) } }; function Write-FmsFileDoBytes { param([string]$Path,[byte[]]$Bytes) [IO.File]::WriteAllBytes($Path,$Bytes) }; function Read-FmsFileDoLines { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllLines($Path,$Encoding) } else { [IO.File]::ReadAllLines($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

function Exit-CannotVerify([string] $Message) {
    Write-Error "detekt-scoped: COULD NOT VERIFY - $Message" -ErrorAction Continue
    exit 2
}

# The analyser reports a lowercased, forward-slashed path; the changed set carries native ones.
# One normaliser for both sides, so a finding can be attributed back to the file it came from.
function ConvertTo-FindingKey([string] $Path) {
    return (($Path -replace '\\', '/').ToLower())
}

function Group-FindingCountByFile([object[]] $Findings) {
    $counts = @{}
    foreach ($f in @($Findings)) {
        if (-not $counts.ContainsKey($f.File)) { $counts[$f.File] = 0 }
        $counts[$f.File]++
    }
    return $counts
}

# What makes a finding "the same one" across a correction (S5228): its rule and the text of its line
# with all whitespace removed. Line numbers move whenever the corrector adds or drops a line, and
# spacing and indentation are what it is for, so neither can be part of the identity; the rule id
# alone would let one over-long line stand in for another. Reads the file as it is on disk now, so
# call it while the content the findings were reported against is still there.
function Get-FindingIdentity([object[]] $Findings, [string] $Path) {
    $key = ConvertTo-FindingKey $Path
    $own = @($Findings | Where-Object { $null -ne $_ -and $_.File -eq $key })
    if ($own.Count -eq 0) { return }
    $lines = @(Read-FmsFileDoLines ($Path))
    foreach ($f in $own) {
        $index = [int]$f.Line - 1
        $text = if ($index -ge 0 -and $index -lt $lines.Length) { $lines[$index] -replace '\s', '' } else { '' }
        [pscustomobject]@{ RuleId = $f.RuleId; Value = "$($f.RuleId)|$text" }
    }
}

# The identities of $After that no identity of $Before accounts for, matched one for one.
function Select-IntroducedFinding([object[]] $Before, [object[]] $After) {
    $unmatched = [System.Collections.Generic.Dictionary[string, int]]::new([System.StringComparer]::Ordinal)
    foreach ($b in @($Before | Where-Object { $null -ne $_ })) {
        $count = 0
        [void]$unmatched.TryGetValue($b.Value, [ref]$count)
        $unmatched[$b.Value] = $count + 1
    }
    foreach ($a in @($After | Where-Object { $null -ne $_ })) {
        $count = 0
        if ($unmatched.TryGetValue($a.Value, [ref]$count) -and $count -gt 0) {
            $unmatched[$a.Value] = $count - 1
            continue
        }
        $a
    }
}

function Test-FileHoldsBytes([string] $Path, [byte[]] $Bytes) {
    return [System.Linq.Enumerable]::SequenceEqual([byte[]](Get-FmsFileDoBytes $Path), $Bytes)
}

function Write-FixVerdict([string] $Status, [int] $FindingCount, [string[]] $Rewritten) {
    if (-not $VerdictPath) { return }
    try {
        (Write-FmsFileDoText ($VerdictPath) ((@{
                    status    = $Status
                    files     = $fileCount
                    findings  = $FindingCount
                    rewritten = @($Rewritten)
                } | ConvertTo-Json -Compress)))
    }
    catch {
        # Housekeeping must never turn into a failure. An unrecorded verdict costs the caller the
        # preflight it would otherwise skip; the rewritten files are still named in the output.
        Write-Host "detekt-scoped: the fix verdict could not be written to $VerdictPath - $($_.Exception.Message)"
    }
}

if (-not $ConfigPath) { $ConfigPath = Join-Path $RepoRoot 'config/detekt/detekt.yml' }
if (-not (Test-FmsFileDoPath -LiteralPath $ConfigPath)) { Exit-CannotVerify "detekt config not found at $ConfigPath." }

# --- changed set ------------------------------------------------------------
$expanded = @()
foreach ($entry in ($ChangedFiles | Where-Object { $_ })) {
    $expanded += ($entry -split ',') | ForEach-Object { $_.Trim() }
}

# module -> list of absolute .kt paths. A wear file judged against the app_v2 baseline would report
# the whole of wear's known debt as new, so the grouping is load-bearing, not tidiness.
$byModule = [ordered]@{}
foreach ($f in ($expanded | Where-Object { $_ })) {
    $p = if ([System.IO.Path]::IsPathRooted($f)) { $f } else { Join-Path $RepoRoot $f }
    if (-not (Test-FmsFileDoPath -LiteralPath $p)) {
        Exit-CannotVerify "file not found: $f - refusing to report a clean run over a file it could not read."
    }
    if ([System.IO.Path]::GetExtension($p) -ne '.kt') { continue }
    $abs = (Resolve-Path -LiteralPath $p).Path
    $rel = ($abs.Substring($RepoRoot.Length).TrimStart('\', '/')) -replace '\\', '/'
    $module = ($rel -split '/')[0]
    if ($module -notin @('app_v2', 'wear')) { continue }
    if (-not $byModule.Contains($module)) { $byModule[$module] = [System.Collections.Generic.List[string]]::new() }
    $byModule[$module].Add($abs)
}

if ($byModule.Count -eq 0) {
    Write-Host 'detekt-scoped: no analysable .kt file in the changed set - nothing to check.'
    exit 0
}

# --- analyser classpath -----------------------------------------------------
# S2112: assembly lives in lib/detekt-classpath.ps1 so the prune tool cannot build a different one.
. (Join-Path $PSScriptRoot 'lib/detekt-classpath.ps1')
# Relative to this script, not to -RepoRoot: the parser is part of the tooling, while -RepoRoot
# names the tree under analysis, and the two are different directories under test.
. (Join-Path $PSScriptRoot 'lib/detekt-report.ps1')

$cli = Initialize-DetektCli -RepoRoot $RepoRoot -CacheRoot $CacheRoot
if (-not $cli.Ok) { Exit-CannotVerify $cli.Reason }

$detektVersion = $cli.DetektVersion
$plugin = @($cli.PluginJar)
$cpCachePath = $cli.MemoPath
# Script scope: the memo of which cached Kotlin version actually works is learned on the first pass
# and must survive into the second and third, or -Fix pays the fallback search three times.
$script:KotlinOrder = @($cli.KotlinCandidates)
$script:PreferredKotlin = if ($script:KotlinOrder.Count -gt 0) { $script:KotlinOrder[0] } else { $null }

$reportDir = if ($ReportDir) {
    if ([System.IO.Path]::IsPathRooted($ReportDir)) { $ReportDir } else { Join-Path $RepoRoot $ReportDir }
} else { Join-Path $RepoRoot 'temp/detekt-scoped' }
if (-not (Test-FmsFileDoPath $reportDir)) { New-FmsFileDoItem -ItemType Directory -Path $reportDir -Force | Out-Null }

<#
.SYNOPSIS
    One analyser pass over a module -> files map. Returns the parsed findings.
#>
function Invoke-DetektPass {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)]
        [System.Collections.IDictionary] $Files,

        [switch] $AutoCorrect
    )

    $reports = [ordered]@{}
    Push-Location $RepoRoot
    try {
        foreach ($module in @($Files.Keys)) {
            $inputs = @($Files[$module])
            if ($inputs.Count -eq 0) { continue }

            $baseline = Join-Path $RepoRoot "config/detekt/baseline-$module.xml"
            if (-not (Test-FmsFileDoPath -LiteralPath $baseline)) { Exit-CannotVerify "baseline for $module not found at $baseline." }
            $report = Join-Path $reportDir "$module.xml"
            if (Test-FmsFileDoPath -LiteralPath $report) { Remove-FmsFileDoItem -Path $report -Permanent }

            $argv = @(
                '--input', ($inputs -join ',')
                '--config', $ConfigPath
                '--build-upon-default-config'
                '--plugins', $plugin[0]
                '--baseline', $baseline
                '--report', "xml:$report"
            )
            if ($AutoCorrect) {
                # detekt only auto-corrects rules that declare themselves correctable, which in this
                # configuration is the ktlint formatting ruleset and nothing else. No semantic rule is
                # rewritten, so a fix run cannot change what the code does.
                #
                # The main config pins formatting.autoCorrect to false so the GATE can never rewrite what
                # it is judging; --auto-correct alone is therefore silently inert. The overlay flips that
                # single flag and is merged after the main config, so every threshold and exclusion still
                # comes from detekt.yml.
                $argv += '--auto-correct'
                $overlay = Join-Path $RepoRoot 'config/detekt/format-autocorrect.yml'
                if (Test-FmsFileDoPath -LiteralPath $overlay) {
                    $configIndex = [array]::IndexOf($argv, '--config')
                    $argv[$configIndex + 1] = "$ConfigPath,$overlay"
                }
            }

            # Keep the analyser's own output. Exit 2 is only actionable if it says what went wrong -
            # a wrong Kotlin version shows up as a stack trace inside detekt's rule-set wiring and
            # nowhere else, so a swallowed message makes "cannot verify" undiagnosable.
            $lastOutput = @()
            foreach ($kotlinVersion in @($script:KotlinOrder)) {
                $jars = Build-DetektClasspath -CacheRoot $cli.CacheRoot -DetektVersion $detektVersion -KotlinVersion $kotlinVersion
                if (-not ($jars | Where-Object { $_ -match 'detekt-cli' })) {
                    Exit-CannotVerify "detekt-cli $detektVersion is not in the dependency cache (looked under $CacheRoot)."
                }
                # A java @argfile, not a command line: the classpath plus a release-wide --input list
                # overran the 32 767-character Windows ceiling ("The filename or extension is too long")
                # over ~300 changed Kotlin files. Forward slashes keep the quoted lines free of the
                # backslash escapes the argfile syntax applies inside quotes.
                $argLines = @('-cp', ($jars -join ';'), 'io.gitlab.arturbosch.detekt.cli.Main') + @($argv) |
                    ForEach-Object { '"' + ([string]$_).Replace('\', '/') + '"' }
                $argFile = Join-Path $reportDir "$module.java-args.txt"
                (Write-FmsFileDoLines ($argFile) ([string[]]$argLines))
                $lastOutput = @(& java "@$argFile" 2>&1 |
                        Where-Object { $_ -notmatch '^SLF4J:' })
                if (Test-FmsFileDoPath -LiteralPath $report) {
                    if ($kotlinVersion -ne $script:PreferredKotlin) {
                        $script:PreferredKotlin = $kotlinVersion
                        Save-DetektClasspathMemo -MemoPath $cpCachePath -DetektVersion $detektVersion -KotlinVersion $kotlinVersion
                        $script:KotlinOrder = @($kotlinVersion) + @($script:KotlinOrder | Where-Object { $_ -ne $kotlinVersion })
                    }
                    break
                }
            }
            if (-not (Test-FmsFileDoPath -LiteralPath $report)) {
                $tail = (@($lastOutput) | Select-Object -Last 6) -join "`n  "
                Exit-CannotVerify ("the analyser wrote no report for $module under any cached Kotlin version " +
                    "($($script:KotlinOrder -join ', ')). Its output was:`n  $tail")
            }
            $reports[$module] = $report
        }
    }
    finally { Pop-Location }

    $parsed = Get-DetektFindingsFromReports -Reports $reports
    if (-not $parsed.Ok) {
        Exit-CannotVerify "the analyser produced no readable report ($($parsed.Reason)). Refusing to report clean without reading one."
    }
    # Unary comma: a bare `return @()` emits nothing at all, so the caller gets $null and its very
    # next `@($result)` becomes a one-element array holding $null - which under StrictMode throws on
    # the first property access. The wrap makes "no findings" survive as an empty array.
    return , @($parsed.Findings)
}

function Write-Findings([object[]] $Findings) {
    if ($Json) {
        @($Findings) | ConvertTo-Json -Depth 4
        return
    }
    # S1600: prefixed with this script's own tag so a caller's line filter keeps the findings, not
    # just the verdict. An unprefixed indented line is dropped by every `Select-String` pattern the
    # callers actually write, which turns a named finding back into an unattributable failure.
    foreach ($f in @($Findings | Where-Object { $null -ne $_ })) {
        Write-Host ("detekt-scoped:   {0}:{1}:{2} - {3} - {4}" -f $f.File, $f.Line, $f.Column, $f.RuleId, $f.Message) -ForegroundColor Yellow
    }
}

$scope = (@($byModule.Keys) -join ' + ')
$fileCount = @($byModule.Values | ForEach-Object { $_ }).Count
$sw = [System.Diagnostics.Stopwatch]::StartNew()

# --- judge mode -------------------------------------------------------------
if (-not $Fix) {
    $findings = Invoke-DetektPass -Files $byModule
    $sw.Stop()
    Write-Findings $findings
    if ($findings.Count -eq 0) {
        Write-Host ("detekt-scoped: PASS [{0}] - {1} file(s), no new finding under the full configured rule set ({2:N1}s)." -f `
                $scope, $fileCount, $sw.Elapsed.TotalSeconds) -ForegroundColor Green
        exit 0
    }
    $byRule = ($findings | Group-Object RuleId | ForEach-Object { "$($_.Name) $($_.Count)" }) -join ', '
    Write-Error ("detekt-scoped: FAIL [{0}] - {1} new finding(s) in {2} changed file(s) - {3}. Fix the lines above." -f `
            $scope, $findings.Count, $fileCount, $byRule) -ErrorAction Continue
    exit 1
}

# --- fix mode: judge, correct only what is broken, undo what got worse ------
$before = Invoke-DetektPass -Files $byModule
$beforeByFile = Group-FindingCountByFile $before

# A finding whose path does not match any file of the set cannot be attributed, and an
# unattributable finding must not be read as "some other file is clean". Fall back to treating the
# whole set as one unit: correct all of it, and keep that only if no finding is left.
$keyed = @{}
foreach ($module in @($byModule.Keys)) {
    foreach ($abs in @($byModule[$module])) { $keyed[(ConvertTo-FindingKey $abs)] = $abs }
}
$attributed = $true
foreach ($f in @($before)) { if (-not $keyed.ContainsKey($f.File)) { $attributed = $false } }

$targets = [ordered]@{}
foreach ($module in @($byModule.Keys)) {
    foreach ($abs in @($byModule[$module])) {
        if ($attributed -and -not $beforeByFile.ContainsKey((ConvertTo-FindingKey $abs))) { continue }
        if (-not $targets.Contains($module)) { $targets[$module] = [System.Collections.Generic.List[string]]::new() }
        $targets[$module].Add($abs)
    }
}

if ($targets.Count -eq 0) {
    $sw.Stop()
    # The judging pass above ran the full configured rule set over the whole set and found nothing,
    # and nothing was rewritten, so a second analyser run over the same files has nothing to find.
    Write-FixVerdict -Status 'clean' -FindingCount 0 -Rewritten @()
    Write-Host ("detekt-scoped: FIXED [{0}] - {1} file(s) judged clean, nothing to correct - source untouched ({2:N1}s)." -f `
            $scope, $fileCount, $sw.Elapsed.TotalSeconds) -ForegroundColor Green
    exit 0
}

$targetCount = @($targets.Values | ForEach-Object { $_ }).Count
$snapshots = [ordered]@{}
$beforeIdentity = @{}
foreach ($module in @($targets.Keys)) {
    foreach ($abs in @($targets[$module])) {
        $snapshots[$abs] = (Get-FmsFileDoBytes $abs)
        $beforeIdentity[$abs] = @(Get-FindingIdentity $before $abs)
    }
}

$rejudged = $false
try {
    Invoke-DetektPass -Files $targets -AutoCorrect | Out-Null
    $after = Invoke-DetektPass -Files $targets
    $rejudged = $true
}
finally {
    # A correction nobody could re-judge is not kept (S5228). A pass that cannot verify ends the
    # process from inside, and a finally block still runs on that exit.
    if (-not $rejudged) {
        foreach ($abs in @($snapshots.Keys)) {
            if (Test-FileHoldsBytes $abs $snapshots[$abs]) { continue }
            (Write-FmsFileDoBytes ($abs) ($snapshots[$abs]))
            Write-Host "detekt-scoped: restored $(Split-Path -Leaf $abs) - the correction could not be re-judged." -ForegroundColor Yellow
        }
    }
}

foreach ($f in @($after)) { if (-not $keyed.ContainsKey($f.File)) { $attributed = $false } }

$reverted = [System.Collections.Generic.List[string]]::new()
$revertRules = [System.Collections.Generic.List[string]]::new()
if ($attributed) {
    foreach ($abs in @($snapshots.Keys)) {
        $introduced = @(Select-IntroducedFinding $beforeIdentity[$abs] @(Get-FindingIdentity $after $abs))
        if ($introduced.Count -eq 0) { continue }
        (Write-FmsFileDoBytes ($abs) ($snapshots[$abs]))
        $reverted.Add((Split-Path -Leaf $abs))
        foreach ($r in ($introduced | ForEach-Object { $_.RuleId } | Sort-Object -Unique)) {
            if (-not $revertRules.Contains($r)) { $revertRules.Add($r) }
        }
    }
}
elseif (@($after).Count -gt 0) {
    # Nothing here can be matched to a file, so nothing can be shown to have been there before:
    # only a correction that leaves the set with no finding at all is kept.
    foreach ($abs in @($snapshots.Keys)) {
        (Write-FmsFileDoBytes ($abs) ($snapshots[$abs]))
        $reverted.Add((Split-Path -Leaf $abs))
    }
    foreach ($r in (@($after) | ForEach-Object { $_.RuleId } | Sort-Object -Unique)) {
        if (-not $revertRules.Contains($r)) { $revertRules.Add($r) }
    }
}

$rewritten = @(foreach ($abs in @($snapshots.Keys)) {
        if (-not (Test-FileHoldsBytes $abs $snapshots[$abs])) {
            ($abs.Substring($RepoRoot.Length).TrimStart('\', '/')) -replace '\\', '/'
        }
    })
Write-FixVerdict -Status 'corrected' -FindingCount @($before).Count -Rewritten $rewritten

$sw.Stop()
Write-Findings $before

$byRule = ((@($before) | Group-Object RuleId | ForEach-Object { "$($_.Name) $($_.Count)" }) -join ', ')

# Housekeeping never renders a verdict. Whatever the formatting ruleset could rewrite is already
# rewritten on disk; whatever it could not is left for the preflight that runs straight after,
# which is the step that owns the FAIL. Returning 1 here would abort a closure over a finding
# this run may have just fixed.
if ($reverted.Count -gt 0) {
    # -f binds tighter than +, so the two literals are joined first or the first keeps raw {0}..{3}.
    Write-Host (("detekt-scoped: FIXED [{0}] - {1} of {2} file(s) offered to the corrector; {3} restored because the correction " +
        "added findings it cannot fix ({4}) - {5}; {6} finding(s) judged before correction - {7} ({8:N1}s).") -f `
            $scope, $targetCount, $fileCount, $reverted.Count, ($revertRules -join ', '), ($reverted -join ', '), `
            @($before).Count, $byRule, $sw.Elapsed.TotalSeconds) -ForegroundColor Yellow
}
else {
    Write-Host ("detekt-scoped: FIXED [{0}] - {1} of {2} file(s) corrected, none made worse; {3} finding(s) judged before correction - {4} ({5:N1}s)." -f `
            $scope, $targetCount, $fileCount, @($before).Count, $byRule, $sw.Elapsed.TotalSeconds) -ForegroundColor Yellow
}
exit 0
