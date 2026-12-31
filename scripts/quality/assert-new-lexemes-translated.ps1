#requires -Version 7.0
<#
.SYNOPSIS
    Gate: no new UI string reaches a release untranslated (S1627).

.DESCRIPTION
    The app declares thirteen interface locales. Three are authored by the owner and must stay
    complete; the other ten are machine-translated in bulk and are allowed to lag - but only until
    the release. This gate is where "allowed to lag" ends: it refuses while any string added since
    the rule was introduced is missing from a declared locale.

    "Missing" covers a reworded string, not only an absent key: a locale holding the key against a
    superseded English source is reported too (S1824, provenance in locale-source-fingerprints.json).
    That case is invisible to the eye - all thirteen files carry the key and look filled in - so the
    registry is the only thing standing between a re-worded label and shipping the old sentence in
    ten languages.

    It owns no logic of its own. scripts/utils/list-new-lexemes.ps1 computes the set and writes the
    file the translator takes; this gate turns that command's exit 3 into a release blocker and
    prints what to do about it. Keeping the producer separate is what lets the same set be reported
    without blocking at ticket-closure time (post-change.ps1) and blocked here, from one definition.

    Placed at the pre-release stage rather than at the ticket that adds the string, by the owner's
    decision of 2026-08-14 (strategic ADR-2): nothing ships between releases, so translating each
    key the day it is written buys the user nothing and costs ten translations per ticket, while one
    batch per release costs one round trip.

    The two repair routes it names are both cheap and neither needs a human translator:
      - the bulk round trip, for any number of keys at once;
      - set-android-string.ps1 -Translations, when the values are already known.

.PARAMETER Module
    Module path relative to repo root. Default app_v2.

.PARAMETER SourceSet
    Gradle source sets to check. Default main,vr,noLegal.

.PARAMETER BaselinePath
    Identity list of gaps that predate the rule. Default scripts/quality/locale-untranslated-baseline.txt.
    Its absence is exit 2, not exit 1 - a missing baseline means the gate cannot tell old from new,
    which is "could not verify", never "found a defect".

.PARAMETER FingerprintsPath
    Translation provenance registry. Default scripts/quality/locale-source-fingerprints.json.
    A registry declaring an identity schema below v2 is exit 2, not exit 1 - see S1858.

.PARAMETER OutDir
    Where the producer writes the translator-ready files. Default temp/S1627/<module>.

.PARAMETER Quiet
    Print the expected/actual summary line only.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-new-lexemes-translated.ps1

.OUTPUTS
    Exit codes:
      0 - every string reaches all thirteen declared locales, or its gap predates the rule.
      1 - new untranslated strings exist; the release is blocked until they are translated.
      2 - the gate cannot verify: the producer is missing, the baseline is missing, or the
          fingerprint registry predates the per-module identity split (S1858) and must be migrated.
#>
[CmdletBinding()]
param(
    [string]$Module = 'app_v2',
    [string[]]$SourceSet = @('main', 'vr', 'noLegal'),
    [string]$BaselinePath,
    [string]$FingerprintsPath,
    [string]$OutDir,
    [switch]$Quiet
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
. (Join-Path $repoRoot 'scripts/quality/lib/locale-fingerprints.ps1')
$SourceSet = @($SourceSet | ForEach-Object { $_ -split ',' } | Where-Object { $_ } | ForEach-Object { $_.Trim() })

if (-not $OutDir) { $OutDir = Join-Path $repoRoot "temp/S1627/$Module" }
if (-not $BaselinePath) { $BaselinePath = Join-Path $repoRoot 'scripts/quality/locale-untranslated-baseline.txt' }
if (-not $FingerprintsPath) { $FingerprintsPath = Join-Path $repoRoot 'scripts/quality/locale-source-fingerprints.json' }

# A pre-S1858 registry keys provenance without a module segment, so app_v2 and wear share one slot
# and the loser of the last import is reported untranslated. Reading it as if it were namespaced
# produces that same false report with nothing to explain it - refuse instead of guessing.
$registryVersion = Get-LocaleFingerprintsSchemaVersion -Path $FingerprintsPath
if ($registryVersion -lt 2) {
    $msg = "assert-new-lexemes-translated: fingerprint registry at $FingerprintsPath declares identity schema v$registryVersion, but this gate reads v2 (module-qualified, S1858) - cannot verify. Migrate it: pwsh -NoProfile -File scripts/quality/migrate-locale-fingerprints-module.ps1"
    Write-Error $msg -ErrorAction Continue
    Write-Host 'assert-new-lexemes-translated: COULD NOT VERIFY (the fingerprint registry is older than the identity schema this gate reads)'
    exit 2
}

$producer = Join-Path $repoRoot 'scripts/utils/list-new-lexemes.ps1'
if (-not (Test-FmsFileDoPath -LiteralPath $producer)) {
    $msg = "assert-new-lexemes-translated: producer not found at $producer - cannot verify."
    Write-Error $msg -ErrorAction Continue
    Write-Host 'assert-new-lexemes-translated: COULD NOT VERIFY (the producer was not found)'
    exit 2
}
if (-not (Test-FmsFileDoPath -LiteralPath $BaselinePath)) {
    $msg = "assert-new-lexemes-translated: baseline not found at $BaselinePath - cannot tell a new gap from one that predates the rule. Regenerate it per its header comment."
    Write-Error $msg -ErrorAction Continue
    Write-Host 'assert-new-lexemes-translated: COULD NOT VERIFY (the baseline was not found)'
    exit 2
}

& pwsh -NoProfile -File $producer -Module $Module -SourceSet ($SourceSet -join ',') -BaselinePath $BaselinePath -FingerprintsPath $FingerprintsPath -OutDir $OutDir -Quiet | Out-Null
$producerExit = $LASTEXITCODE

if ($producerExit -eq 1) {
    $msg = 'assert-new-lexemes-translated: list-new-lexemes.ps1 could not read the corpus (exit 1) - cannot verify.'
    Write-Error $msg -ErrorAction Continue
    Write-Host 'assert-new-lexemes-translated: COULD NOT VERIFY (list-new-lexemes.ps1 could not read the corpus)'
    exit 2
}

if ($producerExit -eq 0) {
    Write-Host 'assert-new-lexemes-translated: expected: 0 | actual: 0 untranslated new string(s).'
    Write-Host 'assert-new-lexemes-translated: PASS (0 untranslated new string(s))'
    exit 0
}

$indexPath = Join-Path $OutDir 'new_lexemes_index.jsonl'
$textPath = Join-Path $OutDir 'new_lexemes_en.txt'
if (-not (Test-FmsFileDoPath -LiteralPath $indexPath)) {
    $msg = "assert-new-lexemes-translated: the producer reported new strings but wrote no sidecar at $indexPath - cannot verify."
    Write-Error $msg -ErrorAction Continue
    Write-Host 'assert-new-lexemes-translated: COULD NOT VERIFY (the producer wrote no sidecar)'
    exit 2
}

$records = @(Get-FmsFileDoContent -LiteralPath $indexPath -Encoding UTF8 | Where-Object { $_ } | ForEach-Object { $_ | ConvertFrom-Json })
$keys = @($records | ForEach-Object { Get-LocaleUnitId -Module $Module -Set $_.set -File $_.file -Key $_.key } | Select-Object -Unique)

if (-not $Quiet) {
    Write-Host ''
    Write-Host "assert-new-lexemes-translated: $($keys.Count) new string(s) do not reach every declared locale."
    Write-Host @'
  Why this refuses here and not at the authoring call (S2517 moved this off the rules page): the
  authoring call and the ticket close only NAME what is missing, because a surface and its authored
  locales (en/ru/uk) move in one edit while the rest of the declared thirteen fan out at the release
  boundary. This gate is that boundary. The ruling is the owner's, 2026-08-14 (S1627 ADR-2), and
  until 2026-08-28 it contradicted canon invariant 17, which now reads "every authored locale".
'@
    foreach ($key in ($keys | Select-Object -First 20)) { Write-Host "  $key" }
    if ($keys.Count -gt 20) { Write-Host "  .. and $($keys.Count - 20) more - see $indexPath" }
    Write-Host ''
    Write-Host 'Two ways to clear this, neither needing a human translator:'
    Write-Host "  1. Bulk round trip - hand $textPath to the external translation service, then:"
    Write-Host '     pwsh -NoProfile -File scripts/utils/locale-bulk-import.ps1 -TextPath <returned file>'
    Write-Host '  2. Values already known - pass them per key:'
    Write-Host "     pwsh -NoProfile -File scripts/utils/set-android-string.ps1 -Action set -Key <key> -Locale <tag> -Value '<text>'"
    Write-Host ''
}

$summary = "assert-new-lexemes-translated: expected: 0 | actual: $($keys.Count) untranslated new string(s) - the release is blocked until they are translated."
Write-Host $summary
Write-Host "assert-new-lexemes-translated: FAIL ($($keys.Count) untranslated new string(s))"
exit 1
