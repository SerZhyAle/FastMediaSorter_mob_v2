#requires -Version 7.0
# Exit codes: 0 all cases passed; 1 a case failed.
$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$script = Join-Path $repoRoot 'scripts\quality\remove-ticket-probes.ps1'
$output = (& pwsh -NoProfile -File $script -Id S1060 -WhatIf) -join "`n"
if ($LASTEXITCODE -ne 0) { throw "What-if run failed with $LASTEXITCODE" }
if ($output -notmatch 'remove-ticket-probes: what-if') { throw 'What-if summary was not emitted.' }

# S2925: the remover resolves the repository from its own location, so a copy inside a scratch tree
# rewrites only the fixture below, never the real sources.
$sandbox = Join-Path $repoRoot ("temp/scratch/remove-ticket-probes-test-{0}" -f [guid]::NewGuid().ToString('N'))
try {
    $quality = Join-Path $sandbox 'scripts/quality'
    $utilsDir = Join-Path $sandbox 'scripts/utils'
    $source = Join-Path $sandbox 'app_v2/src/main/java/p'
    New-FmsFileDoItem -ItemType Directory -Force -Path $quality, $utilsDir, $source | Out-Null
    Copy-FmsFileDoItem -Source $script -Destination $quality -Replace -Permanent
    Copy-FmsFileDoItem -Source (Join-Path $repoRoot 'scripts/utils/ticket-id-grammar.ps1') -Destination $utilsDir -Replace -Permanent
    Copy-FmsFileDoItem -Source (Join-Path $repoRoot 'scripts/utils/filedo-cli.ps1') -Destination $utilsDir -Replace -Permanent
    $lf = "package p`n`nimport q.Work`nimport timber.log.Timber`n`nclass A {`n    fun a(x: Int): Int {`n        val y = x + 1`n" +
        "        Timber.d(`"S9999: middle y=`$y`")`n        return y`n    }`n`n    fun b() {`n        work()`n" +
        "        Timber.d(`"S9999: last`")`n    }`n}`n"
    $fixture = Join-Path $source 'A.kt'
    (Write-FmsFileDoText ($fixture) ($lf) ([Text.UTF8Encoding]::new($false)))
    # S3401: a probe that was an effect's only statement takes the effect and its import with it,
    # in the file's own CRLF; an effect with other work keeps its body and its import.
    $crlf = ("package p`n`nimport androidx.compose.runtime.Composable`nimport androidx.compose.runtime.LaunchedEffect`n" +
        "import timber.log.Timber`n`n@Composable`nfun Top() {`n    LaunchedEffect(Unit) {`n        Timber.d(`"S9999: top`")`n" +
        "    }`n`n    Body()`n}`n`n@Composable`nfun Mid(items: List<Int>) {`n    val a = 1`n`n" +
        "    LaunchedEffect(items.size) {`n        Timber.d(`"S9999: mid`")`n    }`n`n    Body(a)`n}`n") -replace "`n", "`r`n"
    $effects = Join-Path $source 'B.kt'
    (Write-FmsFileDoText ($effects) ($crlf) ([Text.UTF8Encoding]::new($false)))
    $kept = "package p`n`nimport androidx.compose.runtime.LaunchedEffect`nimport timber.log.Timber`n`nfun Kept(key: Int) {`n" +
        "    LaunchedEffect(key) {`n        Timber.d(`"S9999: kept`")`n        load(key)`n    }`n    Timber.i(`"permanent`")`n}`n"
    $keptFixture = Join-Path $source 'C.kt'
    (Write-FmsFileDoText ($keptFixture) ($kept) ([Text.UTF8Encoding]::new($false)))
    & pwsh -NoProfile -File (Join-Path $quality 'remove-ticket-probes.ps1') -Id S9999 -Force -BackupDirectory 'bk' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Fixture run failed with $LASTEXITCODE" }
    $after = (Read-FmsFileDoText ($fixture))
    $expected = "package p`n`nimport q.Work`n`nclass A {`n    fun a(x: Int): Int {`n        val y = x + 1`n        return y`n    }`n`n" +
        "    fun b() {`n        work()`n    }`n}`n"
    if ($after.Contains("`r")) { throw 'An LF file gained a carriage return.' }
    if ($after -ne $expected) { throw "Probe lines were not removed whole. Got:`n$after" }
    $effectsAfter = (Read-FmsFileDoText ($effects))
    $effectsExpected = ("package p`n`nimport androidx.compose.runtime.Composable`n`n@Composable`nfun Top() {`n    Body()`n}`n`n" +
        "@Composable`nfun Mid(items: List<Int>) {`n    val a = 1`n`n    Body(a)`n}`n") -replace "`n", "`r`n"
    if ($effectsAfter -ne $effectsExpected) { throw "An emptied effect or its import survived. Got:`n$effectsAfter" }
    $keptAfter = (Read-FmsFileDoText ($keptFixture))
    $keptExpected = "package p`n`nimport androidx.compose.runtime.LaunchedEffect`nimport timber.log.Timber`n`nfun Kept(key: Int) {`n" +
        "    LaunchedEffect(key) {`n        load(key)`n    }`n    Timber.i(`"permanent`")`n}`n"
    if ($keptAfter -ne $keptExpected) { throw "An effect with remaining work was altered. Got:`n$keptAfter" }

    # S4689: migrated profile grammar (FMSAND-NNNN + legacy S####).
    $migratedProfile = @{
        grammar = @{
            ticketIdPattern = '^FMSAND-\d{4}$'
            legacyTicketIdPatterns = @('^S\d{4}$')
        }
    } | ConvertTo-Json -Depth 4
    (Write-FmsFileDoText ((Join-Path $sandbox '.sza-profile.json')) ($migratedProfile) ([Text.UTF8Encoding]::new($false)))
    $migratedKt = Join-Path $source 'D.kt'
    $migratedSrc = "package p`n`nimport timber.log.Timber`n`nfun d() {`n    Timber.d(`"FMSAND-9999: new prefix`")`n    Timber.d(`"S9999: legacy prefix`")`n}`n"
    (Write-FmsFileDoText ($migratedKt) ($migratedSrc) ([Text.UTF8Encoding]::new($false)))
    & pwsh -NoProfile -File (Join-Path $quality 'remove-ticket-probes.ps1') -Id FMSAND-9999 -Force -BackupDirectory 'bk' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Migrated FMSAND-9999 removal failed with $LASTEXITCODE" }
    $afterNewOnly = (Read-FmsFileDoText ($migratedKt))
    $expectedNewOnly = "package p`n`nimport timber.log.Timber`n`nfun d() {`n    Timber.d(`"S9999: legacy prefix`")`n}`n"
    if ($afterNewOnly -ne $expectedNewOnly) { throw "FMSAND-9999 probe was not removed cleanly. Got:`n$afterNewOnly" }
    & pwsh -NoProfile -File (Join-Path $quality 'remove-ticket-probes.ps1') -Id S9999 -Force -BackupDirectory 'bk' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Legacy S9999 removal failed with $LASTEXITCODE" }
    $afterBoth = (Read-FmsFileDoText ($migratedKt))
    $expectedBoth = "package p`n`nfun d() {`n}`n"
    if ($afterBoth -ne $expectedBoth) { throw "Legacy S9999 probe was not removed cleanly under migrated grammar. Got:`n$afterBoth" }
} finally {
    Remove-FmsFileDoItem -Path $sandbox -Permanent -IgnoreErrors
}
Write-Output 'remove-ticket-probes tests: PASS'
