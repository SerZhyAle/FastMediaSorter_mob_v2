#requires -Version 7.0
<#
.SYNOPSIS
    S4249 contract suite for scripts/release/assert-sweep-verdicts.ps1 - the release-point read of
    the phone and watch sweep verdicts. S4498 cases pin what "current" means for a verdict.

.DESCRIPTION
    Hermetic: a Git tag, fixture verdicts, fingerprint records and a groups file in a scratch tree under
    the system temp directory, passed through -RepoRoot. File times are set explicitly, so staleness
    is decided by the fixture and not by the clock. Pins strategic S4249 section 11.7: a verdict
    missing a blocking branch is never a pass.

    S4498: a verdict is stale when a group it JUDGED (verdictGroups: phone-src, wear-src) changed
    after the file was written, read from the group's `since` stamp. S4904: a stale PASSED verdict
    is accepted (exit 0, printed STALE-ACCEPTED) - a campaign never walks a device twice - while a
    failed or blocked one still exits 1 whether stale or not.
    A passing verdict older than the release tag exits 1 even if its fingerprint is older still.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/run-script-suites.ps1 -ChangedFiles "scripts/release/assert-sweep-verdicts.ps1"

.NOTES
    Exit codes:
      0 - every case passed.
      1 - at least one case failed.
#>
$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Set-FmsFileDoFileTime { param([Alias('LiteralPath')][string]$Path,[datetime]$Time,[switch]$Utc,[switch]$Force) if ($Utc) { (Get-Item -LiteralPath $Path -Force).LastWriteTimeUtc = $Time } else { (Get-Item -LiteralPath $Path -Force).LastWriteTime = $Time } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$repoRoot = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
$script = Join-Path $repoRoot 'scripts/release/assert-sweep-verdicts.ps1'
if (-not (Test-FmsFileDoPath -LiteralPath $script)) {
    Write-Host "FAIL | not found: $script" -ForegroundColor Red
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

$root = Join-Path ([System.IO.Path]::GetTempPath()) ('s4249-verdicts-' + [guid]::NewGuid().ToString('N'))
New-FmsFileDoItem -ItemType Directory -Path (Join-Path $root 'temp') -Force | Out-Null
New-FmsFileDoItem -ItemType Directory -Path (Join-Path $root 'scripts\quality') -Force | Out-Null
$groupsPath = Join-Path $root 'scripts\quality\release-scope-fingerprint.groups.json'

function Write-Groups {
    param([bool]$WithVerdictGroups = $true)
    $body = [ordered]@{ groups = [ordered]@{ 'phone-src' = @('app_v2/src'); 'wear-src' = @('wear/src'); docs = @('docs') } }
    if ($WithVerdictGroups) { $body['verdictGroups'] = [ordered]@{ phone = @('phone-src'); wear = @('wear-src') } }
    Set-FmsFileDoContent -LiteralPath $groupsPath -Encoding utf8NoBOM -Value ($body | ConvertTo-Json -Depth 5)
}

# One record per scope. $Since maps a group to its `since` stamp; a group left out of the map gets
# the record's own recordedAt, and -NoSince writes the pre-S4498 shape with no `since` at all.
function Write-Records {
    param([datetime]$At = $recordedAt, [hashtable]$Since = @{}, [switch]$NoSince, [string[]]$DropGroup = @())
    $layout = @{ 'RELEASE-FREEZE-FINGERPRINTS.json' = @('phone-src', 'wear-src', 'docs'); 'RELEASE-FREEZE-FINGERPRINTS-WEAR.json' = @('wear-src', 'docs') }
    foreach ($name in $layout.Keys) {
        $groups = [ordered]@{}
        foreach ($group in $layout[$name]) {
            if ($DropGroup -contains $group) { continue }
            $entry = [ordered]@{ hash = 'AAAA0000AAAA0000'; files = 3 }
            if (-not $NoSince) {
                $entry['since'] = if ($Since.ContainsKey($group)) { ([datetime]$Since[$group]).ToString('s') } else { $At.ToString('s') }
            }
            $groups[$group] = $entry
        }
        Set-FmsFileDoContent -LiteralPath (Join-Path $root "temp\$name") -Encoding utf8NoBOM `
            -Value ([ordered]@{ schema = 1; recordedAt = $At.ToString('s'); groups = $groups } | ConvertTo-Json -Depth 6)
    }
}

function New-Verdict {
    param([string]$Name, [bool]$Pass = $true, [bool]$Blocked = $false, [datetime]$Written = $recordedAt.AddMinutes(30))
    $path = Join-Path $root $Name
    Set-FmsFileDoContent -LiteralPath $path -Encoding utf8NoBOM -Value (@{ pass = $Pass; blocked = $Blocked; breakdown = @{} } | ConvertTo-Json)
    Set-FmsFileDoFileTime -LiteralPath $path -Time ($Written)
    return $path
}

function Invoke-Check {
    param([string[]]$CheckArgs)
    $null = & pwsh -NoProfile -NonInteractive -File $script @CheckArgs -RepoRoot $root 2>&1
    return $LASTEXITCODE
}

try {
    & git init -q $root
    if ($LASTEXITCODE -ne 0) { throw 'Could not initialize the release fixture.' }
    & git -C $root -c user.name=Fixture -c user.email=fixture@example.invalid -c commit.gpgsign=false `
        commit -q --allow-empty -m 'Previous release'
    if ($LASTEXITCODE -ne 0) { throw 'Could not commit the release fixture.' }
    $commitTime = & git -C $root log -1 --format=%ct
    if ($LASTEXITCODE -ne 0) { throw 'Could not read the fixture commit timestamp.' }
    $releaseAt = [datetimeoffset]::FromUnixTimeSeconds([long]$commitTime).LocalDateTime
    $recordedAt = $releaseAt.AddMinutes(10)

    Write-Groups
    Write-Records
    $phone = New-Verdict -Name 'phone.json'
    $small = New-Verdict -Name 'small.json'
    $large = New-Verdict -Name 'large.json'

    Assert-Equal -Label 'a missing release tag exits 2' -Expected 2 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-WearVerdicts', "$small,$large"))
    & git -C $root -c tag.gpgsign=false tag release/v1.0.0
    if ($LASTEXITCODE -ne 0) { throw 'Could not tag the release fixture.' }

    Assert-Equal -Label 'both pass exits 0' -Expected 0 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-WearVerdicts', "$small,$large"))

    $oldWear = New-Verdict -Name 'old-wear.json' -Written $releaseAt.AddMinutes(-1)
    Write-Records -At $releaseAt.AddMinutes(-2)
    Assert-Equal -Label 'a previous-release watch verdict newer than its fingerprint exits 1' -Expected 1 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-WearVerdicts', "$small,$oldWear"))
    Write-Records

    $wearFail = New-Verdict -Name 'wear-fail.json' -Pass $false
    Assert-Equal -Label 'a failed watch verdict exits 1' -Expected 1 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-WearVerdicts', "$small,$wearFail"))

    $wearBlocked = New-Verdict -Name 'wear-blocked.json' -Pass $false -Blocked $true
    Assert-Equal -Label 'a blocked verdict exits 1' -Expected 1 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-WearVerdicts', "$small,$wearBlocked"))

    $phoneStale = New-Verdict -Name 'phone-stale.json' -Written $recordedAt.AddMinutes(-5)
    Assert-Equal -Label 'S4904 a passed verdict older than the judged group is accepted, exit 0' -Expected 0 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phoneStale, '-WearVerdicts', "$small,$large"))
    $phoneStaleFail = New-Verdict -Name 'phone-stale-fail.json' -Pass $false -Written $recordedAt.AddMinutes(-5)
    Assert-Equal -Label 'S4904 a failed verdict that is also stale still exits 1' -Expected 1 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phoneStaleFail, '-WearVerdicts', "$small,$large"))

    Assert-Equal -Label 'a missing watch verdict exits 2' -Expected 2 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-WearVerdicts', "$small,$(Join-Path $root 'absent.json')"))

    Assert-Equal -Label '-NoWear with a reason and a passing phone verdict exits 0' -Expected 0 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-NoWear', '-NoWearReason', 'phone-only hotfix'))

    Assert-Equal -Label '-NoWear without a reason is refused' -Expected 2 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-NoWear'))

    Assert-Equal -Label 'no watch verdict and no -NoWear is refused' -Expected 2 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone))

    # S4498: the re-record the procedure orders after a moved compare is newer than every verdict.
    # Only docs moved, so recordedAt and docs.since are new and both judged groups kept their stamp.
    $later = $recordedAt.AddHours(2)
    Write-Records -At $later -Since @{ docs = $later; 'phone-src' = $recordedAt; 'wear-src' = $recordedAt }
    Assert-Equal -Label 'S4498 a re-record that moved only a non-judged group leaves both verdicts current' -Expected 0 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-WearVerdicts', "$small,$large"))

    Write-Records -At $later -Since @{ 'wear-src' = $later; 'phone-src' = $recordedAt }
    Assert-Equal -Label 'S4904 a moved wear-src leaves the passed watch verdicts accepted' -Expected 0 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-WearVerdicts', "$small,$large"))
    Assert-Equal -Label 'S4498 a moved wear-src leaves the phone verdict current' -Expected 0 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-NoWear', '-NoWearReason', 'phone-only check'))

    Write-Records -At $later -Since @{ 'phone-src' = $later; 'wear-src' = $recordedAt }
    Assert-Equal -Label 'S4904 a moved phone-src leaves the passed phone verdict accepted' -Expected 0 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-NoWear', '-NoWearReason', 'phone-only check'))
    $fresh = New-Verdict -Name 'phone-fresh.json' -Written $later.AddMinutes(5)
    Assert-Equal -Label 'S4498 a verdict rewritten after the move is current again' -Expected 0 `
        -Actual (Invoke-Check @('-PhoneVerdict', $fresh, '-NoWear', '-NoWearReason', 'phone-only check'))
    Assert-Equal -Label 'S4498 a moved phone-src leaves the watch verdicts current' -Expected 0 `
        -Actual (Invoke-Check @('-PhoneVerdict', $fresh, '-WearVerdicts', "$small,$large"))

    Write-Records -At $later -NoSince
    Assert-Equal -Label 'S4904 a record with no since falls back to recordedAt; an older passed verdict is accepted' -Expected 0 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-WearVerdicts', "$small,$large"))

    Write-Records -At $later -DropGroup @('wear-src')
    Assert-Equal -Label 'S4498 a record that does not carry a judged group exits 2' -Expected 2 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-WearVerdicts', "$small,$large"))

    Write-Records
    Write-Groups -WithVerdictGroups $false
    Assert-Equal -Label 'S4498 a groups file with no verdictGroups exits 2' -Expected 2 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-WearVerdicts', "$small,$large"))

    Write-Groups
    Remove-FmsFileDoItem -Path (Join-Path $root 'temp\RELEASE-FREEZE-FINGERPRINTS-WEAR.json') -Permanent
    Assert-Equal -Label 'a scope with no fingerprint record exits 2' -Expected 2 `
        -Actual (Invoke-Check @('-PhoneVerdict', $phone, '-WearVerdicts', "$small,$large"))
}
finally {
    Remove-FmsFileDoItem -Path $root -Permanent -IgnoreErrors
}

Write-Host ""
Write-Host "assert-sweep-verdicts.tests: $(if ($script:failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:passed + $script:failed) skipped=0)"
if ($script:failed -gt 0) { exit 1 }
exit 0
