#requires -Version 7.0
<#
.SYNOPSIS
    S2547 regression suite for the watch walk's wakefulness precondition.

# Subject: scripts/devtest/wear-prerelease-walk.ps1, scripts/devtest/lib/wear-wakefulness.ps1

.DESCRIPTION
    Hermetic: dot-sources scripts/devtest/lib/wear-wakefulness.ps1 and drives it against recorded
    `dumpsys power` captures. No adb call, no device, no network, no writes outside this folder.

    The case that matters is the dozing one. It replays the 2026-09-04 run that returned
    `observed 0, failed 16` with a clean log audit: the watch had slipped into ambient mode, the watch
    face was in front, and all sixteen "screen failures" were readings of the launcher. The walk's
    existing app-in-front guard could not catch it, because relaunching the app under a sleeping
    display satisfies that guard while every reading after it stays wrong.

    The missing-field case pins the other half: a capture that never reported wakefulness is a
    question, and the suite goes red the moment anyone makes it answer "probably fine". That is the
    difference between exit 2 and exit 1, which is the whole point of the precondition.

.EXAMPLE
    pwsh -NoProfile -File scripts/devtest/wear-prerelease-walk.tests/Run-Tests.ps1

.NOTES
    Exit codes:
      0 - every case passed.
      1 - at least one case failed.
#>
$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

# The walk's functions, taken out of the script below, list files through this library too.
. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$repoRoot = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
$lib = Join-Path $repoRoot 'scripts/devtest/lib/wear-wakefulness.ps1'
$shapeLib = Join-Path $repoRoot 'scripts/devtest/lib/clip-shape-outcome.ps1'
$positionLib = Join-Path $repoRoot 'scripts/devtest/lib/wear-walk-position.ps1'
$foreignLib = Join-Path $repoRoot 'scripts/devtest/lib/wear-foreign-window.ps1'
$batteryLib = Join-Path $repoRoot 'scripts/devtest/lib/wear-battery.ps1'
$packageLib = Join-Path $repoRoot 'scripts/devtest/lib/wear-walk-package.ps1'
$walk =Join-Path $repoRoot 'scripts/devtest/wear-prerelease-walk.ps1'
$fixtures = Join-Path $PSScriptRoot 'fixtures'

if (-not (Test-FmsFileDoPath -LiteralPath $lib)) {
    Write-Host "FAIL | library not found: $lib" -ForegroundColor Red
    exit 1
}
. $lib

if (-not (Test-FmsFileDoPath -LiteralPath $shapeLib)) {
    Write-Host "FAIL | library not found: $shapeLib" -ForegroundColor Red
    exit 1
}
. $shapeLib

if (-not (Test-FmsFileDoPath -LiteralPath $positionLib)) {
    Write-Host "FAIL | library not found: $positionLib" -ForegroundColor Red
    exit 1
}
. $positionLib

if (-not (Test-FmsFileDoPath -LiteralPath $foreignLib)) {
    Write-Host "FAIL | library not found: $foreignLib" -ForegroundColor Red
    exit 1
}
. $foreignLib

if (-not (Test-FmsFileDoPath -LiteralPath $batteryLib)) {
    Write-Host "FAIL | library not found: $batteryLib" -ForegroundColor Red
    exit 1
}
. $batteryLib

if (-not (Test-FmsFileDoPath -LiteralPath $packageLib)) {
    Write-Host "FAIL | library not found: $packageLib" -ForegroundColor Red
    exit 1
}
. $packageLib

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

function Read-Fixture {
    param([string]$Name)
    return (Get-FmsFileDoContent -LiteralPath (Join-Path $fixtures $Name) -Raw)
}

# --- the parser reads what is there, and nothing that is not ------------------------------------

Assert-Equal -Label 'awake capture parses as Awake' `
    -Expected 'Awake' -Actual (Get-WearWakefulness (Read-Fixture 'power-awake.txt'))

Assert-Equal -Label 'dozing capture parses as Dozing' `
    -Expected 'Dozing' -Actual (Get-WearWakefulness (Read-Fixture 'power-dozing.txt'))

Assert-Equal -Label 'asleep capture parses as Asleep' `
    -Expected 'Asleep' -Actual (Get-WearWakefulness (Read-Fixture 'power-asleep.txt'))

Assert-Equal -Label 'capture without the field parses as nothing, never a guess' `
    -Expected '' -Actual (Get-WearWakefulness (Read-Fixture 'power-no-field.txt'))

Assert-Equal -Label 'empty input parses as nothing' `
    -Expected '' -Actual (Get-WearWakefulness '')

# --- only Awake may be walked -------------------------------------------------------------------

Assert-Equal -Label 'Awake is usable' `
    -Expected $true -Actual (Test-WearDisplayUsable 'Awake')

Assert-Equal -Label 'Dozing is NOT usable - this is the 2026-09-04 sixteen-failure run' `
    -Expected $false -Actual (Test-WearDisplayUsable 'Dozing')

Assert-Equal -Label 'Asleep is NOT usable' `
    -Expected $false -Actual (Test-WearDisplayUsable 'Asleep')

Assert-Equal -Label 'Dreaming is NOT usable' `
    -Expected $false -Actual (Test-WearDisplayUsable 'Dreaming')

Assert-Equal -Label 'an unknown value is NOT usable' `
    -Expected $false -Actual (Test-WearDisplayUsable 'SomethingNew')

Assert-Equal -Label 'an absent value is NOT usable' `
    -Expected $false -Actual (Test-WearDisplayUsable $null)

# --- the walk wires the precondition to exit 2, not to a list of failed screens ------------------

$walkText = Get-FmsFileDoContent -LiteralPath $walk -Raw

Assert-Equal -Label 'the walk sources the wakefulness library' `
    -Expected $true -Actual ($walkText -match 'wear-wakefulness\.ps1')

Assert-Equal -Label 'the walk stops with code 2 when it cannot wake the display' `
    -Expected $true -Actual ($walkText -match 'Stop-Run 2 .*display is not awake')

Assert-Equal -Label 'the walk restores the ambient setting it changed' `
    -Expected $true -Actual ($walkText -match 'function Restore-AmbientSetting')

Assert-Equal -Label 'the wakefulness check runs before the app-in-front guard' `
    -Expected $true `
    -Actual ($walkText.IndexOf('Is the display still awake?') -lt $walkText.IndexOf('Is the app still in front?'))

# --- S2767: a scroll stops at the end of the list, never at the end of the budget ----------------
#
# The defect these guard was not a wrong number. Reset-ListToTop spent its whole budget in blind
# back-to-back swipes, and measured on emulator-5556 2026-09-09 four of those on an already-at-top
# list OPEN the first row - the last-used shortcut on Home - and start playback, after which every
# later entry is judged against the audio player. Raising the budget made it worse, which is why the
# assertions below are about the SHAPE of the loop and not about the size of the cap.

Assert-Equal -Label 'the reset reads the tree between swipes instead of swiping blind' `
    -Expected $true -Actual ($walkText -match 'function Invoke-ScrollUntilSettled')

Assert-Equal -Label 'the reset goes through the settling scroll, not through a bare for loop' `
    -Expected $true `
    -Actual ($walkText -match '(?s)function Reset-ListToTop.*?Invoke-ScrollUntilSettled.*?\r?\n\}')

Assert-Equal -Label 'the settling scroll stops when two consecutive reads agree' `
    -Expected $true -Actual ($walkText -match '\$current -eq \$previous')

Assert-Equal -Label 'an unreadable dump is not read as "the list stopped"' `
    -Expected $true -Actual ($walkText -match '(?s)if \(\$null -eq \$current\) \{ continue \}')

Assert-Equal -Label 'the upward expect-hunt no longer spends twice the budget unconditionally' `
    -Expected $false -Actual ($walkText -match '\$MaxScrolls \* 2')

Assert-Equal -Label 'the default scroll cap covers the longest measured list (Home, 6 swipes)' `
    -Expected $true -Actual ($walkText -match '\$MaxScrolls = 12')

# --- S2767: "never opened" is its own outcome, and it still blocks the PASS ----------------------

Assert-Equal -Label 'a control that was never found scores unreachable, not failed' `
    -Expected $true -Actual ($walkText -match "\`$row\.outcome = 'unreachable'")

Assert-Equal -Label 'unreachable is counted in its own right' `
    -Expected $true -Actual ($walkText -match 'unreachable\s+= @\(\$rows \| Where-Object')

Assert-Equal -Label 'an unreachable screen loses the walk its exit 0' `
    -Expected $true -Actual ($walkText -match '\$result\.counts\.unreachable -gt 0')

# --- S3362 follow-up: the tap is whole-value, and backAfter can name a flavor --------------------
#
# Both defects were measured on the small-round emulator 2026-09-22, standard build: the reach for
# the settings-screen label 'Screen' substring-matched the screen-off rim control's 'Screen off'
# and dimmed the display mid-walk, and the Apps block ended on the Apps list because one number
# cannot give apps-stopwatch a depth of one in noLegal (mid-block) and two in standard (block end).

Assert-Equal -Label 'the reach taps a label by whole-value match, never a prefix' `
    -Expected $true -Actual ($walkText -match '''tap-label'', ''-Label'', \$Label, ''-Exact''')

Assert-Equal -Label 'backAfter resolves through a function, so a flavor map is possible' `
    -Expected $true -Actual ($walkText -match 'function Resolve-WalkBackAfter')

Assert-Equal -Label 'the entry loop asks the resolver for its BACK count' `
    -Expected $true -Actual ($walkText -match '\$backAfter = Resolve-WalkBackAfter -Screen \$screen')

# S3394: the water flashlight refuses a single back on purpose, which is what a plain
# `input keyevent BACK` is - without the burst the walk would stay inside it for the rest of the run.
Assert-Equal -Label 'a screen declaring backBurst gets its first BACK sent as that many presses' `
    -Expected $true -Actual ($walkText -match '\$b -eq 0 -and \$screen\.backBurst\) \{ \$backArgs \+= @\(''-Repeat''')

$declaredScreens = (Get-FmsFileDoContent -LiteralPath (Join-Path (Split-Path -Parent $PSScriptRoot) 'wear-prerelease-screens.json') -Raw | ConvertFrom-Json).screens
$waterFlashlight = @($declaredScreens | Where-Object { $_.id -eq 'apps-water-flashlight' })[0]
Assert-Equal -Label 'the water flashlight leaves by a burst of three, then one key for the Apps list' `
    -Expected '3/2' -Actual "$($waterFlashlight.backBurst)/$($waterFlashlight.backAfter)"

Assert-Equal -Label 'no declared entry still carries the retired backLongPress field' `
    -Expected 0 -Actual @($declaredScreens | Where-Object { $_.PSObject.Properties['backLongPress'] }).Count

Assert-Equal -Label 'a flavor map without the installed flavor stops the run, never guesses' `
    -Expected $true -Actual ($walkText -match "Stop-Run 2 .*backAfter as a flavor map with no")

Assert-Equal -Label 'the declared list carries the measured stopwatch depth per flavor' `
    -Expected $true -Actual ((Get-FmsFileDoContent -LiteralPath (Join-Path (Split-Path -Parent $PSScriptRoot) 'wear-prerelease-screens.json') -Raw) -match '"backAfter": \{ "noLegal": 1, "standard": 2 \}')

Assert-Equal -Label 'walk.json is written after the verdict stamps exitCode and ok' `
    -Expected $true `
    -Actual ($walkText.IndexOf('$result.exitCode = $verdict') -lt $walkText.IndexOf("Set-FmsFileDoContent -LiteralPath `$walkPath"))

$verdictScript = Join-Path (Split-Path -Parent $PSScriptRoot) 'prerelease-verdict.ps1'
Assert-Equal -Label 'the verdict script is where the tests expect it' `
    -Expected $true -Actual (Test-FmsFileDoPath -LiteralPath $verdictScript)

# The one case run end to end rather than matched: a walk whose every screen passed except one that
# was never reached must not report PASS. Read as a product failure it sent two rebuilds after a
# defect that did not exist; read as a pass it ships an unjudged screen - it is neither.
$verdictTemp = Join-Path ([System.IO.Path]::GetTempPath()) ("s2767-walk-" + [guid]::NewGuid().ToString('N') + '.json')
@{
    screens = @(
        @{ id = 'home'; outcome = 'observed'; detail = $null },
        @{ id = 'broadcast'; outcome = 'unreachable'; detail = 'could not reach the screen' }
    )
    coverage = @{ walked = 2; excluded = 0; entries = 2 }
} | ConvertTo-Json -Depth 6 | Set-FmsFileDoContent -LiteralPath $verdictTemp -Encoding UTF8

$verdictLog = Join-Path ([System.IO.Path]::GetTempPath()) ("s2767-log-" + [guid]::NewGuid().ToString('N') + '.log')
Set-FmsFileDoContent -LiteralPath $verdictLog -Value 'no findings in this capture' -Encoding UTF8

try {
    # -LogFile is mandatory: the verdict never answers about a walk alone, so the walk half is
    # exercised beside a log that carries nothing rather than on its own.
    $verdictOut = & pwsh -NoProfile -File $verdictScript -LogFile $verdictLog -WalkResults $verdictTemp -Json 2>&1
    $verdictJson = $null
    try { $verdictJson = ($verdictOut | Where-Object { $_ -match '^\s*\{' } | Select-Object -First 1) | ConvertFrom-Json } catch { $verdictJson = $null }

    Assert-Equal -Label 'the verdict parses a walk carrying an unreachable screen' `
        -Expected $true -Actual ($null -ne $verdictJson)

    Assert-Equal -Label 'one unreachable screen is enough to lose the PASS' `
        -Expected $false -Actual ([bool]$verdictJson.pass)

    Assert-Equal -Label 'the verdict reports the unreachable count apart from the failed one' `
        -Expected 1 -Actual $verdictJson.breakdown.walk.unreachable

    Assert-Equal -Label 'and does not inflate the failed count with it' `
        -Expected 0 -Actual $verdictJson.breakdown.walk.failed
}
finally {
    Remove-FmsFileDoItem -Path $verdictTemp -Permanent -IgnoreErrors
    Remove-FmsFileDoItem -Path $verdictLog -Permanent -IgnoreErrors
}

# --- S2782: a shape finding and a shape nobody could check are different answers -----------------
#
# The walk counted EVERY non-zero clip-check exit as a WO-V16 violation, so a dropped adb connection
# printed as OFF-GLASS and routed the operator to rebuild the app. And the verdict read no shape at
# all: a walk carrying `shapeExit 9` came back `VERDICT PASS - walk=True`, exit 0, because an
# OFF-GLASS screen's outcome is `observed` and the walk half was built from `outcome` alone. That
# reached a release report on package 36, two days after Play rejected it for content behind the
# round glass - the one thing WO-V16 exists to catch before submission.

Assert-Equal -Label 'a clean shape check is clean' `
    -Expected 'clean' -Actual (Get-ClipShapeClass 0)

Assert-Equal -Label 'exit 9 is a finding - OFF-GLASS, no scroll position saves it' `
    -Expected 'finding' -Actual (Get-ClipShapeClass 9)

Assert-Equal -Label 'exit 10 is a finding - -Strict CLIPPED, the criterion Play applied' `
    -Expected 'finding' -Actual (Get-ClipShapeClass 10)

Assert-Equal -Label 'exit 7 is unchecked - adb failed, the glass was never judged' `
    -Expected 'unchecked' -Actual (Get-ClipShapeClass 7)

Assert-Equal -Label 'exit 2 is unchecked, not a shape verdict' `
    -Expected 'unchecked' -Actual (Get-ClipShapeClass 2)

Assert-Equal -Label 'a screen that never ran clip-check is clean, not unchecked' `
    -Expected 'clean' -Actual (Get-ClipShapeClass $null)

Assert-Equal -Label 'a non-numeric exit code is never read as passing' `
    -Expected 'unchecked' -Actual (Get-ClipShapeClass 'not-a-code')

# --- S3189: a shape finding accepted for one flavor only -----------------------------------------

Assert-Equal -Label 'a -NoLegal versionName is the noLegal flavor' `
    -Expected 'noLegal' -Actual (Get-WearFlavorFromVersionName '2.60.9162.000-NoLegal-DEBUG')

Assert-Equal -Label 'a plain versionName is the standard flavor' `
    -Expected 'standard' -Actual (Get-WearFlavorFromVersionName '2.60.9162.000-DEBUG')

Assert-Equal -Label 'an unreadable versionName is standard, so a failed probe grants nothing' `
    -Expected 'standard' -Actual (Get-WearFlavorFromVersionName $null)

$acceptingEntry = '{"id":"apps-game","acceptedOffGlass":{"flavors":["noLegal"],"reason":"r"}}' | ConvertFrom-Json
$plainEntry = '{"id":"apps-calculator"}' | ConvertFrom-Json

Assert-Equal -Label 'an entry accepts a finding on a flavor it lists' `
    -Expected $true -Actual (Test-WalkShapeAccepted -Screen $acceptingEntry -Flavor 'noLegal')

Assert-Equal -Label 'the same entry does not accept it on standard' `
    -Expected $false -Actual (Test-WalkShapeAccepted -Screen $acceptingEntry -Flavor 'standard')

Assert-Equal -Label 'an entry without acceptedOffGlass accepts nothing' `
    -Expected $false -Actual (Test-WalkShapeAccepted -Screen $plainEntry -Flavor 'noLegal')

Assert-Equal -Label 'an accepted finding row classifies as accepted' `
    -Expected 'accepted' -Actual (Get-WalkRowShapeClass ([pscustomobject]@{ shapeExit = 9; shapeAccepted = 'r' }))

Assert-Equal -Label 'a finding row without acceptance is still a finding' `
    -Expected 'finding' -Actual (Get-WalkRowShapeClass ([pscustomobject]@{ shapeExit = 9 }))

Assert-Equal -Label 'acceptance never turns an unchecked shape into a pass' `
    -Expected 'unchecked' -Actual (Get-WalkRowShapeClass ([pscustomobject]@{ shapeExit = 7; shapeAccepted = 'r' }))

Assert-Equal -Label 'a row with no shape check is clean' `
    -Expected 'clean' -Actual (Get-WalkRowShapeClass ([pscustomobject]@{ id = 'x' }))

Assert-Equal -Label 'the walk marks an accepted finding on the row' `
    -Expected $true -Actual ($walkText -match 'Test-WalkShapeAccepted -Screen \$screen -Flavor \$result\.flavor')

# --- S2782: the walk wires the two classes to two different exit codes ---------------------------

Assert-Equal -Label 'the walk sources the shape classifier instead of testing 9 and 10 itself' `
    -Expected $true -Actual ($walkText -match 'clip-shape-outcome\.ps1')

Assert-Equal -Label 'the shape-failure count is classified (S3189: through the row classifier), not a bare -ne 0 test' `
    -Expected $true -Actual ($walkText -match "Get-WalkRowShapeClass \`$_\) -eq 'finding'")

Assert-Equal -Label 'an unchecked shape is counted in its own right' `
    -Expected $true -Actual ($walkText -match "Get-WalkRowShapeClass \`$_\) -eq 'unchecked'")

Assert-Equal -Label 'a shape FINDING still loses the walk its exit 0' `
    -Expected $true -Actual ($walkText -match '(?s)\$verdict = if \(.*?\$shapeFailuresCount -gt 0')

Assert-Equal -Label 'an UNCHECKED shape scores could-not-verify, not a content failure' `
    -Expected $true -Actual ($walkText -match 'elseif \(\$shapeUncheckedCount -gt 0')

Assert-Equal -Label 'the summary line reports both counts' `
    -Expected $true -Actual ($walkText -match 'shapeFailures \$shapeFailuresCount, shapeUnchecked \$shapeUncheckedCount')

# --- S2782: and the verdict reads them, end to end on synthetic walks ----------------------------

function Invoke-VerdictOnScreens {
    # One verdict run against a walk.json built from the given screen rows. Returns the parsed JSON,
    # or $null when the verdict emitted none.
    param([object[]]$Screens)

    $walkFile = Join-Path ([System.IO.Path]::GetTempPath()) ("s2782-walk-" + [guid]::NewGuid().ToString('N') + '.json')
    $logFile  = Join-Path ([System.IO.Path]::GetTempPath()) ("s2782-log-" + [guid]::NewGuid().ToString('N') + '.log')
    try {
        @{ screens = $Screens; coverage = @{ walked = $Screens.Count; excluded = 0; entries = $Screens.Count } } |
            ConvertTo-Json -Depth 6 | Set-FmsFileDoContent -LiteralPath $walkFile -Encoding UTF8
        Set-FmsFileDoContent -LiteralPath $logFile -Value 'no findings in this capture' -Encoding UTF8

        $out = & pwsh -NoProfile -File $verdictScript -LogFile $logFile -WalkResults $walkFile -Json 2>&1
        try { return ($out | Where-Object { $_ -match '^\s*\{' } | Select-Object -First 1) | ConvertFrom-Json }
        catch { return $null }
    }
    finally {
        Remove-FmsFileDoItem -Path $walkFile -Permanent -IgnoreErrors
        Remove-FmsFileDoItem -Path $logFile -Permanent -IgnoreErrors
    }
}

# An OFF-GLASS screen: `observed` by outcome, and a WO-V16 violation by shape. This is the exact
# walk.json shape that returned PASS before S2782.
$offGlassVerdict = Invoke-VerdictOnScreens @(
    @{ id = 'home'; outcome = 'observed'; detail = $null; shapeExit = 0 },
    @{ id = 'apps-game'; outcome = 'observed'; detail = $null; shapeExit = 9 }
)

Assert-Equal -Label 'the verdict parses a walk carrying an OFF-GLASS screen' `
    -Expected $true -Actual ($null -ne $offGlassVerdict)

Assert-Equal -Label 'one OFF-GLASS screen is enough to lose the PASS' `
    -Expected $false -Actual ([bool]$offGlassVerdict.pass)

Assert-Equal -Label 'an OFF-GLASS screen is a failure, not a blocked observation' `
    -Expected $false -Actual ([bool]$offGlassVerdict.blocked)

Assert-Equal -Label 'the verdict counts the OFF-GLASS screen' `
    -Expected 1 -Actual $offGlassVerdict.breakdown.walk.offGlass

Assert-Equal -Label 'and does not inflate the failed count with it' `
    -Expected 0 -Actual $offGlassVerdict.breakdown.walk.failed

# A screen whose clip-check could not run at all. Nothing was decided about the glass there, which is
# the `manual` class - it refuses the PASS without claiming the app is broken.
$acceptedVerdict = Invoke-VerdictOnScreens -Screens @(
    [pscustomobject]@{ id = 'apps-game'; outcome = 'observed'; shapeExit = 9; shapeAccepted = 'r' })
Assert-Equal -Label 'the verdict does not count an accepted finding as offGlass' `
    -Expected 0 -Actual $(if ($acceptedVerdict) { $acceptedVerdict.breakdown.walk.offGlass } else { 'no-json' })

$uncheckedVerdict = Invoke-VerdictOnScreens @(
    @{ id = 'home'; outcome = 'observed'; detail = $null; shapeExit = 0 },
    @{ id = 'apps-game'; outcome = 'observed'; detail = $null; shapeExit = 7 }
)

Assert-Equal -Label 'an unchecked shape refuses the PASS' `
    -Expected $false -Actual ([bool]$uncheckedVerdict.pass)

Assert-Equal -Label 'an unchecked shape BLOCKS rather than fails - nothing was decided' `
    -Expected $true -Actual ([bool]$uncheckedVerdict.blocked)

Assert-Equal -Label 'the verdict counts the unchecked shape' `
    -Expected 1 -Actual $uncheckedVerdict.breakdown.walk.shapeUnchecked

Assert-Equal -Label 'an unchecked shape is never reported as an OFF-GLASS finding' `
    -Expected 0 -Actual $uncheckedVerdict.breakdown.walk.offGlass

# The control: a walk with clean shapes still passes, so the two cases above are not passing on a
# verdict that refuses everything.
$cleanVerdict = Invoke-VerdictOnScreens @(
    @{ id = 'home'; outcome = 'observed'; detail = $null; shapeExit = 0 }
)

Assert-Equal -Label 'a walk with clean shapes still passes' `
    -Expected $true -Actual ([bool]$cleanVerdict.pass)

Assert-Equal -Label 'a clean walk reports no OFF-GLASS screen' `
    -Expected 0 -Actual $cleanVerdict.breakdown.walk.offGlass

# A pre-S2782 walk.json carries no `shapeExit` on any row. It must read as clean rather than as a
# tree of unchecked screens, or every re-read of an archived run turns into a blocked verdict.
$legacyVerdict = Invoke-VerdictOnScreens @(
    @{ id = 'home'; outcome = 'observed'; detail = $null }
)

Assert-Equal -Label 'a walk.json written before S2782 still passes' `
    -Expected $true -Actual ([bool]$legacyVerdict.pass)

Assert-Equal -Label 'and reports no unchecked shape it has no evidence for' `
    -Expected 0 -Actual $legacyVerdict.breakdown.walk.shapeUnchecked

# --- S2779: the walk knows where it is standing, and recovers when it stops knowing -------------
#
# The 2026-09-09 run took 35 minutes for 25 entries and produced 13 observations. Eleven consecutive
# entries after `apps-water-flashlight` were recorded `unreachable`, which is not eleven independent
# absences - it is one lost position, paid for once per entry. The position model below is what makes
# that state nameable, and the cascade threshold is what makes it recoverable.

function New-WalkEntry {
    # One screen-list entry, carrying only the fields it declares - which is the point: an entry with
    # no control has no `label` property at all, and this suite runs under Set-StrictMode.
    param([string]$Id, [string]$Label, [string]$ResourceId)
    $entry = @{ id = $Id }
    if ($Label) { $entry['label'] = $Label }
    if ($ResourceId) { $entry['resourceId'] = $ResourceId }
    return [pscustomobject]$entry
}

function Get-PositionNames {
    param([object[]]$Position)
    return (@($Position | ForEach-Object { $_.name }) -join ',')
}

$apps = Push-WearWalkPosition -Position @() -Entry (New-WalkEntry -Id 'apps' -Label 'Apps')

# The stack follows what HAPPENED, not what was declared: an entry with no control opens nothing.
Assert-Equal -Label 'an entry with no control adds no level - `home` is reached by the launch itself' `
    -Expected 0 -Actual (@(Push-WearWalkPosition -Position @() -Entry (New-WalkEntry -Id 'home')).Count)

Assert-Equal -Label 'an entry that opened pushes the level it opened' `
    -Expected 'Apps' -Actual (Get-PositionNames $apps)

Assert-Equal -Label 'a nested entry stacks on its section' `
    -Expected 'Apps,Calculator' `
    -Actual (Get-PositionNames (Push-WearWalkPosition -Position $apps -Entry (New-WalkEntry -Id 'apps-calculator' -Label 'Calculator')))

# A level records HOW to re-enter it, and an id-driven entry is re-entered by id. Storing the label
# alone would drop such an entry from the stack entirely, and a replay would restore too shallow a
# position while reporting it as restored in full.
$byId = Push-WearWalkPosition -Position @() -Entry (New-WalkEntry -Id 'settings' -ResourceId 'settings_chip')

Assert-Equal -Label 'an entry naming a resource-id is on the stack, not dropped from it' `
    -Expected 1 -Actual (@($byId).Count)

Assert-Equal -Label 'and the level keeps the id, which is what a replay must tap' `
    -Expected 'settings_chip' -Actual ([string]$byId[0].resourceId)

Assert-Equal -Label 'backAfter 0 keeps the walk inside the section it opened' `
    -Expected 'Apps' -Actual (Get-PositionNames (Pop-WearWalkPosition -Position $apps -BackAfter 0))

$appsCalc = Push-WearWalkPosition -Position $apps -Entry (New-WalkEntry -Id 'apps-calculator' -Label 'Calculator')

Assert-Equal -Label 'backAfter 1 climbs one level' `
    -Expected 'Apps' -Actual (Get-PositionNames (Pop-WearWalkPosition -Position $appsCalc -BackAfter 1))

Assert-Equal -Label 'backAfter 2 leaves the section - the shape apps-system-info declares' `
    -Expected 0 -Actual (@(Pop-WearWalkPosition -Position $appsCalc -BackAfter 2).Count)

Assert-Equal -Label 'a backAfter past the bottom answers Home, never a negative depth' `
    -Expected 0 -Actual (@(Pop-WearWalkPosition -Position $apps -BackAfter 5).Count)

# The cascade decision. One failure is the ordinary case an optional or state-dependent entry gives
# on a clean device; two neighbours failing together is already unlike two independent absences.
Assert-Equal -Label 'one unreachable entry is not a cascade' `
    -Expected $false -Actual (Test-WearWalkCascade -ConsecutiveUnreachable 1 -Threshold 2)

Assert-Equal -Label 'two in a row is the default cascade' `
    -Expected $true -Actual (Test-WearWalkCascade -ConsecutiveUnreachable 2 -Threshold 2)

Assert-Equal -Label 'the 2026-09-09 run - eleven in a row - recovers instead of running to the end' `
    -Expected $true -Actual (Test-WearWalkCascade -ConsecutiveUnreachable 11 -Threshold 2)

Assert-Equal -Label 'threshold 0 disables the recovery, reproducing a pre-S2779 run' `
    -Expected $false -Actual (Test-WearWalkCascade -ConsecutiveUnreachable 11 -Threshold 0)

# The library is pure. A position model that reached for the device could not be driven from here,
# and the three fixes this script already carries are each pinned by a case that touches no watch.
$positionText = Get-FmsFileDoContent -LiteralPath $positionLib -Raw

Assert-Equal -Label 'the position library calls no adb verb' `
    -Expected $false -Actual ($positionText -match 'Invoke-AdbVerb')

Assert-Equal -Label 'the position library sleeps for nothing' `
    -Expected $false -Actual ($positionText -match 'Start-Sleep')

# --- S2779: and the walk is wired to it ----------------------------------------------------------

Assert-Equal -Label 'the walk sources the position library' `
    -Expected $true -Actual ($walkText -match 'wear-walk-position\.ps1')

Assert-Equal -Label 'the cascade threshold is a parameter, defaulting to two' `
    -Expected $true -Actual ($walkText -match '\$RehomeAfterUnreachable = 2')

Assert-Equal -Label 'the entry loop asks the library whether it has lost its position' `
    -Expected $true -Actual ($walkText -match 'Test-WearWalkCascade -ConsecutiveUnreachable')

Assert-Equal -Label 'the walk pushes a level only for an entry that OPENED' `
    -Expected $true -Actual ($walkText -match 'Push-WearWalkPosition -Position \$position -Entry \$screen')

Assert-Equal -Label 'and pops the levels its backAfter presses climbed' `
    -Expected $true -Actual ($walkText -match 'Pop-WearWalkPosition -Position \$position -BackAfter \$backAfter')

Assert-Equal -Label 'a recovery replays the position instead of stopping at the relaunch' `
    -Expected $true -Actual ($walkText -match '(?s)function Restore-WalkPosition.*?tap-label.*?return \$restored')

# Measured on emulator-5554 2026-09-09: a bare tap restored 0 of 2 levels from a fresh launch,
# because `Apps` is the fourth row of Home on a 384x384 round face and a tap verb sees only what is
# rendered. The replay reaches a control the same way an entry does, or it cannot restore a position
# any real walk reaches.
# The launch verb is `am start -n <pkg>/<activity>`, which RESUMES a live task where it was left. A
# recovery that only launched returned to the screen the walk was stuck on: measured on emulator-5554
# 2026-09-09, 0 of 2 levels restored twice in a row, and 2 of 2 with the force-stop in front.
Assert-Equal -Label 'a re-home force-stops before it launches, or it recovers nothing' `
    -Expected $true -Actual ($walkText -match "(?s)function Restore-WalkPosition.*?'stop'.*?'launch'")

Assert-Equal -Label 'the replay reaches a level through the same hunt an entry uses' `
    -Expected $true -Actual ($walkText -match '(?s)function Restore-WalkPosition.*?Invoke-ReachControl -ResourceId \$level\.resourceId')

Assert-Equal -Label 'and the entry loop reaches through that one function too, not a second copy' `
    -Expected $true -Actual ($walkText -match 'Invoke-ReachControl -ResourceId \$screen\.resourceId')

Assert-Equal -Label 'the shared reach taps by id where there is one, never by a translated label' `
    -Expected $true -Actual ($walkText -match '(?s)function Invoke-ReachControl.*?if \(\$ResourceId\).*?tap-id')

# Measured on emulator-5554 2026-09-09: a cascade fired from Home, where nothing had been pushed, and
# the empty [object[]] bound as $null - `@($null)` is a one-element array holding nothing, so the
# replay sent `tap-label -Label ''` and the run died mid-walk on a parameter-binding error.
Assert-Equal -Label 'a replay of an EMPTY position taps nothing rather than tapping an empty label' `
    -Expected $true -Actual ($walkText -match '\$Path \| Where-Object \{ \$null -ne \$_ \}')

Assert-Equal -Label 'the app-in-front guard shares that recovery rather than relaunching alone' `
    -Expected $true -Actual ($walkText -match 'if \(\$appLeft -or \$cascade\)')

Assert-Equal -Label 'an unreachable entry judged from a restored position says so' `
    -Expected $true -Actual ($walkText -match 'reached for from a position restored in full')

Assert-Equal -Label 'every row carries the position it was reached from' `
    -Expected $true -Actual ($walkText -match 'position = @\(\$position \| ForEach-Object \{ \$_\.name \}\)')

Assert-Equal -Label 'the run counts its recoveries' `
    -Expected $true -Actual ($walkText -match 'rehomes\s+= \$rehomeCount')

Assert-Equal -Label 'and the summary line reports them' `
    -Expected $true -Actual ($walkText -match 'rehomes \$rehomeCount')

# A recovery is the sweep working, not the app failing: it must not enter the exit-code arithmetic.
Assert-Equal -Label 'a re-home never costs the walk its exit 0' `
    -Expected $false -Actual ($walkText -match '\$rehomeCount -gt 0')

# --- S2794: a foreign system window is `manual`, never `failed` or `unreachable` -----------------
#
# The 2026-09-09 run on SM-L310: the watch drained to 16%, Samsung's low-battery panel took the
# display, and the walk reported apps-calculator as `failed` and the next fourteen screens as
# `unreachable` - fifteen false verdicts in one run. The app-in-front guard reads `ResumedActivity`
# from `dumpsys activity activities`, but a system window is a window, not an activity, so the app
# remains the resumed activity and the guard sees it as "in front". `mCurrentFocus` from `dumpsys
# window` is the signal that sees the panel, because it names the window actually drawn on top.

Assert-Equal -Label 'the app on top parses as the app package' `
    -Expected 'com.sza.fastmediasorter' `
    -Actual (Get-TopWindowPackage (Read-Fixture 'window-app-on-top.txt'))

Assert-Equal -Label 'a system window on top parses as the system package' `
    -Expected 'com.android.systemui' `
    -Actual (Get-TopWindowPackage (Read-Fixture 'window-foreign-on-top.txt'))

Assert-Equal -Label 'a Samsung system window with a uid parses as the Samsung package' `
    -Expected 'com.samsung.android.systemui' `
    -Actual (Get-TopWindowPackage (Read-Fixture 'window-foreign-with-uid.txt'))

# S3181: a debug install's own window was read as foreign and three screens went `manual`. S4485 fixed
# it at the root: the walk is handed the id it drives, so the comparison is exact.
Assert-Equal -Label 'the debug install window is the app when the debug build is the one walked' `
    -Expected $true -Actual (Test-IsAppWindowPackage -Package 'com.sza.fastmediasorter.debug' -AppPackage 'com.sza.fastmediasorter.debug')

Assert-Equal -Label 'the debug install window is foreign when the release build is the one walked' `
    -Expected $false -Actual (Test-IsAppWindowPackage -Package 'com.sza.fastmediasorter.debug' -AppPackage 'com.sza.fastmediasorter')

Assert-Equal -Label 'the release install window is foreign when the debug build is the one walked' `
    -Expected $false -Actual (Test-IsAppWindowPackage -Package 'com.sza.fastmediasorter' -AppPackage 'com.sza.fastmediasorter.debug')

Assert-Equal -Label 'the release install window is the app' `
    -Expected $true -Actual (Test-IsAppWindowPackage -Package 'com.sza.fastmediasorter' -AppPackage 'com.sza.fastmediasorter')

Assert-Equal -Label 'a system package is not the app' `
    -Expected $false -Actual (Test-IsAppWindowPackage -Package 'com.android.systemui' -AppPackage 'com.sza.fastmediasorter')

Assert-Equal -Label 'a capture without mCurrentFocus parses as nothing, never a guess' `
    -Expected '' -Actual (Get-TopWindowPackage (Read-Fixture 'window-no-focus.txt'))

Assert-Equal -Label 'empty input parses as nothing' `
    -Expected '' -Actual (Get-TopWindowPackage '')

# --- S2794: the battery precondition reads the level and refuses below a threshold ----------------
#
# The walk never reported the device's charge, so a run on a dying watch looked like a defect report.
# `dumpsys battery` prints `  level: 42` on its own line; an absent field is a question, not "probably
# fine" - the same discipline the wakefulness parser follows.

Assert-Equal -Label 'a normal battery level parses as the integer' `
    -Expected 42 -Actual (Get-BatteryLevel (Read-Fixture 'battery-normal.txt'))

Assert-Equal -Label 'a low battery level parses as the integer' `
    -Expected 16 -Actual (Get-BatteryLevel (Read-Fixture 'battery-low.txt'))

Assert-Equal -Label 'a capture without the level field parses as nothing, never a guess' `
    -Expected '' -Actual (Get-BatteryLevel (Read-Fixture 'battery-no-level.txt'))

Assert-Equal -Label 'empty battery input parses as nothing' `
    -Expected '' -Actual (Get-BatteryLevel '')

# --- S2794: the walk is wired to both preconditions ------------------------------------------------

# Re-read the walk text because the earlier assertions loaded it before S2794 touched the script.
$walkText = Get-FmsFileDoContent -LiteralPath $walk -Raw

Assert-Equal -Label 'the walk sources the foreign-window library' `
    -Expected $true -Actual ($walkText -match 'wear-foreign-window\.ps1')

Assert-Equal -Label 'the walk sources the battery library' `
    -Expected $true -Actual ($walkText -match 'wear-battery\.ps1')

Assert-Equal -Label 'the walk declares a MinBatteryPct parameter defaulting to 20' `
    -Expected $true -Actual ($walkText -match '\$MinBatteryPct = 20')

Assert-Equal -Label 'the walk reads the battery before the screen loop' `
    -Expected $true `
    -Actual ($walkText.IndexOf('Get-BatteryLevel') -lt $walkText.IndexOf('foreach ($screen in $screens)'))

Assert-Equal -Label 'the walk exits 2 when the battery is below the threshold' `
    -Expected $true -Actual ($walkText -match 'Stop-Run 2 .*battery.*below')

Assert-Equal -Label 'the walk reports the battery level in the result object' `
    -Expected $true -Actual ($walkText -match '\$result\.batteryPct')

Assert-Equal -Label 'the walk defines the Get-ForeignWindowPackage wrapper' `
    -Expected $true -Actual ($walkText -match 'function Get-ForeignWindowPackage')

Assert-Equal -Label 'the foreign-window check runs before the unreachable outcome' `
    -Expected $true `
    -Actual ($walkText.IndexOf('Get-ForeignWindowPackage') -lt $walkText.IndexOf('$row.outcome = ''unreachable'''))

Assert-Equal -Label 'the foreign-window check runs in the not-observed branch' `
    -Expected $true `
    -Actual ($walkText -match "(?s)else \{.*?Get-ForeignWindowPackage.*?\`$row\.outcome = 'failed'")

Assert-Equal -Label 'a foreign-window manual names the intruding package in the detail' `
    -Expected $true -Actual ($walkText -match 'foreign system window is on top \(\$foreignPkg\)')

Assert-Equal -Label 'a foreign-window manual in the unreachable branch does not increment the cascade counter' `
    -Expected $true `
    -Actual ($walkText -match "(?s)Get-ForeignWindowPackage.*?if \(\`$null -ne \`$foreignPkg\).*?continue.*?consecutiveUnreachable\+\+")

# --- S3358: an entry declared for one flavor only ------------------------------------------------

$bothFlavors = '{"id":"apps-calculator"}' | ConvertFrom-Json
$sideloadOnly = '{"id":"resources","flavors":["noLegal"]}' | ConvertFrom-Json
$emptyScope = '{"id":"broken","flavors":[]}' | ConvertFrom-Json

Assert-Equal -Label 'an entry declaring no flavors is walkable in the store build' `
    -Expected $true -Actual (Test-WalkEntryInFlavor -Screen $bothFlavors -Flavor 'standard')

Assert-Equal -Label 'an entry declaring no flavors is walkable in the sideload build too' `
    -Expected $true -Actual (Test-WalkEntryInFlavor -Screen $bothFlavors -Flavor 'noLegal')

Assert-Equal -Label 'a noLegal-only entry is walkable there' `
    -Expected $true -Actual (Test-WalkEntryInFlavor -Screen $sideloadOnly -Flavor 'noLegal')

Assert-Equal -Label 'the same entry is not walkable on standard, which draws no such row' `
    -Expected $false -Actual (Test-WalkEntryInFlavor -Screen $sideloadOnly -Flavor 'standard')

Assert-Equal -Label 'an empty flavors list silences nothing - it is a declaration defect, not a scope' `
    -Expected $true -Actual (Test-WalkEntryInFlavor -Screen $emptyScope -Flavor 'standard')

Assert-Equal -Label 'a missing flavor argument never silences an entry' `
    -Expected $true -Actual (Test-WalkEntryInFlavor -Screen $sideloadOnly -Flavor '')

Assert-Equal -Label 'the walk asks the flavor-scope predicate about each entry' `
    -Expected $true -Actual ($walkText -match 'Test-WalkEntryInFlavor -Screen \$screen -Flavor \$result\.flavor')

# The skip must stay ahead of the control hunt. Below it the walk would scroll a list looking for a
# row the artifact does not carry, leave the screen somewhere else and fail the entry after it -
# which is exactly the cascade measured on 2026-09-20 and the reason this ticket exists.
Assert-Equal -Label 'the flavor skip runs before the walk reaches for any control' `
    -Expected $true `
    -Actual ($walkText.IndexOf('Test-WalkEntryInFlavor') -lt $walkText.IndexOf('$tap = Invoke-ReachControl'))

Assert-Equal -Label 'an out-of-flavor entry is counted apart from every other outcome' `
    -Expected $true -Actual ($walkText -match "outOfFlavor\s+= @\(\`$rows \| Where-Object \{ \`$_\.outcome -eq 'outOfFlavor' \}\)\.Count")

Assert-Equal -Label 'the walk verdict does not score an out-of-flavor row' `
    -Expected $false -Actual ($walkText -match '\$verdict = if \([^\r\n]*outOfFlavor')

# --- S4210: a screen that needs a paired phone, on a run that has none ---------------------------
#
# Owner decision 2026-10-14: the watch verdict rests on the two reviewed emulators, and an emulator
# cannot be paired. Since S4011 the Resources, Phone and Phone camera rows are drawn only while a
# phone answers with FastMediaSorter, so each of their entries spent about 100 s hunting for a row
# that was never drawn, then lost the walk its position for the entries after it.

$walkAst = [System.Management.Automation.Language.Parser]::ParseFile($walk, [ref]$null, [ref]$null)
foreach ($pureFunction in @('Get-WalkCompanionHintTokens', 'Test-WalkCompanionHintShown')) {
    $definition = $walkAst.Find({
            param($node)
            $node -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -eq $pureFunction
        }, $true)
    Assert-Equal -Label "the walk defines $pureFunction" -Expected $true -Actual ($null -ne $definition)
    if ($null -ne $definition) { . ([scriptblock]::Create($definition.Extent.Text)) }
}

$hintTokens = @(Get-WalkCompanionHintTokens -WearRoot (Join-Path $repoRoot 'wear'))
$wearStrings = {
    param([string]$Locale)
    $folder = if ($Locale) { "values-$Locale" } else { 'values' }
    $xml = [xml](Get-FmsFileDoContent -LiteralPath (Join-Path $repoRoot "wear/src/main/res/$folder/strings.xml") -Raw)
    return $xml.SelectSingleNode("/resources/string[@name='wear_companion_hint_connect']").InnerText
}
$englishHint = & $wearStrings ''
$russianHint = & $wearStrings 'ru'

Assert-Equal -Label 'the hint tokens carry the resource-id, which survives any locale' `
    -Expected $true -Actual ($hintTokens -ccontains 'wear_home_companion_hint')

Assert-Equal -Label 'the hint tokens carry the English value, read from the module' `
    -Expected $true -Actual ($hintTokens -ccontains $englishHint)

Assert-Equal -Label 'the hint tokens carry a translated value too - the sweep runs in the device language' `
    -Expected $true -Actual ($hintTokens -ccontains $russianHint)

Assert-Equal -Label 'a tree carrying only the hint resource-id is read as the hint' `
    -Expected $true -Actual (Test-WalkCompanionHintShown -Haystack "Programs  `n  wear_home_companion_hint" -Tokens $hintTokens)

Assert-Equal -Label 'a tree carrying the Russian hint text is read as the hint' `
    -Expected $true -Actual (Test-WalkCompanionHintShown -Haystack "Программы  `n$russianHint  " -Tokens $hintTokens)

Assert-Equal -Label 'a Home without the hint is not read as the hint' `
    -Expected $false -Actual (Test-WalkCompanionHintShown -Haystack "Resources  `nPhone  `nPrograms  " -Tokens $hintTokens)

Assert-Equal -Label 'an unread tree is never read as the hint' `
    -Expected $false -Actual (Test-WalkCompanionHintShown -Haystack $null -Tokens $hintTokens)

Assert-Equal -Label 'the phoneBound branch runs after the flavor skip' `
    -Expected $true `
    -Actual ($walkText.IndexOf("`$row.outcome = 'outOfFlavor'") -lt $walkText.IndexOf("`$row.outcome = 'phoneBound'"))

Assert-Equal -Label 'and before the walk reaches for any control' `
    -Expected $true `
    -Actual ($walkText.IndexOf("`$row.outcome = 'phoneBound'") -lt $walkText.IndexOf('$tap = Invoke-ReachControl'))

Assert-Equal -Label 'a phoneBound entry is counted apart from every other outcome' `
    -Expected $true -Actual ($walkText -match "phoneBound\s+= @\(\`$rows \| Where-Object \{ \`$_\.outcome -eq 'phoneBound' \}\)\.Count")

Assert-Equal -Label 'the summary line reports the phoneBound count' `
    -Expected $true -Actual ($walkText -match 'phoneBound \$\(\$result\.counts\.phoneBound\)')

Assert-Equal -Label 'the walk verdict does not score a phoneBound row' `
    -Expected $false -Actual ($walkText -match '\$verdict = if \([^\r\n]*phoneBound')

$markedIds = @($declaredScreens | Where-Object {
        $_.PSObject.Properties['requiresPairedPhone'] -and $_.requiresPairedPhone -eq $true
    } | ForEach-Object { $_.id })
Assert-Equal -Label 'exactly the four phone-bound entries carry the marker' `
    -Expected 'phone,phone-camera,resources,resources-sync-transfer' -Actual ((@($markedIds) | Sort-Object) -join ',')

# End to end against a scripted fake watch: the walk runs unchanged, every adb verb answered from a
# scenario file, and every call journalled - which is how "never hunted" becomes a count of swipes
# rather than a reading of the source.
$fakeAdb = @'
param(
    [Parameter(Position = 0)][string]$Verb,
    [string]$Cmd, [string]$DeviceId, [string]$Label, [string]$ResourceId, [switch]$Exact,
    [string]$X, [string]$Y, [string]$X2, [string]$Y2, [string]$Duration,
    [string]$Key, [string]$Repeat, [string]$OutDir, [string]$Module, [switch]$Release, [string]$Package,
    [switch]$Json, [string]$Tail
)
# Same as adb.ps1: the walk decodes this process's stdout as UTF-8, and a translated label is the case.
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$dir = $env:FAKE_ADB_DIR
$scenario = Get-Content -LiteralPath (Join-Path $dir 'scenario.json') -Raw | ConvertFrom-Json
$statePath = Join-Path $dir 'state.json'
# Wrapped whole: an assignment from an if-statement unwraps a one-element array to the bare string,
# and indexing a string answers a character.
$stack = @(if (Test-Path -LiteralPath $statePath) { Get-Content -LiteralPath $statePath -Raw | ConvertFrom-Json } else { $scenario.start })
Add-Content -LiteralPath (Join-Path $dir 'calls.log') -Value ("$Verb|$Label|$Cmd|$Key".TrimEnd('|')) -Encoding UTF8
# The package a verb was pointed at, journalled apart so calls.log keeps the shape every older case reads.
if ($Package) { Add-Content -LiteralPath (Join-Path $dir 'packages.log') -Value "$Verb|$Package" -Encoding UTF8 }
# The package whose window is in front; the base id unless a case says another build is.
$front = if ($scenario.PSObject.Properties['front']) { $scenario.front } else { 'com.sza.fastmediasorter' }
function Save-Stack { param([object[]]$Stack) ConvertTo-Json -InputObject @($Stack) -Compress | Set-Content -LiteralPath $statePath -Encoding UTF8 }
$screen = $scenario.screens.($stack[-1])
switch ($Verb) {
    'shell' {
        switch -Regex ($Cmd) {
            '^dumpsys power' { 'mWakefulness=Awake' }
            '^wm size' { 'Physical size: 384x384' }
            '^pm list packages' { @($scenario.packages) | ForEach-Object { "package:$_" } }
            '^dumpsys package' { "versionName=$($scenario.versionName)" }
            '^dumpsys window' { "  mCurrentFocus=Window{1 $front/com.sza.fastmediasorter.wear.MainActivity}" }
        }
        exit 0
    }
    'current' { "mResumedActivity: ActivityRecord{1 u0 $front/com.sza.fastmediasorter.wear.MainActivity t1}"; exit 0 }
    'uidump' { [pscustomobject]@{ ok = $true; data = [pscustomobject]@{ nodes = @($screen.nodes) } } | ConvertTo-Json -Depth 6 -Compress; exit 0 }
    'tap-label' {
        $target = $screen.taps.PSObject.Properties[$Label]
        if ($null -ne $target) { Save-Stack -Stack (@($stack) + $target.Value); "tapped $Label"; exit 0 }
        "no node labelled '$Label'"; exit 8
    }
    'tap-id' { 'no node with that id'; exit 8 }
    'key' { if ($stack.Count -gt 1) { Save-Stack -Stack @($stack[0..($stack.Count - 2)]) }; exit 0 }
    'launch' { Save-Stack -Stack @($scenario.start); exit 0 }
    'shot' { Join-Path $OutDir 'fake.png'; exit 0 }
    default { exit 0 }
}
'@

$fakeScreenList = [ordered]@{
    screens  = @(
        [ordered]@{ id = 'home'; name = 'Home'; expect = 'Programs'; backAfter = 0 },
        [ordered]@{ id = 'resources'; name = 'Resources'; label = 'Resources'; expect = 'Sync from Phone'
            homeSection = 'RESOURCES'; requiresPairedPhone = $true; backAfter = 0 },
        [ordered]@{ id = 'resources-sync-transfer'; name = 'Sync'; label = 'Sync from Phone'; expect = 'Receiving data'
            homeSection = 'RESOURCES'; requiresPairedPhone = $true; backAfter = 2 },
        [ordered]@{ id = 'apps'; name = 'Programs'; label = 'Programs'; expect = 'Calculator'; backAfter = 1 }
    )
    excluded = @()
}

function Invoke-FakeWalk {
    # One walk against the fake watch. Returns its exit code, its JSON result and the verbs it sent,
    # plus the package each verb was pointed at. `-Packages` is what the watch reports installed and
    # `-Front` the id whose window is in front; `-WalkArgs` are passed to the walk as the owner would.
    param(
        [Parameter(Mandatory)][hashtable]$Screens,
        [string[]]$Packages = @('com.sza.fastmediasorter'),
        [string]$Front = 'com.sza.fastmediasorter',
        [string[]]$WalkArgs = @()
    )

    $dir = Join-Path ([System.IO.Path]::GetTempPath()) ("s4210-walk-" + [guid]::NewGuid().ToString('N'))
    New-FmsFileDoItem -ItemType Directory -Path $dir -Force | Out-Null
    $previousDir = $env:FAKE_ADB_DIR
    try {
        $adb = Join-Path $dir 'fake-adb.ps1'
        Set-FmsFileDoContent -LiteralPath $adb -Value $fakeAdb -Encoding UTF8
        $list = Join-Path $dir 'screens.json'
        $fakeScreenList | ConvertTo-Json -Depth 6 | Set-FmsFileDoContent -LiteralPath $list -Encoding UTF8
        [ordered]@{ start = 'home'; versionName = '2.61.0141.503-DEBUG'; packages = @($Packages); front = $Front; screens = $Screens } |
            ConvertTo-Json -Depth 8 | Set-FmsFileDoContent -LiteralPath (Join-Path $dir 'scenario.json') -Encoding UTF8

        $deviceReady = Join-Path $dir 'fixture-readiness.ps1'
        @"
param([string]$([char]36)Module, [switch]$([char]36)ClaimFree, [switch]$([char]36)Json)
'{"ready":true,"selectedDevice":"fixture-watch","newLeaseKeys":[]}'
exit 0
"@ | Set-FmsFileDoContent -LiteralPath $deviceReady -Encoding utf8

        $env:FAKE_ADB_DIR = $dir
        $out = & pwsh -NoProfile -File $walk -AdbWrapper $adb -DeviceReady $deviceReady -ScreenList $list -OutDir (Join-Path $dir 'out') `
            -SettleMs 0 -MinBatteryPct 0 -SkipLogAudit -SkipShapeCheck -Json @WalkArgs 2>&1
        $exit = $LASTEXITCODE
        $parsed = $null
        try { $parsed = ($out | Where-Object { "$_" -match '^\s*\{' } | Select-Object -Last 1) | ConvertFrom-Json } catch { $parsed = $null }
        $calls = @(Get-FmsFileDoContent -LiteralPath (Join-Path $dir 'calls.log') -ErrorAction SilentlyContinue)
        $packageCalls = @(Get-FmsFileDoContent -LiteralPath (Join-Path $dir 'packages.log') -ErrorAction SilentlyContinue)
        return [pscustomobject]@{ Exit = $exit; Result = $parsed; Calls = $calls; PackageCalls = $packageCalls }
    }
    finally {
        $env:FAKE_ADB_DIR = $previousDir
        Remove-FmsFileDoItem -Path $dir -Permanent -IgnoreErrors
    }
}

function Get-FakeRow {
    param($Run, [string]$Id)
    if ($null -eq $Run.Result) { return $null }
    return @($Run.Result.screens | Where-Object { $_.id -eq $Id })[0]
}

# Unpaired: Home carries the hint in the device language and no Resources row, as on an emulator.
$unpaired = Invoke-FakeWalk -Screens @{
    home = @{ nodes = @(@{ label = 'Local' }, @{ label = 'Programs' }, @{ label = $russianHint }); taps = @{ Programs = 'apps' } }
    apps = @{ nodes = @(@{ label = 'Calculator' }); taps = @{} }
}

Assert-Equal -Label 'unpaired: the walk produced a result' -Expected $true -Actual ($null -ne $unpaired.Result)

Assert-Equal -Label 'unpaired: the run reads Home and calls itself unpaired' `
    -Expected 'False' -Actual "$(if ($unpaired.Result) { $unpaired.Result.phonePairing.paired })"

Assert-Equal -Label 'unpaired: a marked entry is recorded phoneBound' `
    -Expected 'phoneBound' -Actual "$((Get-FakeRow $unpaired 'resources').outcome)"

Assert-Equal -Label 'unpaired: and so is its child, without a second Home read' `
    -Expected 'phoneBound' -Actual "$((Get-FakeRow $unpaired 'resources-sync-transfer').outcome)"

Assert-Equal -Label 'unpaired: the walk never reaches for the phone-bound control' `
    -Expected 0 -Actual @($unpaired.Calls | Where-Object { $_ -match '^tap-label\|(Resources|Sync from Phone)$' }).Count

Assert-Equal -Label 'unpaired: the walk does not hunt - not one swipe in the whole run' `
    -Expected 0 -Actual @($unpaired.Calls | Where-Object { $_ -eq 'swipe' }).Count

Assert-Equal -Label 'unpaired: the entry after them is still walked from Home' `
    -Expected 'observed' -Actual "$((Get-FakeRow $unpaired 'apps').outcome)"

Assert-Equal -Label 'unpaired: phoneBound is counted' `
    -Expected 2 -Actual "$(if ($unpaired.Result) { $unpaired.Result.counts.phoneBound })"

Assert-Equal -Label 'unpaired: and is not counted as unreachable' `
    -Expected 0 -Actual "$(if ($unpaired.Result) { $unpaired.Result.counts.unreachable })"

Assert-Equal -Label 'unpaired: phoneBound never sets exit 1 - the run exits 0' `
    -Expected 0 -Actual $unpaired.Exit

# Paired: no hint anywhere on Home, the Resources row drawn - the entry is walked like any other.
$paired = Invoke-FakeWalk -Screens @{
    home      = @{ nodes = @(@{ label = 'Resources' }, @{ label = 'Local' }, @{ label = 'Programs' })
        taps = @{ Resources = 'resources'; Programs = 'apps' } }
    resources = @{ nodes = @(@{ label = 'Sync from Phone' }); taps = @{ 'Sync from Phone' = 'sync' } }
    sync      = @{ nodes = @(@{ label = 'Receiving data' }); taps = @{} }
    apps      = @{ nodes = @(@{ label = 'Calculator' }); taps = @{} }
}

Assert-Equal -Label 'paired: the run reads Home and calls itself paired' `
    -Expected 'True' -Actual "$(if ($paired.Result) { $paired.Result.phonePairing.paired })"

Assert-Equal -Label 'paired: the marked entry is walked and observed' `
    -Expected 'observed' -Actual "$((Get-FakeRow $paired 'resources').outcome)"

Assert-Equal -Label 'paired: its child is walked and observed' `
    -Expected 'observed' -Actual "$((Get-FakeRow $paired 'resources-sync-transfer').outcome)"

Assert-Equal -Label 'paired: the walk tapped the phone-bound control' `
    -Expected 1 -Actual @($paired.Calls | Where-Object { $_ -eq 'tap-label|Resources' }).Count

Assert-Equal -Label 'paired: nothing is recorded phoneBound' `
    -Expected 0 -Actual "$(if ($paired.Result) { $paired.Result.counts.phoneBound })"

Assert-Equal -Label 'paired: the run exits 0' -Expected 0 -Actual $paired.Exit

# The verdict: a phoneBound row is accounted for and weighed by nothing, while a manual or an
# unreachable screen beside it still refuses the PASS exactly as before.
$phoneBoundVerdict = Invoke-VerdictOnScreens @(
    @{ id = 'home'; outcome = 'observed'; detail = $null },
    @{ id = 'resources'; outcome = 'phoneBound'; detail = 'no paired phone' }
)

Assert-Equal -Label 'verdict: PASS with phoneBound screens and everything else observed' `
    -Expected $true -Actual ([bool]$(if ($phoneBoundVerdict) { $phoneBoundVerdict.pass }))

Assert-Equal -Label 'verdict: the phoneBound count is carried' `
    -Expected 1 -Actual "$(if ($phoneBoundVerdict) { $phoneBoundVerdict.breakdown.walk.phoneBound })"

$phoneBoundManualVerdict = Invoke-VerdictOnScreens @(
    @{ id = 'home'; outcome = 'observed'; detail = $null },
    @{ id = 'resources'; outcome = 'phoneBound'; detail = 'no paired phone' },
    @{ id = 'favourites'; outcome = 'manual'; detail = 'state-dependent' }
)

Assert-Equal -Label 'verdict: a manual screen beside phoneBound still blocks' `
    -Expected 'False/True' -Actual "$([bool]$phoneBoundManualVerdict.pass)/$([bool]$phoneBoundManualVerdict.blocked)"

$phoneBoundUnreachableVerdict = Invoke-VerdictOnScreens @(
    @{ id = 'home'; outcome = 'observed'; detail = $null },
    @{ id = 'resources'; outcome = 'phoneBound'; detail = 'no paired phone' },
    @{ id = 'local'; outcome = 'unreachable'; detail = 'control not found' }
)

Assert-Equal -Label 'verdict: an unreachable screen beside phoneBound still fails' `
    -Expected 'False/False' -Actual "$([bool]$phoneBoundUnreachableVerdict.pass)/$([bool]$phoneBoundUnreachableVerdict.blocked)"

# --- S4485: the walk names the package it drives -----------------------------------------------------
# Found 2026-10-28 on a Galaxy Watch 7 carrying the store build and the debug build: a walk started right
# after the debug install drove the store build, so its verdict described the wrong artifact.

$releaseId = 'com.sza.fastmediasorter'
$debugId = 'com.sza.fastmediasorter.debug'
$pmBoth = "package:$releaseId`npackage:$debugId"

function Format-Choice {
    param($Choice)
    return "$($Choice.Package)/$($Choice.ChosenBy)"
}

$both = Select-WearWalkPackage -PmListOutput $pmBoth
Assert-Equal -Label 'package: both builds installed and none named is a refusal, never a guess' `
    -Expected '/' -Actual (Format-Choice $both)

Assert-Equal -Label 'package: the refusal names both ids and both ways out' `
    -Expected $true -Actual ([bool]($both.Error -match "both $releaseId and $debugId" -and $both.Error -match '-Package' -and $both.Error -match '-DebugBuild'))

Assert-Equal -Label 'package: the refusal still reports what is installed, release first' `
    -Expected "$releaseId,$debugId" -Actual (@($both.Installed) -join ',')

Assert-Equal -Label 'package: -DebugBuild picks the debug id among two installed builds' `
    -Expected "$debugId/debugBuild" -Actual (Format-Choice (Select-WearWalkPackage -PmListOutput $pmBoth -DebugBuild))

Assert-Equal -Label 'package: -Package picks the release id among two installed builds' `
    -Expected "$releaseId/package" -Actual (Format-Choice (Select-WearWalkPackage -PmListOutput $pmBoth -Requested $releaseId))

Assert-Equal -Label 'package: -Package picks the debug id among two installed builds' `
    -Expected "$debugId/package" -Actual (Format-Choice (Select-WearWalkPackage -PmListOutput $pmBoth -Requested $debugId))

Assert-Equal -Label 'package: the only installed build is walked without a flag - debug' `
    -Expected "$debugId/only-installed" -Actual (Format-Choice (Select-WearWalkPackage -PmListOutput "package:$debugId"))

Assert-Equal -Label 'package: the only installed build is walked without a flag - release' `
    -Expected "$releaseId/only-installed" -Actual (Format-Choice (Select-WearWalkPackage -PmListOutput "package:$releaseId"))

Assert-Equal -Label 'package: a watch with neither build is a refusal' `
    -Expected '/' -Actual (Format-Choice (Select-WearWalkPackage -PmListOutput ''))

Assert-Equal -Label 'package: an unread capture is a refusal, never the release id by default' `
    -Expected '/' -Actual (Format-Choice (Select-WearWalkPackage -PmListOutput $null))

Assert-Equal -Label 'package: asking for the debug build when only the release is installed is a refusal' `
    -Expected '/' -Actual (Format-Choice (Select-WearWalkPackage -PmListOutput "package:$releaseId" -DebugBuild))

Assert-Equal -Label 'package: the refusal for an absent build names it' `
    -Expected $true -Actual ([bool]((Select-WearWalkPackage -PmListOutput "package:$releaseId" -DebugBuild).Error -match [regex]::Escape("$debugId, is not installed")))

Assert-Equal -Label 'package: -Package together with -DebugBuild is a refusal' `
    -Expected '/' -Actual (Format-Choice (Select-WearWalkPackage -PmListOutput $pmBoth -Requested $releaseId -DebugBuild))

Assert-Equal -Label 'package: an id of another application is refused' `
    -Expected '/' -Actual (Format-Choice (Select-WearWalkPackage -PmListOutput $pmBoth -Requested 'com.example.other'))

# pm list packages filters by substring: a leftover androidTest neighbour is not the debug build.
Assert-Equal -Label 'package: a leftover test neighbour is not a debug install' `
    -Expected "$releaseId/only-installed" `
    -Actual (Format-Choice (Select-WearWalkPackage -PmListOutput "package:$releaseId`npackage:$debugId.test"))

$releaseFront = 'mResumedActivity: ActivityRecord{1 u0 com.sza.fastmediasorter/.wear.MainActivity t1}'
$debugFront = 'topResumedActivity=ActivityRecord{2 u0 com.sza.fastmediasorter.debug/com.sza.fastmediasorter.wear.MainActivity t2}'
$debugFocus = 'mCurrentFocus=Window{abc u0 com.sza.fastmediasorter.debug/com.sza.fastmediasorter.wear.MainActivity}'

Assert-Equal -Label 'in front: the release build in front is the release walk' `
    -Expected $true -Actual (Test-WearWalkAppInFront -CurrentOutput $releaseFront -Package $releaseId)

Assert-Equal -Label 'in front: the debug build in front is NOT the release walk - the substring read it as one' `
    -Expected $false -Actual (Test-WearWalkAppInFront -CurrentOutput $debugFront -Package $releaseId)

Assert-Equal -Label 'in front: the debug build in front is the debug walk' `
    -Expected $true -Actual (Test-WearWalkAppInFront -CurrentOutput $debugFront -Package $debugId)

Assert-Equal -Label 'in front: the release build in front is NOT the debug walk' `
    -Expected $false -Actual (Test-WearWalkAppInFront -CurrentOutput $releaseFront -Package $debugId)

Assert-Equal -Label 'in front: the focus-window form is read the same way - debug walk' `
    -Expected $true -Actual (Test-WearWalkAppInFront -CurrentOutput $debugFocus -Package $debugId)

Assert-Equal -Label 'in front: the focus-window form is read the same way - release walk' `
    -Expected $false -Actual (Test-WearWalkAppInFront -CurrentOutput $debugFocus -Package $releaseId)

Assert-Equal -Label 'in front: an unknown current activity is not in front' `
    -Expected $false -Actual (Test-WearWalkAppInFront -CurrentOutput '(unknown)' -Package $releaseId)

Assert-Equal -Label 'in front: an unread current activity is not in front' `
    -Expected $false -Actual (Test-WearWalkAppInFront -CurrentOutput $null -Package $releaseId)

Assert-Equal -Label 'the walk no longer points the wrapper at -Release' `
    -Expected $false -Actual ($walkText -match "'-Release'")

# End to end against the fake watch.
$packageScreens = @{
    home = @{ nodes = @(@{ label = 'Local' }, @{ label = 'Programs' }, @{ label = $russianHint }); taps = @{ Programs = 'apps' } }
    apps = @{ nodes = @(@{ label = 'Calculator' }); taps = @{} }
}

$refused = Invoke-FakeWalk -Screens $packageScreens -Packages @($releaseId, $debugId)
Assert-Equal -Label 'e2e: two builds installed and none named - the walk exits 2' `
    -Expected 2 -Actual $refused.Exit

Assert-Equal -Label 'e2e: the refusal reason names the choice it could not make' `
    -Expected $true -Actual ([bool]($refused.Result -and "$($refused.Result.reason)" -match 'will not guess'))

Assert-Equal -Label 'e2e: the refusal records both installed ids and walks nothing' `
    -Expected '2/' -Actual "$(@($refused.Result.installedPackages).Count)/$($refused.Result.package)"

Assert-Equal -Label 'e2e: the refusal touches nothing on the watch - no journal, no dump, no tap, no launch' `
    -Expected 0 -Actual @($refused.Calls | Where-Object { $_ -match '^(state-begin|uidump|tap-label|tap-id|launch|stop|key)' }).Count

$debugWalk = Invoke-FakeWalk -Screens $packageScreens -Packages @($releaseId, $debugId) -Front $debugId -WalkArgs @('-DebugBuild')
Assert-Equal -Label 'e2e: -DebugBuild walks the debug build and exits 0' -Expected 0 -Actual $debugWalk.Exit

Assert-Equal -Label 'e2e: walk.json names the package, how it was chosen and what else was installed' `
    -Expected "$debugId/debugBuild/2" `
    -Actual "$($debugWalk.Result.package)/$($debugWalk.Result.packageChosenBy)/$(@($debugWalk.Result.installedPackages).Count)"

Assert-Equal -Label 'e2e: the version is read from the debug package, not the store build' `
    -Expected 1 -Actual @($debugWalk.Calls | Where-Object { $_ -eq "shell||dumpsys package $debugId" }).Count

Assert-Equal -Label 'e2e: the version is never read from the release package' `
    -Expected 0 -Actual @($debugWalk.Calls | Where-Object { $_ -eq "shell||dumpsys package $releaseId" }).Count

Assert-Equal -Label 'e2e: the state journal is opened on the debug package' `
    -Expected 1 -Actual @($debugWalk.PackageCalls | Where-Object { $_ -eq "state-begin|$debugId" }).Count

Assert-Equal -Label 'e2e: no verb is ever pointed at the release package in a debug walk' `
    -Expected 0 -Actual @($debugWalk.PackageCalls | Where-Object { $_ -match "\|$([regex]::Escape($releaseId))$" }).Count

$releaseWalk = Invoke-FakeWalk -Screens $packageScreens -Packages @($releaseId, $debugId) -Front $releaseId -WalkArgs @('-Package', $releaseId)
Assert-Equal -Label 'e2e: -Package <release id> walks the release build among two' `
    -Expected "0/$releaseId/package" -Actual "$($releaseWalk.Exit)/$($releaseWalk.Result.package)/$($releaseWalk.Result.packageChosenBy)"

Assert-Equal -Label 'e2e: and the journal follows it' `
    -Expected 1 -Actual @($releaseWalk.PackageCalls | Where-Object { $_ -eq "state-begin|$releaseId" }).Count

$onlyDebug = Invoke-FakeWalk -Screens $packageScreens -Packages @($debugId) -Front $debugId
Assert-Equal -Label 'e2e: a watch with only the debug build is walked without any flag' `
    -Expected "0/$debugId/only-installed" -Actual "$($onlyDebug.Exit)/$($onlyDebug.Result.package)/$($onlyDebug.Result.packageChosenBy)"

$neither = Invoke-FakeWalk -Screens $packageScreens -Packages @()
Assert-Equal -Label 'e2e: a watch with no FastMediaSorter package exits 2' -Expected 2 -Actual $neither.Exit

$absent = Invoke-FakeWalk -Screens $packageScreens -Packages @($releaseId) -WalkArgs @('-DebugBuild')
Assert-Equal -Label 'e2e: -DebugBuild with no debug build installed exits 2' -Expected 2 -Actual $absent.Exit

$conflict = Invoke-FakeWalk -Screens $packageScreens -Packages @($releaseId, $debugId) -WalkArgs @('-DebugBuild', '-Package', $releaseId)
Assert-Equal -Label 'e2e: -DebugBuild together with -Package exits 2' -Expected 2 -Actual $conflict.Exit

# The wrong artifact in front: the relaunch goes to the id being walked, never to the other build.
$wrongFront = Invoke-FakeWalk -Screens $packageScreens -Packages @($releaseId, $debugId) -Front $releaseId -WalkArgs @('-DebugBuild')
Assert-Equal -Label 'e2e: the store build in front of a debug walk is relaunched as the debug build' `
    -Expected $true -Actual (@($wrongFront.PackageCalls | Where-Object { $_ -eq "launch|$debugId" }).Count -ge 1)

Assert-Equal -Label 'e2e: and the store build is never relaunched or stopped' `
    -Expected 0 -Actual @($wrongFront.PackageCalls | Where-Object { $_ -match "^(launch|stop)\|$([regex]::Escape($releaseId))$" }).Count

Write-Host ""
Write-Host "wear-prerelease-walk.tests: $(if ($script:failed -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:passed + $script:failed) skipped=0)"
if ($script:failed -gt 0) { exit 1 }
exit 0
