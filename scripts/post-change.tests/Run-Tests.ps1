#requires -Version 7.0
<#
.SYNOPSIS
    Regression tests for post-change gate dispatch and recovery hints.
#>
[CmdletBinding()]
param()

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Remove-FmsFileDoItem -Value Remove-Item }
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..')).Path
$facadePath = Join-Path $repoRoot 'scripts/post-change.ps1'
$hintsPath = Join-Path $repoRoot 'scripts/quality/gate-recovery-hints.psd1'

# S3150: the closure is one surface spread over the facade plus the libraries it dot-sources, each
# extracted when the facade passed the 2000-line ceiling of CLAUDE.md Rule 2 (S3386 added the third).
# Every assertion below is about that surface, so a block moving between the files must not change a
# verdict here; only the two assertions immediately after this one are about the facade FILE, where
# the gate dispatch has to stay, because scripts/quality/assert-gate-placement.ps1 reads it there.
$closureLibraryPaths = @(
    (Join-Path $repoRoot 'scripts/quality/lib/post-change-step-runners.ps1'),
    (Join-Path $repoRoot 'scripts/quality/lib/post-change-changed-set.ps1'),
    (Join-Path $repoRoot 'scripts/quality/lib/post-change-code-lock-release.ps1')
)
foreach ($libraryPath in $closureLibraryPaths) {
    if (-not (Test-FmsFileDoPath -LiteralPath $libraryPath)) {
        throw "Closure library '$libraryPath' is absent; the facade cannot parse without it."
    }
}
$facadeFile = Get-FmsFileDoContent -LiteralPath $facadePath -Raw
foreach ($libraryPath in $closureLibraryPaths) {
    $libraryName = Split-Path -Leaf $libraryPath
    if ($facadeFile -notmatch [regex]::Escape($libraryName)) {
        throw "The facade does not dot-source '$libraryName', so the library is orphaned."
    }
}
$facadeFileLines = (Get-FmsFileDoContent -LiteralPath $facadePath).Count
if ($facadeFileLines -gt 2000) {
    throw "The facade measures $facadeFileLines lines, above the 2000-line ceiling of CLAUDE.md Rule 2."
}
$facade = (@($facadeFile) + @($closureLibraryPaths | ForEach-Object { Get-FmsFileDoContent -LiteralPath $_ -Raw })) -join [Environment]::NewLine

foreach ($removedLabel in @(
    'flavor-flag-gate',
    'public-mutable-flow-gate',
    'deprecated-pm-flags-gate'
)) {
    if ($facade -match ('Invoke-Gate "' + [regex]::Escape($removedLabel) + '"')) {
        throw "Duplicate lexical dispatch '$removedLabel' is present."
    }
}

$neuroslopRoutes = [regex]::Matches($facade, 'Invoke-Gate "neuroslop-gate"').Count
if ($neuroslopRoutes -ne 1) {
    throw "Expected one neuroslop-gate route, got $neuroslopRoutes."
}

# S4269: the ticket-log-audit report must be emitted from inside the gate's action. A Write-Host
# ahead of the gate sits outside Invoke-CapturedAction, so the protocol file kept "FAIL" with no
# finding lines and the reason a closure went red could not be read back.
if ($facade -match 'Write-Host\s+\$ticketLogOutput') {
    throw 'ticket-log-audit prints its report with Write-Host outside the gate action; the protocol file loses the finding lines.'
}
foreach ($ticketLogRoute in @(
    # Other statements may precede the emit inside the action (S4249 pools the elapsed time first);
    # what must hold is that the report is emitted inside the action block at all.
    'Invoke-Gate "ticket-log-audit" \{[^}\r\n]*?if \(\$ticketLogReport\)',
    'Invoke-AdvisoryStep "ticket-log-audit" \{[^}\r\n]*?if \(\$ticketLogReport\)'
)) {
    if ($facade -notmatch $ticketLogRoute) {
        throw "ticket-log-audit does not emit its report inside the gate action: missing /$ticketLogRoute/."
    }
}

# S1939: the document-icon and icon-inventory gates left the per-ticket facade for the
# release-scope runner - their subject is a repository-wide inventory, not the changed file.
# The assertion follows them rather than being deleted: a gate that vanishes from one runner
# and is never picked up by another is exactly the silent hole this suite exists to catch.
foreach ($movedLabel in @('doc-icons-sync-gate', 'icon-inventory-sync-gate', 'device-profile-matrix-gate')) {
    if ($facade -match ([regex]::Escape($movedLabel))) {
        throw "Gate '$movedLabel' moved to the release-scope runner but is still wired in the facade."
    }
}
$releaseRunnerPath = Join-Path $PSScriptRoot '../quality/assert-release-scope-gates.ps1'
if (-not (Test-FmsFileDoPath $releaseRunnerPath)) {
    throw 'Release-scope gate runner is absent; the moved gates run nowhere.'
}
$releaseRunner = Get-FmsFileDoContent -LiteralPath $releaseRunnerPath -Raw
foreach ($movedScript in @('assert-doc-icons-sync.ps1', 'assert-icon-inventory-sync.ps1', 'assert-device-profile-matrix.ps1')) {
    if ($releaseRunner -notmatch [regex]::Escape($movedScript)) {
        throw "Moved gate '$movedScript' is not listed in the release-scope runner."
    }
}

$helpOutput = & pwsh -NoProfile -File $facadePath -? 2>&1 | Out-String
if ($LASTEXITCODE -ne 0 -or $helpOutput -notmatch '-Deleted') {
    throw 'post-change help does not expose the declared-deletion parameter.'
}

$rejectedDeletion = & pwsh -NoProfile -File $facadePath `
    -Deleted 'scripts/post-change.ps1' `
    -Target 'post-change-tests' `
    -Description 'reject an existing declared deletion' `
    -ChangeType Script 2>&1 | Out-String
if ($LASTEXITCODE -ne 2 -or $rejectedDeletion -notmatch 'named as deleted but still on disk') {
    throw 'post-change did not reject an existing path declared as deleted.'
}

if ($facade -notmatch '\$deletedFiles = @\(' -or $facade -notmatch '\$deletedLogEntries = @\(') {
    throw 'post-change does not route an accepted declared deletion into closure bookkeeping.'
}

if ($facade -notmatch '\$catalogChangedFiles = @\(\$changedFiles\) \+ @\(\$deletedFiles\)') {
    throw 'Declared deletions are not included in catalog-sync input.'
}

# S2269: automatic release is intentionally per closure, but it must announce the transition so
# the next phase cannot mistake a green closure for continued ownership of its code domain.
if ($facade -notmatch '\$releasedDomains = @\(') {
    throw 'post-change does not compute which code domains this session actually released.'
}
if ($facade -notmatch 'Before the next repository source, resource, build, or script edit') {
    throw 'post-change does not print the code-lock reacquisition handoff.'
}

$hints = Import-PowerShellDataFile -LiteralPath $hintsPath
$labels = [regex]::Matches($facade, 'Invoke-Gate "([^"]+)"') |
    ForEach-Object { $_.Groups[1].Value } |
    Sort-Object -Unique
$missingHints = @($labels | Where-Object { -not $hints.ContainsKey($_) })
if ($missingHints.Count -gt 0) {
    throw "Missing recovery hint(s): $($missingHints -join ', ')."
}

foreach ($removedLabel in @(
    'flavor-flag-gate',
    'public-mutable-flow-gate',
    'deprecated-pm-flags-gate'
)) {
    if ($hints.ContainsKey($removedLabel)) {
        throw "Removed route '$removedLabel' still has a recovery hint."
    }
}

# S1915 - the resource-link gate. Source assertions first: the gate must stay conditional, must keep
# its named skip branch, and must never reach gradlew directly (CLAUDE.md Rule 23).
if ($facade -notmatch '\$runsResourceLinkGate = \$isResourceChange') {
    throw 'Resource-link classifier is not derived from $isResourceChange.'
}
if ($facade -notmatch '(?s)if \(\$runsResourceLinkGate\) \{.*?Invoke-Gate "resource-link-gate"') {
    throw 'Resource-link gate is missing or not conditional.'
}
if ($facade -notmatch 'Skip-Step "resource-link-gate"') {
    throw 'Resource-link gate has no named skip branch.'
}
if ($facade -notmatch '(?s)Invoke-Gate "resource-link-gate".*?-Mode Resources') {
    throw 'Resource-link gate does not request the resource-processing mode.'
}
$resourceGateBlock = [regex]::Match(
    $facade,
    '(?s)Invoke-Gate "resource-link-gate" \{.*?\r?\n    \}\r?\n').Value
# Assert the extraction found something before asserting anything ABOUT it: an empty string satisfies
# every -notmatch below, so a regex that silently stopped matching would read as a clean gate.
if ([string]::IsNullOrWhiteSpace($resourceGateBlock)) {
    throw 'Could not extract the resource-link gate block - the assertions below would pass vacuously.'
}
if ($resourceGateBlock -match 'gradlew') {
    throw 'Resource-link gate invokes gradlew directly instead of the BUILD.LOCK-taking helper.'
}
if ($resourceGateBlock -notmatch 'if \(\$LASTEXITCODE -ne 0\) \{ return \}') {
    throw 'Resource-link gate does not stop at the first failing flavor, so an earlier red would read as a pass.'
}
# S2121: the module must be DERIVED from the changed paths. Reading -Module is what made a change
# entirely under watchface/ link :app_v2: resources and print PASS.
if ($resourceGateBlock -match '-Module \$Module') {
    throw 'Resource-link gate still passes the declared -Module instead of the module derived from the changed paths.'
}
if ($facade -notmatch '\$resourceLinkResolution = Resolve-GradleModulesForPaths') {
    throw 'Resource-link gate does not resolve its module set from the changed paths.'
}
if ($resourceGateBlock -notmatch 'Unresolved\.Count -gt 0') {
    throw 'Resource-link gate does not refuse a resource path belonging to no registered module.'
}
if ($resourceGateBlock -notmatch 'LinksResources') {
    throw 'Resource-link gate does not skip a module that has no resource-processing task.'
}
# S2123: the build type is per-module too. A hardcoded Debug named a task :benchmark has never had -
# that module's only build types are nonMinifiedRelease and benchmarkRelease - and the gate recorded
# the module as unlinkable rather than the task name as unbuildable.
if ($resourceGateBlock -notmatch 'Get-GradleModuleDefaultBuildType') {
    throw 'Resource-link gate does not take its build type from the registry.'
}
if (([regex]::Matches($resourceGateBlock, '-BuildType')).Count -lt 2) {
    throw 'Resource-link gate does not pass -BuildType on both the flavorless and the per-flavor branch.'
}
# The duplicated flavor table is gone - one registry, read by the builder too.
if ($facade -match 'ResourceLinkFlavors\s*=\s*@\{') {
    throw 'The per-module flavor table is declared in the facade again instead of read from the registry.'
}
if ($facade -notmatch "gradle-modules\.ps1") {
    throw 'The facade does not load the Gradle module registry.'
}

# Behaviour of the variant selector, run from the facade's own function text so a rename or a logic
# change fails here rather than silently selecting the wrong variant.
# S3150: parsed across the facade and its libraries for the same reason the text above is joined -
# a function lives wherever the extraction put it, and the behaviour asserted below is unchanged by
# that. A name defined in none of the three is still a failure.
$closureAsts = @(@($facadePath) + $closureLibraryPaths | ForEach-Object {
        [System.Management.Automation.Language.Parser]::ParseFile($_, [ref]$null, [ref]$null)
    })
function Get-ClosureFunctionAst {
    param([string] $Name)
    foreach ($closureAst in $closureAsts) {
        $found = $closureAst.FindAll(
            {
                param($node)
                $node -is [System.Management.Automation.Language.FunctionDefinitionAst] -and
                $node.Name -eq $Name
            }, $true) | Select-Object -First 1
        if ($found) { return $found }
    }
    return $null
}
$selectorAst = Get-ClosureFunctionAst 'Get-ResourceLinkFlavors'
if (-not $selectorAst) {
    throw 'Get-ResourceLinkFlavors is not defined in the facade or its libraries.'
}

# S2121: the harness loads the real registry instead of stubbing a flavor list. The stub it replaced
# had already drifted - it substituted a flat array where the facade had grown a per-module hashtable,
# so the selector was being exercised in a shape the facade no longer had.
$registryPath = Join-Path $repoRoot 'scripts/utils/gradle-modules.ps1'
$selectorHarness = [scriptblock]::Create(@"
param([string[]] `$normChangedFiles, [string] `$TargetModule)
. '$registryPath'
$($selectorAst.Extent.Text)
Get-ResourceLinkFlavors -TargetModule `$TargetModule
"@)

function Assert-FlavorSelection {
    param(
        [string] $Case,
        [string[]] $ChangedSet,
        [string] $TargetModule,
        [string[]] $Expected
    )
    $actual = @(& $selectorHarness $ChangedSet $TargetModule)
    $actualSorted = ($actual | Sort-Object) -join ','
    $expectedSorted = ($Expected | Sort-Object) -join ','
    if ($actualSorted -ne $expectedSorted) {
        throw "Flavor selection [$Case]: expected '$expectedSorted', got '$actualSorted'."
    }
    if ($actual.Count -ne @($actual | Sort-Object -Unique).Count) {
        throw "Flavor selection [$Case]: returned a duplicate - '$actualSorted'."
    }
}

Assert-FlavorSelection -Case 'kotlin only' -TargetModule 'app_v2' -Expected @('Standard') `
    -ChangedSet @('app_v2/src/main/java/com/sza/fastmediasorter/ui/Foo.kt')
Assert-FlavorSelection -Case 'main layout' -TargetModule 'app_v2' -Expected @('Standard') `
    -ChangedSet @('app_v2/src/main/res/layout/activity_main.xml')
Assert-FlavorSelection -Case 'vr resource' -TargetModule 'app_v2' -Expected @('Standard', 'Vr') `
    -ChangedSet @('app_v2/src/vr/res/values/strings.xml')
Assert-FlavorSelection -Case 'two flavor source sets' -TargetModule 'app_v2' `
    -Expected @('Standard', 'Vr', 'Lite') `
    -ChangedSet @(
        'app_v2/src/vr/res/values/strings.xml',
        'app_v2/src/lite/res/values/strings.xml',
        'app_v2/src/main/res/layout/activity_main.xml')
Assert-FlavorSelection -Case 'repeated flavor source set' -TargetModule 'app_v2' `
    -Expected @('Standard', 'Vr') `
    -ChangedSet @(
        'app_v2/src/vr/res/values/strings.xml',
        'app_v2/src/vr/res/layout/vr_player.xml')
# The watch declares Standard and NoLegal only, and check-standard-fast.ps1 exits 2 on any other
# -Flavor, so a phone flavor path in the set must not leak into a wear invocation.
Assert-FlavorSelection -Case 'wear module' -TargetModule 'wear' -Expected @('Standard') `
    -ChangedSet @('wear/src/main/res/values/strings.xml', 'app_v2/src/vr/res/values/strings.xml')
Assert-FlavorSelection -Case 'wear noLegal source set' -TargetModule 'wear' -Expected @('Standard', 'NoLegal') `
    -ChangedSet @('wear/src/noLegal/res/values/strings.xml')
# S2121: a module with no flavor dimension answers with an EMPTY set, which is what tells the gate to
# invoke the builder without -Flavor and gradle to run :watchface:processDebugResources.
Assert-FlavorSelection -Case 'flavorless module' -TargetModule 'watchface' -Expected @() `
    -ChangedSet @('watchface/src/main/res/values/colors.xml')
# Only THIS module's paths may select a flavor. A set spanning two modules used to offer each of them
# the other's source sets, which is harmless only while the gate runs for one declared module.
Assert-FlavorSelection -Case 'foreign flavor path does not leak in' -TargetModule 'app_v2' `
    -Expected @('Standard') `
    -ChangedSet @('app_v2/src/main/res/values/colors.xml', 'wear/src/noLegal/res/values/strings.xml')

# S2416 - Get-RoomRowsForChangedFiles must report "no database touched" as ZERO rows. It used to
# `return ,$matched.ToArray()`, and the comma is only correct for an UNWRAPPED caller: both call
# sites wrap in @(), which turns the empty result into a one-element array whose single element is
# the empty array. So a docs-only closure scored Count 1, ran the androidTest compile gate on a set
# carrying no .kt at all, and then threw on `$_.Module` under StrictMode - a PowerShell trace instead
# of a verdict, which is exactly the "found a defect" / "did not look" confusion the facade keeps
# exit 2 for. Asserted behaviourally rather than by matching the return statement, because the
# defect is a PAIRING of the return shape with the call site: either half can be rewritten and the
# bug returns only when both line up again.
$roomRegistryPath = Join-Path $repoRoot 'scripts/quality/lib/room-databases.ps1'
function Get-FacadeFunctionText {
    param([string] $Name)
    $ast = Get-ClosureFunctionAst $Name
    if (-not $ast) { throw "$Name is not defined in the facade or its libraries." }
    return $ast.Extent.Text
}

$roomRowHarness = [scriptblock]::Create(@"
param([string[]] `$normChangedFiles, [string[]] `$Fields)
Set-StrictMode -Version Latest
. '$roomRegistryPath'
`$roomDatabaseRows = @(Get-RoomDatabaseRegistry -RepoRoot '$repoRoot')
$(Get-FacadeFunctionText 'Test-PathUnderDir')
$(Get-FacadeFunctionText 'Get-RoomRowsForChangedFiles')
Get-RoomRowsForChangedFiles -Fields `$Fields
"@)

function Assert-RoomRows {
    param(
        [string] $Case,
        [string[]] $ChangedSet,
        [string[]] $Fields,
        [string[]] $ExpectedKeys
    )
    $rows = @(& $roomRowHarness $ChangedSet $Fields)
    if ($rows.Count -ne $ExpectedKeys.Count) {
        throw "Room rows [$Case]: expected $($ExpectedKeys.Count) row(s), got $($rows.Count)."
    }
    # The defect surfaced as a property access, not as a wrong count: the phantom element is an
    # Object[], so reading a property on it throws. Touch the property on every returned row.
    #
    # S2835: the property read is Key, not Module. A row is a DATABASE, and Module stopped naming one
    # the day S2829 gave the watch three of them sharing a directory - by that field the suite could
    # not tell "three databases matched" from "one database emitted three times", so a registry the
    # consumers were happy with read as a regression on every closure whose set held post-change.ps1.
    $actual = @($rows | ForEach-Object { $_.Key } | Sort-Object)
    $expected = @($ExpectedKeys | Sort-Object)
    if (($actual -join ',') -ne ($expected -join ',')) {
        throw "Room rows [$Case]: expected key(s) '$($expected -join ',')', got '$($actual -join ',')'."
    }
}

$roomAndroidTestFields = @('AndroidTestDir', 'MigrationDir')
$roomContractFields = @('MigrationDir', 'SchemaDir', 'RegistrationFile')

# Set size is irrelevant to the match - asserted at one and at three files because the ticket that
# opened this recorded a size-dependent symptom that direct measurement refuted.
$wearKeys = @('wear-voice-note', 'wear-heart-rate', 'wear-blood-pressure')

Assert-RoomRows -Case 'docs-only, one file' -Fields $roomAndroidTestFields -ExpectedKeys @() `
    -ChangedSet @('PLAN/S2416_post-change-crashes-empty-room-row-set.md')
Assert-RoomRows -Case 'docs-only, three files' -Fields $roomAndroidTestFields -ExpectedKeys @() `
    -ChangedSet @('PLAN/a.md', 'PLAN/b.md', 'PLAN/c.md')
Assert-RoomRows -Case 'docs-only, contract fields' -Fields $roomContractFields -ExpectedKeys @() `
    -ChangedSet @('PLAN/a.md', 'PLAN/b.md', 'PLAN/c.md')
# A Kotlin change that touches no registered database is still zero rows - the gate is keyed on the
# database directories, not on the file extension.
Assert-RoomRows -Case 'kotlin outside any database' -Fields $roomContractFields -ExpectedKeys @() `
    -ChangedSet @('app_v2/src/main/java/com/sza/fastmediasorter/ui/Foo.kt')
# The positive cases: the fix must not have bought a clean skip by never matching anything.
Assert-RoomRows -Case 'phone database source' -Fields $roomContractFields -ExpectedKeys @('app_v2') `
    -ChangedSet @('app_v2/src/main/java/com/sza/fastmediasorter/data/local/db/AppDatabase.kt')
Assert-RoomRows -Case 'phone registration file' -Fields $roomContractFields -ExpectedKeys @('app_v2') `
    -ChangedSet @('app_v2/src/main/java/com/sza/fastmediasorter/core/di/DatabaseModule.kt')
# One instrumented directory, three databases behind it: every wear row comes back, once each.
Assert-RoomRows -Case 'wear androidTest' -Fields $roomAndroidTestFields -ExpectedKeys $wearKeys `
    -ChangedSet @('wear/src/androidTest/java/com/sza/fastmediasorter/wear/data/db/WearDbTest.kt')
# Both modules in one set must come back as DISTINCT rows - the shape the caller relies on to name
# the module it is about to judge (S2355). The wear source sits in the MigrationDir all three watch
# databases share, so it carries all three.
Assert-RoomRows -Case 'both databases' -Fields $roomContractFields -ExpectedKeys (@('app_v2') + $wearKeys) `
    -ChangedSet @(
        'app_v2/schemas/com.sza.fastmediasorter.data.local.db.AppDatabase/1.json',
        'wear/src/main/java/com/sza/fastmediasorter/wear/data/db/WearVoiceNoteDatabase.kt')
# A database row must be reported ONCE even when several of its paths are in the set.
Assert-RoomRows -Case 'one database, many paths' -Fields $roomContractFields -ExpectedKeys @('app_v2') `
    -ChangedSet @(
        'app_v2/src/main/java/com/sza/fastmediasorter/data/local/db/AppDatabase.kt',
        'app_v2/src/main/java/com/sza/fastmediasorter/core/di/DatabaseModule.kt',
        'app_v2/schemas/com.sza.fastmediasorter.data.local.db.AppDatabase/1.json')
# S2835, the symmetric half of the case above: several databases sharing ONE directory are each
# reported once. Stated as its own case because the suite could not express it while rows were
# named by Module - three watch databases and one emitted three times read identically there, and
# the count mismatch that produced coloured every closure whose set held post-change.ps1.
Assert-RoomRows -Case 'many databases, one shared path' -Fields $roomAndroidTestFields -ExpectedKeys $wearKeys `
    -ChangedSet @('wear/src/androidTest/java/com/sza/fastmediasorter/wear/data/db/WearVoiceNoteDatabaseMigrationChainTest.kt')

# Both call sites must keep wrapping in @(): the function emits rows one at a time, so an unwrapped
# single match binds a bare row and `.Count` on it reads 1 for a hashtable-like object by accident.
foreach ($roomCallSite in @(
        '\$roomAndroidTestRows = @\(Get-RoomRowsForChangedFiles ',
        '\$runsMigrationContractGates = @\(Get-RoomRowsForChangedFiles ')) {
    if ($facade -notmatch $roomCallSite) {
        throw "A Get-RoomRowsForChangedFiles call site no longer wraps the call in @(): /$roomCallSite/."
    }
}

# S2069: an app_v2-only gate must be decided by WHERE the change is, not only by its ChangeType.
# A wear-only set used to fire the focus-highlight gate, which can read nothing but app_v2, and the
# closure was failed by another session's in-flight app_v2 edit. The trigger expressions are lifted
# out of the facade text rather than restated, so rewording one of them fails here instead of
# quietly widening the gate back to every module.
$triggerHarnessPrelude = @'
param([string[]] $Set, [bool] $IsResourceChange)
$normChangedFiles = @($Set | ForEach-Object { ($_ -replace '\\', '/') -replace '^\./', '' })
$isResourceChange = $IsResourceChange
function Test-AnyChangedFile([string]$Pattern) {
    foreach ($candidate in $normChangedFiles) {
        if ($candidate -match $Pattern) { return $true }
    }
    return $false
}
'@

function Get-TriggerHarness {
    param([string] $VariableName)
    # The assignment may wrap onto continuation lines; take everything up to the next comment or
    # top-level assignment.
    $match = [regex]::Match(
        $facade,
        '(?m)^\$' + [regex]::Escape($VariableName) + '\s*=(?<body>(?:.*)(?:\r?\n[ \t]+.*)*)')
    if (-not $match.Success) {
        throw "Trigger '$VariableName' is not assigned at the top level of the facade."
    }
    $expression = '$' + $VariableName + ' =' + $match.Groups['body'].Value
    return [scriptblock]::Create($triggerHarnessPrelude + "`n" + $expression + "`n" + '[bool]$' + $VariableName)
}

function Assert-Trigger {
    param(
        [string] $VariableName,
        [string] $Case,
        [string[]] $ChangedSet,
        [bool] $IsResourceChange = $true,
        [bool] $Expected
    )
    $harness = Get-TriggerHarness -VariableName $VariableName
    $actual = [bool](& $harness $ChangedSet $IsResourceChange)
    if ($actual -ne $Expected) {
        throw "Trigger $VariableName [$Case]: expected $Expected, got $actual."
    }
}

# The nine-file wear set from the S2069 repro: five drawables, a colors.xml, two Kotlin files and a
# test. Not one of them is readable by an app_v2-rooted gate.
$wearOnlySet = @(
    'wear/src/main/res/drawable/ic_a.xml',
    'wear/src/main/res/drawable/ic_b.xml',
    'wear/src/main/res/values/colors.xml',
    'wear/src/main/java/com/sza/fastmediasorter/wear/ui/Screen.kt',
    'wear/src/test/java/com/sza/fastmediasorter/wear/ScreenTest.kt')

Assert-Trigger -VariableName 'runsFocusHighlightGate' -Case 'wear-only resource set' `
    -Expected $false -ChangedSet $wearOnlySet
Assert-Trigger -VariableName 'runsFocusHighlightGate' -Case 'app_v2 layout' `
    -Expected $true -ChangedSet @('app_v2/src/main/res/layout/activity_main.xml')
# The MaterialCardView half of the gate reads every XML under app_v2/src, so a non-layout app_v2
# resource must still fire it - narrowing to layout dirs alone would switch that half off.
Assert-Trigger -VariableName 'runsFocusHighlightGate' -Case 'app_v2 non-layout resource' `
    -Expected $true -ChangedSet @('app_v2/src/main/res/values/colors.xml')
Assert-Trigger -VariableName 'runsFocusHighlightGate' -Case 'mixed wear and app_v2' `
    -Expected $true -ChangedSet ($wearOnlySet + 'app_v2/src/main/res/layout/activity_main.xml')
Assert-Trigger -VariableName 'runsFocusHighlightGate' -Case 'app_v2 layout under a non-resource ChangeType' `
    -Expected $false -IsResourceChange $false -ChangedSet @('app_v2/src/main/res/layout/activity_main.xml')

# Same asymmetry, found by the S2069 sweep and reachable today: the watch module has a manifest.
Assert-Trigger -VariableName 'runsOrientationFeatureGate' -Case 'wear manifest' `
    -Expected $false -ChangedSet @('wear/src/main/AndroidManifest.xml')
Assert-Trigger -VariableName 'runsOrientationFeatureGate' -Case 'app_v2 manifest' `
    -Expected $true -ChangedSet @('app_v2/src/main/AndroidManifest.xml')
Assert-Trigger -VariableName 'runsOrientationFeatureGate' -Case 'app_v2 flavor manifest' `
    -Expected $true -ChangedSet @('app_v2/src/vr/AndroidManifest.xml')
Assert-Trigger -VariableName 'runsOrientationLayoutPairingGate' -Case 'wear manifest' `
    -Expected $false -ChangedSet @('wear/src/main/AndroidManifest.xml')
Assert-Trigger -VariableName 'runsOrientationLayoutPairingGate' -Case 'app_v2 manifest' `
    -Expected $true -ChangedSet @('app_v2/src/main/AndroidManifest.xml')
Assert-Trigger -VariableName 'runsOrientationLayoutPairingGate' -Case 'app_v2 landscape layout' `
    -Expected $true -ChangedSet @('app_v2/src/main/res/layout-land/activity_main.xml')

# S3517: the hyphen was outside the suffix class, so a translated guide alone never fired the gate.
Assert-Trigger -VariableName 'runsHowToPathGate' -Case 'translated HOW_TO' `
    -Expected $true -ChangedSet @('docs/HOW_TO-ru.md')
Assert-Trigger -VariableName 'runsHowToPathGate' -Case 'docs/howto scenario' `
    -Expected $true -ChangedSet @('docs/howto/scenario-home-cinema-uk.md')
Assert-Trigger -VariableName 'runsHowToPathGate' -Case 'the gate script' `
    -Expected $true -ChangedSet @('scripts/quality/assert-howto-settings-paths.ps1')
Assert-Trigger -VariableName 'runsHowToPathGate' -Case 'unrelated doc' `
    -Expected $false -ChangedSet @('docs/ARCHITECTURE.md')

# A gate has to RECEIVE the changed set, not merely be reached: without -ChangedFiles it re-counts
# the whole tree and -ScopeToFile means nothing to it. S2326 moved the argument vectors out of the
# call sites and into the pool-start blocks, so the assertion follows the variable the call site
# names rather than reading the block - a form the next refactor cannot make pass vacuously.
foreach ($scopedGate in @('focus-highlight-gate', 'neuroslop-gate', 'rtl-layout-attrs-gate', 'listener-symmetry-gate')) {
    $callSitePattern = 'Invoke-Gate "{0}" \{{ Invoke-GateChild @(\w+) \}}' -f [regex]::Escape($scopedGate)
    $callSite = [regex]::Match($facade, $callSitePattern)
    if (-not $callSite.Success) {
        throw "Could not find the $scopedGate call site - the assertion below would pass vacuously."
    }
    $argvName = $callSite.Groups[1].Value
    $argvPattern = '(?s)\$' + [regex]::Escape($argvName) + ' = @\(.*?\r?\n(if \(\$ScopeToFile[^\r\n]*\r?\n)?'
    $argvBlock = [regex]::Match($facade, $argvPattern).Value
    if ($argvBlock -notmatch 'if \(\$ScopeToFile.*-ChangedFiles') {
        throw "$scopedGate does not forward the changed set under -ScopeToFile (argument vector $argvName)."
    }
}

# S2703 - an undeclared switch. Without [CmdletBinding()] PowerShell binds one into $args instead of
# refusing it, so `-DryRun` used to run a full closure - gates, dev-log row and all - under a flag the
# caller believed suppressed every write. The failure is silent by construction: the facade prints a
# clean PASS and its only trace is the journal row, which is why the assertion has to live here.
$changelogPath = Join-Path $repoRoot 'dev/CHANGELOG.md'
# S3022: the refusal used to be judged by the file's byte LENGTH before and after, which measures
# every session's closures as well as this one - a sibling appending a row in that window failed
# this suite over a refusal that worked perfectly. The subject is what THIS call would have
# written, so the assertion asks for that row by its own target and reads nothing else.
$refusedTarget = "post-change-tests-s3022-$([Guid]::NewGuid().ToString().Substring(0, 8))"
function Test-RefusedRowPresent {
    if (-not (Test-FmsFileDoPath -LiteralPath $changelogPath)) { return $false }
    $needle = '`' + $refusedTarget + '`'
    foreach ($line in @(Read-FmsFileDoLines ($changelogPath))) {
        if ($line.Contains($needle)) { return $true }
    }
    return $false
}

$refusedUnknown = & pwsh -NoProfile -File $facadePath `
    -File 'scripts/post-change.ps1' `
    -Target $refusedTarget `
    -Description 'reject an undeclared switch' `
    -ChangeType Script -DryRun 2>&1 | Out-String
if ($LASTEXITCODE -ne 2) {
    throw "post-change accepted an undeclared switch (-DryRun): exit $LASTEXITCODE, expected 2."
}
if ($refusedUnknown -notmatch 'unrecognized argument' -or $refusedUnknown -notmatch 'DryRun') {
    throw 'post-change refused an undeclared switch without naming it.'
}

if (Test-RefusedRowPresent) {
    throw "A refused post-change run wrote its row to dev/CHANGELOG.md (target '$refusedTarget')."
}

# S3151 - the quiet output shape. A clean closure prints no per-gate line and names its protocol
# file only when something is worth reading; a FAIL line and its details always reach the console
# (S1338). Driven through the facade's own function text in a child process, so no real closure
# writes a changelog row.
if ($facade -notmatch '\[switch\]\$ShowPasses') { throw 'post-change does not declare -ShowPasses.' }
if ($facade -notmatch 'FMS_POSTCHANGE_VERBOSE') { throw 'post-change does not honour FMS_POSTCHANGE_VERBOSE.' }
if ($facade -notmatch 'post-change: PASS \(\$resolvedChangeType, \$elapsedMs ms, \$\(\$script:PassedCount\) passed, ') {
    throw 'The clean PASS verdict does not carry the passed and skipped counts.'
}
if ($facade -notmatch '(?s)function Test-FatalFindings \{.*?Write-ProtocolPointer.*?exit 1') {
    throw 'A failed closure does not name its protocol file.'
}
$consoleInit = @([regex]::Matches($facade, '(?m)^\$script:Console\w+ = .*$') | ForEach-Object { $_.Value })
if ($consoleInit.Count -ne 3) { throw "Expected three console-routing assignments, got $($consoleInit.Count)." }

$quietDir = Join-Path $repoRoot 'temp/S3151/post-change-quiet-tests'
New-FmsFileDoItem -ItemType Directory -Force -Path $quietDir | Out-Null
$quietHarnessPath = Join-Path $quietDir 'harness.ps1'
@"
param([string] `$ProtocolPath, [switch] `$ShowPasses, [switch] `$Fail)
Set-StrictMode -Version Latest
`$ShowSkips = `$false
function Write-GateTelemetryRecord { param(`$Runner, `$Gate, `$Status, `$ExitCode, `$ElapsedMs) }
# The lifted functions call the facade's file helpers, which their library loads and this harness must too.
. '$repoRoot/scripts/utils/filedo-guard.ps1'
. '$repoRoot/scripts/utils/filedo-cli.ps1'
$($consoleInit -join "`n")
`$script:PassedCount = 0
`$script:ProtocolPath = `$ProtocolPath
$(Get-FacadeFunctionText 'Write-ProtocolLine')
$(Get-FacadeFunctionText 'Write-ProtocolPointer')
$(Get-FacadeFunctionText 'Write-StepResult')
`$script:CaptureLines = [System.Collections.Generic.List[string]]::new()
$(Get-FacadeFunctionText 'Invoke-CapturedAction')
$(Get-FacadeFunctionText 'Write-CapturedOutput')
Invoke-CapturedAction { Write-Host 'child report line' }
Write-StepResult -Label 'gate-a' -Status PASS -ElapsedMs 5
Write-StepResult -Label 'gate-b' -Status PASS -ElapsedMs 6
Write-StepResult -Label 'step-c' -Status SKIP -ElapsedMs 0 -Details 'not applicable'
if (`$Fail) {
    Write-CapturedOutput
    Write-StepResult -Label 'gate-d' -Status FAIL -ElapsedMs 7 -Details 'File.kt:12 finding' -ExitCode 1
    Write-ProtocolPointer
}
"@ | Set-FmsFileDoContent -LiteralPath $quietHarnessPath -Encoding utf8

function Invoke-QuietHarness {
    param([string] $Case, [string[]] $Extra)
    $protocol = Join-Path $quietDir "$Case.log"
    Remove-FmsFileDoItem -Path $protocol -Permanent -IgnoreErrors
    $env:FMS_POSTCHANGE_VERBOSE = $null
    $out = & pwsh -NoProfile -File $quietHarnessPath -ProtocolPath $protocol @Extra *>&1 | Out-String
    $lines = if (Test-FmsFileDoPath -LiteralPath $protocol) { @(Get-FmsFileDoContent -LiteralPath $protocol) } else { @() }
    return [pscustomobject]@{ Console = $out; Protocol = $lines }
}

$quiet = Invoke-QuietHarness -Case 'clean' -Extra @()
if ($quiet.Console.Trim()) { throw "A clean run printed per-gate lines: '$($quiet.Console.Trim())'." }
if ($quiet.Protocol.Count -ne 4) { throw "A clean run's protocol holds $($quiet.Protocol.Count) line(s), expected the child report plus one per step (4)." }
if ($facade -notmatch '(?s)function Invoke-Gate\(.*?Invoke-CapturedAction \$Action') { throw 'Invoke-Gate does not capture its child output.' }
if ($facade -notmatch '(?s)function Stop-ClosureOnQueuedBuild.*?\[Console\]::Out\.WriteLine') {
    throw 'The queued-build exit writes through Write-Host, which a captured action swallows.'
}

$failed = Invoke-QuietHarness -Case 'fail' -Extra @('-Fail')
if ($failed.Console -notmatch '\[gate-d\] FAIL' -or $failed.Console -notmatch 'File\.kt:12 finding') {
    throw 'A FAIL line or its details did not reach the console.'
}
if ($failed.Console -match '\[gate-a\] PASS') { throw 'A failing run printed a PASS line without -ShowPasses.' }
if ($failed.Console -notmatch 'child report line') { throw "A failing step did not print its child's report." }
if ($failed.Console -notmatch 'protocol: ') { throw 'A failing run did not name its protocol file.' }

$loud = Invoke-QuietHarness -Case 'showpasses' -Extra @('-ShowPasses')
if ($loud.Console -notmatch '\[gate-a\] PASS' -or $loud.Console -notmatch '\[gate-b\] PASS') {
    throw '-ShowPasses did not restore the per-gate PASS lines.'
}
Remove-FmsFileDoItem -Path $quietDir -Permanent -IgnoreErrors

# --- S3301: the closure ledger -----------------------------------------------------------------
# The facade may now report a verdict it did not earn, so what has to be proved is the opposite of
# the usual gate test: not that reuse happens, but that it refuses to happen on any difference.
$ledgerPath = Join-Path $repoRoot 'scripts/quality/lib/post-change-closure-ledger.ps1'
if (-not (Test-FmsFileDoPath -LiteralPath $ledgerPath)) { throw "The closure ledger '$ledgerPath' is absent." }
if ($facadeFile -notmatch 'post-change-closure-ledger\.ps1') {
    throw 'The facade does not dot-source the closure ledger, so the library is orphaned.'
}

$runnersSource = Get-FmsFileDoContent -LiteralPath (Join-Path $repoRoot 'scripts/quality/lib/post-change-step-runners.ps1') -Raw
foreach ($wrapper in @('Invoke-Gate', 'Invoke-AdvisoryStep', 'Invoke-FixedInputGate')) {
    # The tier skip (`{ return }`) comes first since S4488, so the reuse check is looked for among the
    # wrapper's opening lines rather than before the first closing brace.
    if ($runnersSource -notmatch "(?s)function $wrapper\([^)]*\)\s*\{(?:(?!\nfunction ).){0,600}?ClosureReuseActive") {
        throw "$wrapper does not short-circuit on an active reuse, so the batch still runs."
    }
}
$poolSource = Get-FmsFileDoContent -LiteralPath (Join-Path $repoRoot 'scripts/quality/lib/gate-pool.ps1') -Raw
if ($poolSource -notmatch '(?s)function Start-PooledGate\s*\{[^}]*ClosureReuseActive') {
    throw 'Start-PooledGate does not honour an active reuse, so pooled gates still run in threads.'
}
# Condition 2: a run that ended with an advisory finding must leave no record behind.
if ($facadeFile -notmatch '(?s)Send-PostChangeChatVerdict -Verdict "PASS, \$elapsedMs ms".*?Add-ClosureLedgerRecord') {
    throw 'The ledger record is not written from the clean-PASS branch alone.'
}

$ledgerDir = Join-Path $repoRoot 'temp/S3301/ledger-tests'
Remove-FmsFileDoItem -Path $ledgerDir -Permanent -IgnoreErrors
New-FmsFileDoItem -ItemType Directory -Force -Path $ledgerDir | Out-Null
. $ledgerPath
$ledgerJournal = Join-Path $ledgerDir 'closures.jsonl'
function Get-ClosureLedgerPath { return $ledgerJournal }

$fileA = Join-Path $ledgerDir 'a.txt'
$fileB = Join-Path $ledgerDir 'b.txt'
Set-FmsFileDoContent -LiteralPath $fileA -Value 'alpha' -Encoding utf8 -NoNewline
Set-FmsFileDoContent -LiteralPath $fileB -Value 'beta' -Encoding utf8 -NoNewline

$env:FMS_POSTCHANGE_NO_REUSE = $null
$pairPrint = Get-ClosureFingerprint -RepositoryRoot $ledgerDir -Changed @('a.txt', 'b.txt') -ChangeType 'Doc' -Module 'app_v2' -Scoped $true
if ($pairPrint.files.Count -ne 2) { throw 'The fingerprint did not stamp both files of the set.' }
Add-ClosureLedgerRecord -Target 'S9901' -Fingerprint $pairPrint -RunId 'testrun00001' -ElapsedMs 1234 -Protocol 'none'

$sameSet = Get-ClosureFingerprint -RepositoryRoot $ledgerDir -Changed @('a.txt', 'b.txt') -ChangeType 'Doc' -Module 'app_v2' -Scoped $true
if (-not (Find-ReusableClosure -Target 'S9901' -Fingerprint $sameSet)) {
    throw 'An unchanged set under the same ticket did not match its own record.'
}
$subset = Get-ClosureFingerprint -RepositoryRoot $ledgerDir -Changed @('a.txt') -ChangeType 'Doc' -Module 'app_v2' -Scoped $true
if (-not (Find-ReusableClosure -Target 'S9901' -Fingerprint $subset)) {
    throw 'A subset of an already-judged set did not match; condition 5 rejects what it should accept.'
}
if (Find-ReusableClosure -Target 'S9902' -Fingerprint $sameSet) {
    throw 'A record written under one ticket was reused under another.'
}
$otherType = Get-ClosureFingerprint -RepositoryRoot $ledgerDir -Changed @('a.txt', 'b.txt') -ChangeType 'Mixed' -Module 'app_v2' -Scoped $true
if (Find-ReusableClosure -Target 'S9901' -Fingerprint $otherType) { throw 'A different ChangeType was reused.' }
$unscoped = Get-ClosureFingerprint -RepositoryRoot $ledgerDir -Changed @('a.txt', 'b.txt') -ChangeType 'Doc' -Module 'app_v2' -Scoped $false
if (Find-ReusableClosure -Target 'S9901' -Fingerprint $unscoped) { throw 'A different -ScopeToFile mode was reused.' }

Set-FmsFileDoContent -LiteralPath $fileB -Value 'beta!' -Encoding utf8 -NoNewline
$changedSet = Get-ClosureFingerprint -RepositoryRoot $ledgerDir -Changed @('a.txt', 'b.txt') -ChangeType 'Doc' -Module 'app_v2' -Scoped $true
if (Find-ReusableClosure -Target 'S9901' -Fingerprint $changedSet) {
    throw 'One changed byte in the set still matched the record.'
}
$widerSet = Get-ClosureFingerprint -RepositoryRoot $ledgerDir -Changed @('a.txt', 'closures.jsonl') -ChangeType 'Doc' -Module 'app_v2' -Scoped $true
if (Find-ReusableClosure -Target 'S9901' -Fingerprint $widerSet) {
    throw 'A set carrying a file the record never saw was reused.'
}

$env:FMS_POSTCHANGE_NO_REUSE = '1'
if (Find-ReusableClosure -Target 'S9901' -Fingerprint $subset) { throw 'FMS_POSTCHANGE_NO_REUSE did not suppress the lookup.' }
Add-ClosureLedgerRecord -Target 'S9903' -Fingerprint $subset -RunId 'testrun00002' -ElapsedMs 1 -Protocol 'none'
$env:FMS_POSTCHANGE_NO_REUSE = $null
if (Find-ReusableClosure -Target 'S9903' -Fingerprint $subset) { throw 'A record was written while reuse was disabled.' }

$env:FMS_POSTCHANGE_REUSE_WINDOW_MIN = '0'
if ((Get-ClosureLedgerWindowMinutes) -ne $script:ClosureLedgerDefaultWindowMinutes) {
    throw 'A non-positive window override was accepted instead of falling back to the default.'
}
$env:FMS_POSTCHANGE_REUSE_WINDOW_MIN = $null
Remove-FmsFileDoItem -Path $ledgerDir -Permanent -IgnoreErrors

# --- S4056: CHECK-VERDICT 0.11 rules 5 and 14 - the barrier's precedence and its last line -------
# Driven through the real runners library in a child process: two gates whose children exit with
# the given codes, then the barrier. The verdict must be the last stdout line and must rank FAIL
# above COULD NOT VERIFY; a child 4 reads as 2 and a code outside 0-4 as FAIL.
$barrierDir = Join-Path $repoRoot 'temp/S4056/post-change-barrier-tests'
New-FmsFileDoItem -ItemType Directory -Force -Path $barrierDir | Out-Null
$barrierHarness = Join-Path $barrierDir 'harness.ps1'
@"
param([int] `$First, [int] `$Second)
`$root = '$repoRoot'
`$ShowPasses = `$false
`$ShowSkips = `$false
`$resolvedChangeType = 'Script'
function Write-GateTelemetryRecord { param(`$Runner, `$Gate, `$Status, `$ExitCode, `$ElapsedMs) }
. (Join-Path `$root 'scripts/quality/lib/post-change-step-runners.ps1')
# The runners consult the tier library since S4488; at the Release tier every harness gate runs, so the
# barrier is what is judged here, not the tier.
. (Join-Path `$root 'scripts/quality/lib/gate-tier.ps1')
`$script:ActiveTier = 'Release'
function Send-PostChangeChatVerdict { param(`$Verdict) }
`$script:ProtocolPath = Join-Path '$barrierDir' ('protocol-' + `$PID + '.log')
Invoke-Gate 'gate-x' { `$global:LASTEXITCODE = `$First }
Invoke-Gate 'gate-y' { `$global:LASTEXITCODE = `$Second }
Test-FatalFindings
Write-Host 'post-change: PASS (harness)'
exit 0
"@ | Set-FmsFileDoContent -LiteralPath $barrierHarness -Encoding utf8

function Assert-Barrier([string]$Case, [int]$First, [int]$Second, [int]$ExpectedExit, [string]$ExpectedLast) {
    $env:FMS_POSTCHANGE_VERBOSE = $null
    $out = @(& pwsh -NoProfile -File $barrierHarness -First $First -Second $Second 6>&1 2>$null | ForEach-Object { "$_" })
    $code = $LASTEXITCODE
    $last = @($out | Where-Object { $_.Trim() }) | Select-Object -Last 1
    if ($code -ne $ExpectedExit) { throw "S4056 barrier '$Case': expected exit $ExpectedExit, got $code. Output: $($out -join ' | ')" }
    if ($last -ne $ExpectedLast) { throw "S4056 barrier '$Case': last line '$last', expected '$ExpectedLast'." }
}
Assert-Barrier 'all pass' 0 0 0 'post-change: PASS (harness)'
Assert-Barrier 'one unverified' 2 0 2 'post-change: COULD NOT VERIFY (1 gate(s): gate-x; Script)'
Assert-Barrier 'queued reads as unverified' 4 0 2 'post-change: COULD NOT VERIFY (1 gate(s): gate-x; Script)'
Assert-Barrier 'fail outranks unverified' 2 1 1 'post-change: FAIL (1 gate(s): gate-y; 1 not verified: gate-x; Script)'
Assert-Barrier 'unknown code reads as fail' 7 0 1 'post-change: FAIL (1 gate(s): gate-x; Script)'

# --- S4130: CHECK-VERDICT 0.12 item A - a child that exits 0 under NOT APPLICABLE ----------------
# Counted with the skipped, never the passed, through both wrappers that read a child's exit 0.
$naHarness = Join-Path $barrierDir 'na-harness.ps1'
@"
`$root = '$repoRoot'
`$ShowPasses = `$false
`$ShowSkips = `$false
`$resolvedChangeType = 'Script'
function Write-GateTelemetryRecord { param(`$Runner, `$Gate, `$Status, `$ExitCode, `$ElapsedMs) }
. (Join-Path `$root 'scripts/quality/lib/post-change-step-runners.ps1')
# The runners consult the tier library since S4488; at the Release tier every harness gate runs, so the
# barrier is what is judged here, not the tier.
. (Join-Path `$root 'scripts/quality/lib/gate-tier.ps1')
`$script:ActiveTier = 'Release'
function Send-PostChangeChatVerdict { param(`$Verdict) }
`$script:ProtocolPath = Join-Path '$barrierDir' ('protocol-' + `$PID + '.log')
Invoke-Gate 'gate-na' { Write-Host 'gate-na: NOT APPLICABLE (-Module app_v2)'; `$global:LASTEXITCODE = 0 }
Invoke-AdvisoryStep 'advisory-na' { Write-Host 'advisory-na: NOT APPLICABLE (runtime)'; `$global:LASTEXITCODE = 0 }
Invoke-Gate 'gate-lowercase' { Write-Host ('gate-lowercase: not' + ' applicable - prose'); `$global:LASTEXITCODE = 0 }
Invoke-Gate 'gate-pass' { Write-Host 'gate-pass: PASS'; `$global:LASTEXITCODE = 0 }
Test-FatalFindings
Write-Host ("counts: passed=`$(`$script:PassedCount) skipped=`$(`$script:SkippedSteps.Count) na=`$(`$script:NotApplicableCount)")
exit 0
"@ | Set-FmsFileDoContent -LiteralPath $naHarness -Encoding utf8
$naOut = @(& pwsh -NoProfile -File $naHarness 6>&1 2>$null | ForEach-Object { "$_" })
$naLast = @($naOut | Where-Object { $_.Trim() }) | Select-Object -Last 1
if ($LASTEXITCODE -ne 0) { throw "S4130 not-applicable harness: expected exit 0, got $LASTEXITCODE. Output: $($naOut -join ' | ')" }
# The lowercase prose line is not the closed-set word, so that child stays a pass.
if ($naLast -ne 'counts: passed=2 skipped=2 na=2') {
    throw "S4130 not-applicable harness: '$naLast', expected 'counts: passed=2 skipped=2 na=2'."
}
$facadeText = Get-FmsFileDoContent -LiteralPath (Join-Path $repoRoot 'scripts/post-change.ps1') -Raw
if ($facadeText -notmatch 'PassedCount -eq 0 -and \$script:NotApplicableCount -gt 0' -or
    $facadeText -notmatch 'post-change: NOT APPLICABLE \(') {
    throw 'S4130: post-change.ps1 no longer answers NOT APPLICABLE when no step passed and one answered it.'
}

# --- S5228: a closure that stopped short names the sources the format pass already rewrote --------
$rewriteHarness = Join-Path $barrierDir 'rewrite-harness.ps1'
$rewriteVerdict = Join-Path $barrierDir 'fix-verdict.json'
@"
param([string] `$VerdictJson)
`$root = '$repoRoot'
`$ShowPasses = `$false
`$ShowSkips = `$false
`$resolvedChangeType = 'Kotlin'
function Write-GateTelemetryRecord { param(`$Runner, `$Gate, `$Status, `$ExitCode, `$ElapsedMs) }
. (Join-Path `$root 'scripts/quality/lib/post-change-step-runners.ps1')
. (Join-Path `$root 'scripts/quality/lib/gate-tier.ps1')
`$script:ActiveTier = 'Release'
function Send-PostChangeChatVerdict { param(`$Verdict) }
`$script:ProtocolPath = Join-Path '$barrierDir' ('protocol-' + `$PID + '.log')
Set-Content -LiteralPath '$rewriteVerdict' -Value `$VerdictJson -Encoding utf8
Write-Host "clean=`$(Read-DetektFixVerdict '$rewriteVerdict')"
Write-Host "consumed=`$(-not (Test-Path -LiteralPath '$rewriteVerdict'))"
Invoke-Gate 'gate-x' { `$global:LASTEXITCODE = 1 }
Test-FatalFindings
"@ | Set-FmsFileDoContent -LiteralPath $rewriteHarness -Encoding utf8

function Invoke-RewriteHarness([string]$VerdictJson) {
    $env:FMS_POSTCHANGE_VERBOSE = $null
    return @(& pwsh -NoProfile -File $rewriteHarness -VerdictJson $VerdictJson 6>&1 2>$null | ForEach-Object { "$_" }) -join "`n"
}
$rewroteOut = Invoke-RewriteHarness '{"status":"corrected","rewritten":["app_v2/src/main/java/Rewritten.kt"]}'
if ($rewroteOut -match 'Nothing was written') { throw "S5228: a run that rewrote a source still says nothing was written: $rewroteOut" }
if ($rewroteOut -notmatch 'already rewrote 1 source file\(s\): app_v2/src/main/java/Rewritten\.kt') {
    throw "S5228: the rewritten source is not named: $rewroteOut"
}
if ($rewroteOut -notmatch 'clean=False' -or $rewroteOut -notmatch 'consumed=True') {
    throw "S5228: a corrected verdict was read as clean or left on disk: $rewroteOut"
}
$untouchedOut = Invoke-RewriteHarness '{"status":"clean","rewritten":[]}'
if ($untouchedOut -notmatch 'Nothing was written: no changelog row, no catalog sync\.' -or $untouchedOut -notmatch 'clean=True') {
    throw "S5228: a run that rewrote nothing lost its plain statement: $untouchedOut"
}
if ($facadeText -notmatch 'Read-DetektFixVerdict \$detektFixVerdictPath' -or $facadeText -match 'Write-Host "\s*Nothing was written') {
    throw 'S5228: post-change.ps1 no longer reads the fix verdict through the library, or claims by literal that nothing was written.'
}
Remove-FmsFileDoItem -Path $barrierDir -Permanent -IgnoreErrors

# --- FMSAND-6122: hermetic tests for post-change-code-lock-release.ps1 (CANONR-1471) ------------
$lockReleaseDir = Join-Path $repoRoot 'temp/FMSAND-6122/lock-release-tests'
Remove-FmsFileDoItem -Path $lockReleaseDir -Permanent -IgnoreErrors
New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $lockReleaseDir 'scripts/utils') | Out-Null
$realAgentLock = Join-Path $repoRoot 'scripts/utils/agent-lock.ps1'
$realReleaseLib = Join-Path $repoRoot 'scripts/quality/lib/post-change-code-lock-release.ps1'
@"
. '$realAgentLock'
function Get-AgentSessionId { return `$script:mockSession }
function Get-AgentLockLegacyName {
    param([string]`$Name)
    if (`$Name -like 'Code.*') { return 'Code' }
    return `$null
}
function Resolve-AgentLockDomains {
    param([string]`$Name)
    if (`$Name -eq 'Code') { return @('Code.Phone', 'Code.Wear', 'Code.Scripts') }
    return @(`$Name)
}
function Resolve-CodeDomainsForPaths {
    param([string[]]`$Path)
    return @(`$script:mockDerivedDomains)
}
function Get-AgentLockStatus {
    param([string]`$Name)
    if (`$script:mockLocks.ContainsKey(`$Name)) {
        `$entry = `$script:mockLocks[`$Name]
        return [pscustomobject]@{
            Exists = `$true; Stale = [bool]`$entry.Stale
            SessionId = [string]`$entry.SessionId; Reason = [string]`$entry.Reason
            Path = "mock://`$Name"
        }
    }
    return [pscustomobject]@{ Exists = `$false; Stale = `$false; SessionId = ''; Reason = ''; Path = "mock://`$Name" }
}
function Exit-AgentLockDomain {
    param([string]`$Name, [string]`$Reason = '')
    if (-not `$script:mockLocks.ContainsKey(`$Name)) { return }
    `$entry = `$script:mockLocks[`$Name]
    `$sameSession = [string]`$entry.SessionId -eq `$script:mockSession
    `$sameReason = Test-AgentLockSameReason -Reason `$Reason -OtherReason `$entry.Reason
    if (`$entry.Stale -or (`$sameSession -and `$sameReason)) {
        `$null = `$script:mockLocks.Remove(`$Name)
    }
}
function Send-AgentChatMessage { param(`$Kind, `$Domains, `$Note) return `$null }
"@ | Set-FmsFileDoContent -LiteralPath (Join-Path $lockReleaseDir 'scripts/utils/agent-lock.ps1') -Encoding utf8

$lockReleaseHarness = Join-Path $lockReleaseDir 'harness.ps1'
@"
param([string]`$Case)
Set-StrictMode -Version Latest
`$ErrorActionPreference = 'Stop'
`$root = '$lockReleaseDir'
`$changedFiles = @('scripts/a.ps1')
`$deletedFiles = @()
`$script:mockSession = 'sess-1'
`$script:mockDerivedDomains = @('Code.Scripts')
`$script:mockLocks = @{}
`$LockReason = ''
`$Target = ''
switch (`$Case) {
    'explicit' {
        `$LockReason = 'FMSAND-6122: edit'
        `$Target = 'FMSAND-6122'
        `$script:mockLocks['Code.Scripts'] = @{ SessionId = 'sess-1'; Reason = 'FMSAND-6122: edit'; Stale = `$false }
        `$script:mockLocks['Code.Phone']   = @{ SessionId = 'sess-1'; Reason = 'FMSAND-6130: sibling'; Stale = `$false }
    }
    'target-two-reasons' {
        `$Target = 'FMSAND-6122'
        `$script:mockLocks['Code.Scripts'] = @{ SessionId = 'sess-1'; Reason = 'FMSAND-6122: edit'; Stale = `$false }
        `$script:mockLocks['Code.Phone']   = @{ SessionId = 'sess-1'; Reason = 'FMSAND-6130: sibling'; Stale = `$false }
    }
    'sole-sibling-phone' {
        `$Target = 'FMSAND-6122'
        `$script:mockLocks['Code.Phone'] = @{ SessionId = 'sess-1'; Reason = 'FMSAND-6130: sibling'; Stale = `$false }
    }
    'sole-sibling-scripts' {
        `$Target = 'FMSAND-6122'
        `$script:mockLocks['Code.Scripts'] = @{ SessionId = 'sess-1'; Reason = 'FMSAND-6130: sibling'; Stale = `$false }
    }
    'ambiguous-target' {
        `$Target = 'FMSAND-6122'
        `$script:mockLocks['Code.Scripts'] = @{ SessionId = 'sess-1'; Reason = 'FMSAND-6122 phase 1'; Stale = `$false }
        `$script:mockLocks['Code.Phone']   = @{ SessionId = 'sess-1'; Reason = 'FMSAND-6122 phase 2'; Stale = `$false }
    }
    'single-reason-multi-domain' {
        `$Target = 'FMSAND-6122'
        `$script:mockLocks['Code.Scripts'] = @{ SessionId = 'sess-1'; Reason = 'FMSAND-6122: edit'; Stale = `$false }
        `$script:mockLocks['Code.Phone']   = @{ SessionId = 'sess-1'; Reason = 'FMSAND-6122: edit'; Stale = `$false }
    }
}
. '$realReleaseLib'
Exit-AcquiredCodeDomains
`$remaining = @(`$script:mockLocks.Keys | Sort-Object) -join ','
Write-Output "REMAINING=`$remaining"
"@ | Set-FmsFileDoContent -LiteralPath $lockReleaseHarness -Encoding utf8

function Assert-LockReleaseCase([string]$Case, [string]$ExpectedRemaining, [string]$MustContain = '') {
    $out = @(& pwsh -NoProfile -File $lockReleaseHarness -Case $Case 6>&1 2>$null | ForEach-Object { "$_" })
    if ($LASTEXITCODE -ne 0) {
        throw "FMSAND-6122 lock-release '$Case': expected exit 0, got $LASTEXITCODE. Output: $($out -join ' | ')"
    }
    $text = $out -join "`n"
    $remLine = @($out | Where-Object { $_ -like 'REMAINING=*' }) | Select-Object -Last 1
    if ($remLine -ne "REMAINING=$ExpectedRemaining") {
        throw "FMSAND-6122 lock-release '$Case': expected 'REMAINING=$ExpectedRemaining', got '$remLine'. Output: $text"
    }
    if ($MustContain -and $text -notmatch $MustContain) {
        throw "FMSAND-6122 lock-release '$Case': output missing /$MustContain/. Output: $text"
    }
}

Assert-LockReleaseCase 'explicit' 'Code.Phone'
Assert-LockReleaseCase 'target-two-reasons' 'Code.Phone'
Assert-LockReleaseCase 'sole-sibling-phone' 'Code.Phone'
Assert-LockReleaseCase 'sole-sibling-scripts' 'Code.Scripts'
Assert-LockReleaseCase 'ambiguous-target' 'Code.Phone,Code.Scripts' 'exit-code-lock\.ps1.*-Reason'
Assert-LockReleaseCase 'single-reason-multi-domain' ''
Remove-FmsFileDoItem -Path $lockReleaseDir -Permanent -IgnoreErrors

Write-Output "post-change tests: PASS ($($labels.Count) routed labels with hints)"
