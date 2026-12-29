# check-device-profile-presets.Tests.ps1 (S1216) - regression tests for the preset coverage gate.
#
# Proves the four rules the gate exists for, each in isolation:
#   - a registered non-presettable field absorbs a missing CSV row (no false "forgotten" report);
#   - a registered field that nevertheless carries a value is an error;
#   - a CSV row with neither an applier branch nor a registry entry is an error;
#   - a cell outside its Settings-screen range is an error.
#
# S1538 added the soft 'reviewed' category and its three rules, covered by cases 6-9 below:
#   - a reviewed entry naming an unknown field is an error;
#   - a reviewed entry without a reason is an error;
#   - a field claimed by both registries at once is an error;
#   - a well-formed reviewed entry keeps the gate at exit 0.
#
# S1538 also added rule 9 - every field carries a decision - covered by cases 10-12.
#
# The gate resolves its inputs from `Split-Path $PSScriptRoot -Parent`, so each case copies the
# real script into a throwaway repo-shaped sandbox and feeds it four tiny fixtures. Nothing tracked
# is read or written; the sandbox lives under temp/S1216/ and is removed at the end.
# Exit 0 = all cases pass, 1 = at least one failed.

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..')).Path
$sut = Join-Path $repoRoot 'scripts/check_device_profile_presets.ps1'
$sandbox = Join-Path $repoRoot 'temp/S1216/preset-gate-tests'
$pwshExe = (Get-Process -Id $PID).Path

$script:pass = 0
$script:fail = 0

function Assert-Equal {
    param([Parameter(Mandatory)][string]$Name, $Expected, $Actual)
    if ($Expected -eq $Actual) {
        Write-Host ("PASS | {0} | {1}" -f $Name, $Actual)
        $script:pass++
    }
    else {
        Write-Host ("FAIL | {0} | expected: {1} | actual: {2}" -f $Name, $Expected, $Actual)
        $script:fail++
    }
}

function Assert-Match {
    param([Parameter(Mandatory)][string]$Name, [string]$Pattern, [string]$Text)
    if ($Text -match $Pattern) {
        Write-Host ("PASS | {0} | matched /{1}/" -f $Name, $Pattern)
        $script:pass++
    }
    else {
        Write-Host ("FAIL | {0} | no match for /{1}/ in: {2}" -f $Name, $Pattern, ($Text -replace '\s+', ' '))
        $script:fail++
    }
}

# Five fields, two profiles. `charlie` deliberately has no applier branch so a case can hand it a
# CSV row and trip the applier-gap rule without disturbing anything else.
$appSettingsSrc = @'
data class AppSettings(
    val alpha: Boolean = false,
    val bravo: Boolean = false,
    val charlie: Boolean = false,
    val defaultIconSize: Int = 96,
    val secretToken: String = "",
)
'@

$deviceProfileSrc = 'enum class DeviceProfileType { PHONE, TV }'

function New-Sandbox {
    param(
        [string[]]$CsvLines,
        [string[]]$RegistryFields,
        [string[]]$Branches,
        [hashtable[]]$Reviewed,
        # S2574: extra `val name: Type` lines appended to the fixture data class. Default empty, so
        # every case written before this stays on the exact five-field fixture it was tuned against.
        [string[]]$ExtraAppSettingsFields
    )

    if (Test-FmsFileDoPath $sandbox) { Remove-FmsFileDoItem -Path $sandbox -Permanent }
    $kt = Join-Path $sandbox 'app_v2/src/main/java/com/sza/fastmediasorter'
    foreach ($d in @(
            (Join-Path $sandbox 'scripts'),
            (Join-Path $sandbox 'docs/settings'),
            (Join-Path $sandbox 'app_v2/src/main/assets'),
            (Join-Path $kt 'domain/model'), (Join-Path $kt 'data/model'), (Join-Path $kt 'data/preset'))) {
        New-FmsFileDoItem -ItemType Directory -Force $d | Out-Null
    }

    $settingsSrc = $appSettingsSrc
    if ($ExtraAppSettingsFields) {
        $extra = ($ExtraAppSettingsFields | ForEach-Object { "    $_," }) -join "`n"
        $settingsSrc = $appSettingsSrc -replace '\)$', "$extra`n)"
    }
    Set-FmsFileDoContent -LiteralPath (Join-Path $kt 'domain/model/AppSettings.kt') -Value $settingsSrc
    Set-FmsFileDoContent -LiteralPath (Join-Path $kt 'data/model/DeviceProfile.kt') -Value $deviceProfileSrc

    $branchLines = ($Branches | ForEach-Object { "        `"$_`" -> settings.copy($_ = raw.toBool())" }) -join "`n"
    $applierSrc = "fun applyOverride(settings: AppSettings, field: String, raw: String): AppSettings {`n" +
        "    return when (field) {`n$branchLines`n        else -> skip(field, raw, settings)`n    }`n}"
    Set-FmsFileDoContent -LiteralPath (Join-Path $kt 'data/preset/DeviceProfilePresetApplier.kt') -Value $applierSrc

    Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox 'app_v2/src/main/assets/device_profile_presets.csv') -Value $CsvLines

    $entries = $RegistryFields | ForEach-Object { [pscustomobject]@{ field = $_; reason = 'test fixture' } }
    # A reviewed fixture omitting 'reason' is how case 7 reaches the missing-reason rule.
    $reviewedEntries = @()
    foreach ($rv in @($Reviewed)) {
        if ($null -eq $rv) { continue }
        if ($rv.ContainsKey('reason')) { $reviewedEntries += [pscustomobject]@{ field = $rv.field; reason = $rv.reason } }
        else { $reviewedEntries += [pscustomobject]@{ field = $rv.field } }
    }
    $json = [pscustomobject]@{ fields = @($entries); reviewed = @($reviewedEntries) } | ConvertTo-Json -Depth 4
    Set-FmsFileDoContent -LiteralPath (Join-Path $sandbox 'docs/settings/device-profile-nonpresettable.json') -Value $json

    $copied = Join-Path $sandbox 'scripts/check_device_profile_presets.ps1'
    Copy-FmsFileDoItem -Source $sut -Destination $copied -Replace -Permanent
    return $copied
}

function Invoke-Gate {
    param(
        [string[]]$CsvLines,
        [string[]]$RegistryFields,
        [string[]]$Branches,
        [hashtable[]]$Reviewed,
        [string[]]$ExtraAppSettingsFields
    )
    $script = New-Sandbox -CsvLines $CsvLines -RegistryFields $RegistryFields -Branches $Branches `
        -Reviewed $Reviewed -ExtraAppSettingsFields $ExtraAppSettingsFields
    $out = & $pwshExe -NoProfile -File $script 2>&1 | Out-String
    return @{ Exit = $LASTEXITCODE; Out = $out }
}

$baselineCsv = @('"option","phone","tv"', '"alpha","true",""', '"defaultIconSize","96","152"')
$baselineRegistry = @('bravo', 'charlie', 'secretToken')
$baselineBranches = @('alpha', 'bravo', 'defaultIconSize')

# --- Case 1: the registry absorbs fields that have no CSV row --------------------------------
$r = Invoke-Gate -CsvLines $baselineCsv -RegistryFields $baselineRegistry -Branches $baselineBranches
Assert-Equal 'registry absorbs missing rows -> exit 0' 0 $r.Exit

# Same tree with `bravo` unregistered: the field is now genuinely forgotten.
$r = Invoke-Gate -CsvLines $baselineCsv -RegistryFields @('charlie', 'secretToken') -Branches $baselineBranches
Assert-Equal 'unregistered missing row -> exit 1' 1 $r.Exit
Assert-Match 'unregistered missing row names the field' 'MISSING from CSV rows.*bravo' $r.Out

# --- Case 2: a registered field carrying a value is an error ---------------------------------
$r = Invoke-Gate -CsvLines ($baselineCsv + '"bravo","true",""') -RegistryFields $baselineRegistry -Branches $baselineBranches
Assert-Equal 'registered field with a value -> exit 1' 1 $r.Exit
Assert-Match 'registered field with a value is named' 'CARRYING a value.*bravo' $r.Out

# --- Case 3: a CSV row with no applier branch and no registry entry is an error --------------
$r = Invoke-Gate -CsvLines ($baselineCsv + '"charlie","",""') -RegistryFields @('bravo', 'secretToken') -Branches $baselineBranches
Assert-Equal 'row without applier branch -> exit 1' 1 $r.Exit
Assert-Match 'row without applier branch is named' 'no applier branch.*charlie' $r.Out

# --- Case 4: a cell outside its Settings-screen range is an error ----------------------------
$offStep = @('"option","phone","tv"', '"alpha","true",""', '"defaultIconSize","96","100"')
$r = Invoke-Gate -CsvLines $offStep -RegistryFields $baselineRegistry -Branches $baselineBranches
Assert-Equal 'off-step defaultIconSize -> exit 1' 1 $r.Exit
Assert-Match 'off-step defaultIconSize is named' "defaultIconSize/tv='100'" $r.Out

# --- Case 5: the Other column must stay empty ------------------------------------------------
$withOther = @('"option","phone","tv","Other"', '"alpha","true","",""', '"defaultIconSize","96","152","128"')
$r = Invoke-Gate -CsvLines $withOther -RegistryFields $baselineRegistry -Branches $baselineBranches
Assert-Equal 'non-empty Other column -> exit 1' 1 $r.Exit
Assert-Match 'non-empty Other column is named' "'Other' column" $r.Out

# --- Case 6: a reviewed entry naming an unknown field is an error (S1538) --------------------
$r = Invoke-Gate -CsvLines $baselineCsv -RegistryFields $baselineRegistry -Branches $baselineBranches `
    -Reviewed @(@{ field = 'zulu'; reason = 'no such field' })
Assert-Equal 'reviewed names unknown field -> exit 1' 1 $r.Exit
Assert-Match 'reviewed unknown field is named' 'reviewed fields NAMING an unknown AppSettings field.*zulu' $r.Out

# --- Case 7: a reviewed entry without a reason is an error (S1538) ---------------------------
# 'reviewed' promises a decision was made; without the reason nobody can re-judge it later.
$r = Invoke-Gate -CsvLines ($baselineCsv + '"bravo","",""') -RegistryFields @('charlie', 'secretToken') `
    -Branches $baselineBranches -Reviewed @(@{ field = 'bravo' })
Assert-Equal 'reviewed without reason -> exit 1' 1 $r.Exit
Assert-Match 'reviewed without reason is named' 'reviewed fields WITHOUT a reason.*bravo' $r.Out

# --- Case 8: a field in both registries at once is an error (S1538) --------------------------
# The two lists disagree on whether a future value is legal, so one of them has to be wrong.
$r = Invoke-Gate -CsvLines $baselineCsv -RegistryFields $baselineRegistry -Branches $baselineBranches `
    -Reviewed @(@{ field = 'bravo'; reason = 'contradicts the hard entry' })
Assert-Equal 'field in both registries -> exit 1' 1 $r.Exit
Assert-Match 'field in both registries is named' 'BOTH non-presettable and reviewed.*bravo' $r.Out

# --- Case 9: a well-formed reviewed entry keeps the gate green (S1538) -----------------------
# bravo keeps its CSV row and its applier branch; being reviewed only records that no profile
# overrides it today, so a value added here later would be legitimate rather than an error.
$r = Invoke-Gate -CsvLines ($baselineCsv + '"bravo","",""') -RegistryFields @('charlie', 'secretToken') `
    -Branches $baselineBranches -Reviewed @(@{ field = 'bravo'; reason = 'reviewed, no override needed' })
Assert-Equal 'well-formed reviewed entry -> exit 0' 0 $r.Exit

# --- Case 10: a field with a row but no decision anywhere is an error (S1538 rule 9) ---------
# 'bravo' has a CSV row, so rule 1 is satisfied and every pre-S1538 rule stays silent. Every cell
# is empty and neither registry claims it, which is precisely the state rule 9 exists to surface.
$undecidedCsv = $baselineCsv + '"bravo","",""'
$r = Invoke-Gate -CsvLines $undecidedCsv -RegistryFields @('charlie', 'secretToken') `
    -Branches $baselineBranches -Reviewed @()
Assert-Equal 'field with a row but no decision -> exit 1' 1 $r.Exit
Assert-Match 'undecided field is named' 'NO decision.*bravo' $r.Out

# --- Case 11: each of the three decisions clears rule 9 --------------------------------------
# a) a value in one profile column
$r = Invoke-Gate -CsvLines ($baselineCsv + '"bravo","true",""') -RegistryFields @('charlie', 'secretToken') `
    -Branches $baselineBranches -Reviewed @()
Assert-Equal 'decision by value -> exit 0' 0 $r.Exit

# b) a non-presettable entry
$r = Invoke-Gate -CsvLines $undecidedCsv -RegistryFields @('bravo', 'charlie', 'secretToken') `
    -Branches $baselineBranches -Reviewed @()
Assert-Equal 'decision by non-presettable entry -> exit 0' 0 $r.Exit

# c) a reviewed entry
$r = Invoke-Gate -CsvLines $undecidedCsv -RegistryFields @('charlie', 'secretToken') `
    -Branches $baselineBranches -Reviewed @(@{ field = 'bravo'; reason = 'reviewed, no override needed' })
Assert-Equal 'decision by reviewed entry -> exit 0' 0 $r.Exit

# --- Case 12: rule 9 ignores fields that are not AppSettings fields at all -------------------
# A stale CSV row is already rule 4's business; rule 9 must not double-report it.
$r = Invoke-Gate -CsvLines ($baselineCsv + '"ghostField","",""') -RegistryFields $baselineRegistry `
    -Branches $baselineBranches -Reviewed @()
Assert-Match 'stale row is reported as stale, not as undecided' 'NO matching AppSettings field.*ghostField' $r.Out
if ($r.Out -match 'NO decision.*ghostField') {
    Assert-Equal 'stale row must not also be reported undecided' 'not reported' 'reported'
}
else {
    Assert-Equal 'stale row must not also be reported undecided' 'not reported' 'not reported'
}

# --- Case 13: a reviewed field with no CSV row is named as such (S2574) ----------------------
# The misfiled-entry defect: only `fields` exempts a field from owning a row, so an entry written
# into `reviewed` by mistake leaves the field absent from the CSV while the non-presettable counter
# does not move. Before this case the field was reported as merely forgotten, which sends the reader
# looking for a missing row rather than at the array the entry landed in.
$r = Invoke-Gate -CsvLines $baselineCsv -RegistryFields @('charlie', 'secretToken') `
    -Branches $baselineBranches -Reviewed @(@{ field = 'bravo'; reason = 'misfiled - belongs in fields' })
Assert-Equal 'reviewed field without a CSV row -> exit 1' 1 $r.Exit
Assert-Match 'reviewed field without a row is named under its own label' `
    'reviewed fields MISSING their CSV row.*bravo' $r.Out
if ($r.Out -match 'AppSettings fields MISSING from CSV rows.*bravo') {
    Assert-Equal 'reviewed field must not also be reported as forgotten' 'not reported' 'reported'
}
else {
    Assert-Equal 'reviewed field must not also be reported as forgotten' 'not reported' 'not reported'
}

# --- Case 14: an off-list enum cell is named (S2574) -----------------------------------------
# powerSavingTrigger enters $allowedValues with this ticket. DEFAULT is a companion alias rather
# than an enum constant, so it is exactly the plausible-looking value the applier would drop.
$enumCsv = $baselineCsv + '"powerSavingTrigger","DEFAULT",""'
$r = Invoke-Gate -CsvLines $enumCsv -RegistryFields $baselineRegistry `
    -Branches ($baselineBranches + 'powerSavingTrigger') `
    -ExtraAppSettingsFields @('val powerSavingTrigger: PowerSavingTrigger = PowerSavingTrigger.DEFAULT')
Assert-Equal 'off-list powerSavingTrigger -> exit 1' 1 $r.Exit
Assert-Match 'off-list powerSavingTrigger is named' "powerSavingTrigger/phone='DEFAULT'" $r.Out

# A real constant on the same fixture keeps the gate green, so the case above failed on the value
# rather than on the field being new to the fixture.
$r = Invoke-Gate -CsvLines ($baselineCsv + '"powerSavingTrigger","BELOW_20",""') -RegistryFields $baselineRegistry `
    -Branches ($baselineBranches + 'powerSavingTrigger') `
    -ExtraAppSettingsFields @('val powerSavingTrigger: PowerSavingTrigger = PowerSavingTrigger.DEFAULT')
Assert-Equal 'on-list powerSavingTrigger -> exit 0' 0 $r.Exit

if (Test-FmsFileDoPath $sandbox) { Remove-FmsFileDoItem -Path $sandbox -Permanent }

Write-Host "check-device-profile-presets.Tests: $(if ($script:fail -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:pass + $script:fail) skipped=0)"
if ($script:fail -eq 0) { exit 0 } else { exit 1 }
