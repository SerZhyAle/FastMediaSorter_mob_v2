#requires -Version 7.0
<#
.SYNOPSIS
    The nightly readiness pass: bring the tree to the release green between releases (FMSAND-5698).

.DESCRIPTION
    The release 52 sweep spent its content half on repair work that had piled up since the last
    release: unit tests that no longer compiled, 636 untranslated strings found 40 minutes in, and the
    script suites of the whole release diff run inside the closure. The owner chose (2026-12-17) a
    nightly scheduled pass with auto-fix, as an owner-named exception to CLAUDE.md Rule 37: it fixes
    what is mechanical and files a Draft ticket for what is not, so the next release starts green.

    Steps, in order, each a child process with its log under temp/readiness/<stamp>/:
      compile      scripts/builders/check-unattended-compile.ps1 - main and unit-test Kotlin, both modules.
      settings     scripts/quality/reindex-settings.ps1 - exit 2 is a fix the pass made (index regenerated).
      content      scripts/quality/assert-prerelease-content-gates.ps1.
      translate    only when content left a non-empty temp/S1627/<module>/new_lexemes_en.txt: one headless
                   agent run translates and imports them (locale-bulk-import.ps1), then content runs again.
      scope        scripts/quality/assert-release-scope-gates.ps1 - the release-scope gates, including the
                   release-tier closure, whose per-file pass cache the next sweep reuses.
      suites       scripts/quality/run-script-suites.ps1 over every file changed since the last v* tag -
                   the coverage the release-tier closure no longer carries.
    A step that ends red files one Draft through scripts/utils/capture-draft.ps1 (deduplicated, appended
    to the open ticket on a repeat). Every child runs with FMS_TIER=Release.

    Coordination: the pass does nothing while a phone or wear release freeze is held or another pass
    is alive. Each writer takes its own domain lock - check-standard-fast.ps1 the build domain,
    reindex-settings.ps1 its code domain, the translation agent the code lock CLAUDE.md Rule 23 asks of
    it - so the pass never edits under another session.

    The report is temp/readiness/<stamp>/report.json (each step's command, exit and elapsed ms, and the
    Drafts filed), copied to temp/readiness/last.json.

.PARAMETER DryRun
    Print the plan and run nothing.

.PARAMETER SkipTranslate
    Report untranslated lexemes as a finding instead of starting the translation agent.

.PARAMETER Workers
    Parallel workers for the script suites (default 4).

.PARAMETER TranslateCommand
    The agent CLI for the translation run (default: runner.command in .sza-profile.json, else claude).

.PARAMETER TranslateModel
    Model for the translation run (default: runner.complexityModels.medium in .sza-profile.json, else sonnet).

.PARAMETER TranslatePermissionMode
    Permission mode for the translation run (default bypassPermissions - nobody answers a prompt at night).

.PARAMETER RepoRoot
    Repository root override, for the hermetic suite.

.EXAMPLE
    pwsh -NoProfile -File scripts/release/run-readiness-pass.ps1 -DryRun

.EXAMPLE
    pwsh -NoProfile -File scripts/release/run-readiness-pass.ps1

.NOTES
    Exit codes:
      0  every step green, or green after the pass's own fix; -DryRun printed the plan.
      1  a step left a finding; a Draft ticket names each.
      2  a step could not run to a verdict, and no step found a defect.
      3  skipped - a release freeze is held or another readiness pass is alive.
#>
[CmdletBinding()]
param(
    [switch]$DryRun,
    [switch]$SkipTranslate,
    [ValidateRange(1, 16)]
    [int]$Workers = 4,
    [string]$TranslateCommand,
    [string]$TranslateModel,
    [string]$TranslatePermissionMode = 'bypassPermissions',
    [string]$RepoRoot
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoLines { param([string]$Path,[string[]]$Lines,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllLines($Path,[string[]]@($Lines),$Encoding) } else { [IO.File]::WriteAllLines($Path,[string[]]@($Lines)) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$root = if ($RepoRoot) { (Resolve-Path -LiteralPath $RepoRoot).Path } else { (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path }
$pwshExe = (Get-Process -Id $PID).Path
$readinessDir = Join-Path $root 'temp/readiness'
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$runDir = Join-Path $readinessDir $stamp
$startedAt = [datetime]::UtcNow
$steps = [System.Collections.Generic.List[object]]::new()
$drafts = [System.Collections.Generic.List[object]]::new()
$modules = @('app_v2', 'wear')

$profilePath = Join-Path $root '.sza-profile.json'
$runnerProfile = $null
if (Test-FmsFileDoPath -LiteralPath $profilePath) {
    try { $runnerProfile = (Get-FmsFileDoContent -LiteralPath $profilePath -Raw | ConvertFrom-Json).runner } catch { $runnerProfile = $null }
}
if (-not $TranslateCommand) {
    $TranslateCommand = if ($runnerProfile -and $runnerProfile.PSObject.Properties.Name -contains 'command' -and $runnerProfile.command) { [string]$runnerProfile.command } else { 'claude' }
}
if (-not $TranslateModel) {
    $TranslateModel = 'sonnet'
    if ($runnerProfile -and $runnerProfile.PSObject.Properties.Name -contains 'complexityModels' -and
        $runnerProfile.complexityModels.PSObject.Properties.Name -contains 'medium') {
        $TranslateModel = [string]$runnerProfile.complexityModels.medium
    }
}

$plan = @(
    'compile   scripts/builders/check-unattended-compile.ps1'
    'settings  scripts/quality/reindex-settings.ps1'
    'content   scripts/quality/assert-prerelease-content-gates.ps1'
    "translate $TranslateCommand -p <translate prompt> --model $TranslateModel (only for a non-empty new_lexemes_en.txt), then content again"
    'scope     scripts/quality/assert-release-scope-gates.ps1'
    "suites    scripts/quality/run-script-suites.ps1 -ChangedFiles <release diff> -Workers $Workers"
)

if ($DryRun) {
    Write-Host 'run-readiness-pass: -DryRun - the plan, nothing runs:'
    $plan | ForEach-Object { Write-Host "  $_" }
    exit 0
}

function Save-ReadinessReport([string]$Status, [int]$ExitCode, [string]$Note = '') {
    $report = [ordered]@{
        startedAtUtc  = $startedAt.ToString('o')
        finishedAtUtc = [datetime]::UtcNow.ToString('o')
        elapsedMs     = [long]([datetime]::UtcNow - $startedAt).TotalMilliseconds
        status        = $Status
        exitCode      = $ExitCode
        note          = $Note
        steps         = @($steps)
        drafts        = @($drafts)
    }
    (New-FmsFileDoItem -ItemType Directory -Force -Path ($runDir)) | Out-Null
    $json = $report | ConvertTo-Json -Depth 5
    (Write-FmsFileDoText ((Join-Path $runDir 'report.json')) ($json) ([System.Text.UTF8Encoding]::new($false)))
    (Write-FmsFileDoText ((Join-Path $readinessDir 'last.json')) ($json) ([System.Text.UTF8Encoding]::new($false)))
}

function Exit-Readiness([string]$Status, [int]$ExitCode, [string]$Note = '') {
    Save-ReadinessReport -Status $Status -ExitCode $ExitCode -Note $Note
    $suffix = if ($Note) { " - $Note" } else { '' }
    Write-Host "run-readiness-pass: $($Status.ToUpperInvariant()) (exit $ExitCode$suffix); report temp/readiness/$stamp/report.json"
    exit $ExitCode
}

(New-FmsFileDoItem -ItemType Directory -Force -Path ($readinessDir)) | Out-Null

foreach ($scope in @('phone', 'wear')) {
    $freezeScript = Join-Path $root 'scripts/utils/release-freeze.ps1'
    $raw = & $pwshExe -NoProfile -File $freezeScript -Verb Status -Scope $scope -Json 2>$null
    $state = $null
    try { $state = ($raw | Out-String) | ConvertFrom-Json } catch { $state = $null }
    if ($null -eq $state) { Exit-Readiness -Status 'could-not-verify' -ExitCode 2 -Note "release-freeze.ps1 -Scope $scope gave no readable status" }
    if ([bool]$state.held) { Exit-Readiness -Status 'skipped' -ExitCode 3 -Note "a $scope release freeze is held by $($state.ownerName)" }
}

# Held for the whole run and released by the OS when the process ends, however it ends.
$passLock = $null
try {
    $passLock = [System.IO.File]::Open((Join-Path $readinessDir 'pass.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
}
catch [System.IO.IOException] {
    Exit-Readiness -Status 'skipped' -ExitCode 3 -Note 'another readiness pass is alive'
}

$env:FMS_TIER = 'Release'
(New-FmsFileDoItem -ItemType Directory -Force -Path ($runDir)) | Out-Null

function Invoke-ReadinessStep([string]$Name, [string]$Script, [string[]]$Arguments = @(), [string]$LogName = $Name) {
    $log = Join-Path $runDir "$LogName.log"
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    & $pwshExe -NoProfile -File (Join-Path $root $Script) @Arguments *> $log
    $code = [int]$LASTEXITCODE
    $sw.Stop()
    $record = [ordered]@{
        step      = $LogName
        command   = (@("pwsh -NoProfile -File $Script") + $Arguments) -join ' '
        exitCode  = $code
        elapsedMs = [long]$sw.ElapsedMilliseconds
        log       = "temp/readiness/$stamp/$LogName.log"
    }
    $steps.Add($record)
    Write-Host ("run-readiness-pass: {0,-10} exit {1} ({2:N0} s)" -f $LogName, $code, $sw.Elapsed.TotalSeconds)
    return $record
}

function Add-ReadinessDraft([string]$Slug, [string]$Title, [object]$Record, [string]$Remedy) {
    $tail = @()
    $logFull = Join-Path $root $Record.log
    if (Test-FmsFileDoPath -LiteralPath $logFull) { $tail = @(Get-FmsFileDoContent -LiteralPath $logFull -Tail 40) }
    $text = @(
        "The nightly readiness pass ($stamp) found: $Title."
        ''
        "Command: $($Record.command)"
        "Exit: $($Record.exitCode)"
        "Log: $($Record.log)"
        ''
        "Remedy: $Remedy"
        ''
        'Last log lines:'
        ''
        '```text'
    ) + $tail + @('```')
    $textFile = Join-Path $runDir "draft-$Slug.md"
    (Write-FmsFileDoLines ($textFile) ([string[]]$text) ([System.Text.UTF8Encoding]::new($false)))
    $out = & $pwshExe -NoProfile -File (Join-Path $root 'scripts/utils/capture-draft.ps1') -Slug $Slug -TextFile $textFile `
        -DedupQuery ($Slug -replace '-', ' ') -AppendToOpen -AllowClosedDuplicate -Verify 'build - a release-tier command must pass' `
        -Complexity 'medium - repair named by the failing command' 2>&1 | Out-String
    $code = [int]$LASTEXITCODE
    $id = [regex]::Match($out, '(FMSAND|S)-?\d{4}').Value
    $drafts.Add([ordered]@{ slug = $Slug; exitCode = $code; ticket = $id })
    Write-Host "run-readiness-pass: draft $Slug -> exit $code $id"
}

$finding = $false
$unverified = $false
function Register-Outcome([object]$Record, [int[]]$PassCodes, [string]$Slug, [string]$Title, [string]$Remedy) {
    if ($PassCodes -contains [int]$Record.exitCode) { return }
    if ([int]$Record.exitCode -eq 2) {
        $script:unverified = $true
        return
    }
    $script:finding = $true
    Add-ReadinessDraft -Slug $Slug -Title $Title -Record $Record -Remedy $Remedy
}

$compile = Invoke-ReadinessStep -Name 'compile' -Script 'scripts/builders/check-unattended-compile.ps1'
Register-Outcome $compile @(0) 'nightly-readiness-compile-break' 'main or unit-test Kotlin does not compile' `
    'fix the compile errors in the log; check with pwsh -NoProfile -File scripts/builders/check-unattended-compile.ps1'

# reindex-settings.ps1: 0 fresh, 2 regenerated by this pass, 3 an inconsistency regeneration cannot fix, 1 infrastructure.
$settings = Invoke-ReadinessStep -Name 'settings' -Script 'scripts/quality/reindex-settings.ps1'
if ([int]$settings.exitCode -eq 1) { $unverified = $true }
else {
    Register-Outcome $settings @(0, 2) 'nightly-readiness-settings-index' 'the settings index has an inconsistency regeneration cannot fix' `
        'see /spec-prerelease step 0.7 exit code 3: append the layout, annotate the key or sync the HOW_TO path'
}

$content = Invoke-ReadinessStep -Name 'content' -Script 'scripts/quality/assert-prerelease-content-gates.ps1'
if ([int]$content.exitCode -eq 1) {
    $pending = @($modules | Where-Object {
            $lex = Join-Path $root "temp/S1627/$_/new_lexemes_en.txt"
            (Test-FmsFileDoPath -LiteralPath $lex) -and @(Get-FmsFileDoContent -LiteralPath $lex | Where-Object { $_.Trim() }).Count -gt 0
        })
    if ($pending.Count -gt 0 -and -not $SkipTranslate) {
        $files = ($pending | ForEach-Object { "temp/S1627/$_/new_lexemes_en.txt (module $_)" }) -join '; '
        $prompt = "Nightly readiness pass, unattended. Translate the new lexemes and import them, exactly as " +
            "/spec-prerelease step 0.8 describes for exit code 1: $files. For each file, translate every line into " +
            "each machine-translated interface locale, writing all_texts_<tag>.txt in the format the header of " +
            "scripts/utils/locale-bulk-import.ps1 describes (same line count and order, placeholders unchanged), " +
            "then run pwsh -NoProfile -File scripts/utils/locale-bulk-import.ps1 -TextPath <file> (add -Module wear " +
            "for the wear file). Take the code lock first (CLAUDE.md Rule 23) and release it at the end. Touch no " +
            "other file, open no ticket, and end with one line naming the locales imported."
        $log = Join-Path $runDir 'translate.log'
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        $translateExit = 2
        try {
            & $TranslateCommand -p $prompt --permission-mode $TranslatePermissionMode --model $TranslateModel *> $log
            $translateExit = [int]$LASTEXITCODE
        }
        catch {
            Add-FmsFileDoText -Path $log -Value "run-readiness-pass: could not start $TranslateCommand - $($_.Exception.Message)"
        }
        $sw.Stop()
        $translate = [ordered]@{
            step = 'translate'; command = "$TranslateCommand -p <translate prompt> --model $TranslateModel"
            exitCode = $translateExit; elapsedMs = [long]$sw.ElapsedMilliseconds; log = "temp/readiness/$stamp/translate.log"
        }
        $steps.Add($translate)
        Write-Host ("run-readiness-pass: {0,-10} exit {1} ({2:N0} s)" -f 'translate', $translateExit, $sw.Elapsed.TotalSeconds)
        $content = Invoke-ReadinessStep -Name 'content' -Script 'scripts/quality/assert-prerelease-content-gates.ps1' -LogName 'content-after-translate'
    }
}
Register-Outcome $content @(0) 'nightly-readiness-content-gates' 'a pre-release content gate is red (untranslated lexemes, orphan merged resource or mirrored strings)' `
    'read the per-gate lines in the log and branch as /spec-prerelease steps 0.8 and 0.9 say'

$scopeRun = Invoke-ReadinessStep -Name 'scope' -Script 'scripts/quality/assert-release-scope-gates.ps1'
Register-Outcome $scopeRun @(0) 'nightly-readiness-release-scope-gates' 'a release-scope gate is red' `
    'each failing gate printed its remediation in the log; re-run pwsh -NoProfile -File scripts/quality/assert-release-scope-gates.ps1'

# The release diff, as assert-release-tier-closure.ps1 computes it; chunked because the list can pass
# the Windows command-line ceiling.
$diff = @()
Push-Location $root
try {
    $tag = (& git tag --list 'v*' --sort=-creatordate 2>$null | Select-Object -First 1)
    if ($tag) {
        $diff = @(@(& git diff --name-only "$tag..HEAD" 2>$null) + @(& git diff --name-only HEAD 2>$null) |
                ForEach-Object { ("$_".Trim() -replace '\\', '/') } |
                Where-Object { $_ -and (Test-FmsFileDoPath -LiteralPath (Join-Path $root $_) -PathType Leaf) } | Sort-Object -Unique)
    }
}
finally { Pop-Location }
if ($diff.Count -eq 0) {
    $steps.Add([ordered]@{ step = 'suites'; command = 'run-script-suites.ps1'; exitCode = 0; elapsedMs = 0; log = ''; note = 'no release diff' })
}
else {
    $chunks = [System.Collections.Generic.List[string]]::new()
    $current = ''
    foreach ($path in $diff) {
        if ($current.Length -gt 0 -and ($current.Length + $path.Length + 1) -gt 24000) { $chunks.Add($current); $current = '' }
        $current = if ($current) { "$current,$path" } else { $path }
    }
    if ($current) { $chunks.Add($current) }
    for ($c = 0; $c -lt $chunks.Count; $c++) {
        $suites = Invoke-ReadinessStep -Name 'suites' -Script 'scripts/quality/run-script-suites.ps1' `
            -Arguments @('-ChangedFiles', $chunks[$c], '-Workers', "$Workers") -LogName "suites-$($c + 1)"
        Register-Outcome $suites @(0) 'nightly-readiness-script-suites' 'a script suite guarding a script changed since the last release fails' `
            'the log names each failing suite; re-run it with pwsh -NoProfile -File scripts/quality/run-script-suites.ps1 -ChangedFiles <script>'
    }
}

$passLock.Dispose()
if ($finding) { Exit-Readiness -Status 'findings' -ExitCode 1 -Note "$($drafts.Count) draft(s) filed" }
if ($unverified) { Exit-Readiness -Status 'could-not-verify' -ExitCode 2 -Note 'a step could not run to a verdict' }
Exit-Readiness -Status 'green' -ExitCode 0
