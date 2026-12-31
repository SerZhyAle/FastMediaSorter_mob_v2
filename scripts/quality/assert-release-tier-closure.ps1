#requires -Version 7.0
<#
.SYNOPSIS
    S4488 / FMSAND-5701: the release pre-flight half of the closure battery - every per-ticket gate,
    at the release tier, over everything that changed since the last release, with per-file pass reuse.

.DESCRIPTION
    Between releases post-change.ps1 runs only the fast tier (checks of 5 s or less, scripts/quality/
    gate-tiers.json), so the slower per-ticket gates - detekt over the module, the script-suite
    regression, the string audits, the contract gates - no longer run once per ticket. They run here,
    once, over the union of the files the release carries, so nothing that ran before is gone from the
    release path. It is the release counterpart of `a.ps1 ff`.

    The changed set is `git diff --name-only <last v* release tag>..HEAD` plus the files the working tree
    still carries, de-duplicated, existing paths only. Only pending (uncached or modified) files are
    split into chunks of at most -ChunkBudget joined characters and run through post-change.ps1 -Tier
    Release -GatesOnly with no -ScopeToFile; -GatesOnly writes no dev-log row and no catalog sync.

    FMSAND-5701 adds per-file pass caching in temp/metrics/release-tier-closure-cache.json keyed by
    schema, BaseRef, resolved base commit, active release campaign id, and a SHA-256 fingerprint of
    all gate scripts, closure scripts, configs, and baselines. A chunk's files are recorded atomically
    only when the chunk exits 0 and post-run file and gate hashes still match pre-run hashes. Outside
    an open release campaign, cached file passes expire after 24 hours.

    FMSAND-5698: a gate whose command line names no file of the chunk judges the whole tree, and it
    used to do so once per chunk (release 52: neuroslop 4 runs 488 s, listener-symmetry 4 runs 183 s,
    detekt 4 runs 119 s). The run opens a replay ledger (FMS_GATE_REPLAY_LEDGER, a file under
    temp/metrics/ removed when the run ends) and names each chunk in FMS_GATE_REPLAY_CHUNK, so a later
    chunk replays the verdict an earlier chunk recorded for the same command
    (scripts/quality/lib/gate-pool.ps1). Every chunk call passes -SkipScriptSuites: the script suites
    of the release diff run in the nightly readiness pass (scripts/release/run-readiness-pass.ps1),
    the owner's choice of 2026-12-17.

    Placement: release scope by Rule 33 (scripts/quality/gate-placement.jsonl); run by
    assert-release-scope-gates.ps1, step 0.4 of /spec-prerelease.

.PARAMETER Gate
    Accepted for the release-scope runner's calling convention; the verdict is the exit code either way.

.PARAMETER Quiet
    Accepted for the same reason; the child's own output is always streamed.

.PARAMETER BaseRef
    Compare against this ref instead of the newest v* release tag.

.PARAMETER NoCache
    Bypass the pass cache and re-check every changed file in the diff.

.PARAMETER CachePath
    Override the pass cache file path (default: temp/metrics/release-tier-closure-cache.json or
    FMS_RELEASE_TIER_CLOSURE_CACHE).

.PARAMETER RepoRoot
    Override the repository root directory (used by hermetic contract tests).

.PARAMETER PostChangeScript
    Override the closure facade script path (used by hermetic contract tests).

.PARAMETER ChunkBudget
    Maximum joined-path character budget per child closure invocation (default: 24000, range 256..30000).

.PARAMETER CampaignId
    Explicit release campaign identifier for cache keying; defaults to the active campaign id outside
    -RepoRoot overrides, or empty string.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-release-tier-closure.ps1

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-release-tier-closure.ps1 -NoCache

.NOTES
    Exit codes (CLAUDE.md Rule 7):
      0  every release-tier gate that applies to the set passed (or was validly cached).
      1  a gate failed in at least one chunk.
      2  could not verify (no release tag/BaseRef, no changed files, missing closure script, or a chunk could not verify).
#>
[CmdletBinding()]
param(
    [switch]$Gate,
    [switch]$Quiet,
    [string]$BaseRef,
    [switch]$NoCache,
    [string]$CachePath,
    [string]$RepoRoot,
    [string]$PostChangeScript,
    [ValidateRange(256, 30000)]
    [int]$ChunkBudget = 24000,
    [string]$CampaignId
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')
. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$root = if ($RepoRoot) {
    (Resolve-Path -LiteralPath $RepoRoot).Path
}
else {
    (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
}

$env:FMS_TIER = 'Release'
Write-CheckSubject ([ordered]@{ scope = 'release-diff'; tier = 'Release'; mode = 'closure-gates' })

$closureScript = if ($PostChangeScript) {
    if ([System.IO.Path]::IsPathRooted($PostChangeScript)) { $PostChangeScript }
    elseif (Test-FmsFileDoPath -LiteralPath $PostChangeScript -PathType Leaf) { (Resolve-Path -LiteralPath $PostChangeScript).Path }
    else { Join-Path $root $PostChangeScript }
}
else {
    Join-Path $root 'scripts/post-change.ps1'
}

if (-not (Test-FmsFileDoPath -LiteralPath $closureScript -PathType Leaf)) {
    Write-Host "assert-release-tier-closure: COULD NOT VERIFY (closure script not found: $closureScript)" -ForegroundColor Red
    exit 2
}

$resolvedCachePath = if ($CachePath) {
    if ([System.IO.Path]::IsPathRooted($CachePath)) { $CachePath } else { Join-Path $root $CachePath }
}
elseif ($env:FMS_RELEASE_TIER_CLOSURE_CACHE) {
    $env:FMS_RELEASE_TIER_CLOSURE_CACHE
}
else {
    Join-Path $root 'temp/metrics/release-tier-closure-cache.json'
}

$resolvedCampaignId = if ($PSBoundParameters.ContainsKey('CampaignId')) {
    $CampaignId
}
elseif ($PSBoundParameters.ContainsKey('RepoRoot')) {
    ''
}
else {
    $id = ''
    $campaignLib = Join-Path $root 'scripts/release/lib/release-campaign.ps1'
    if (Test-FmsFileDoPath -LiteralPath $campaignLib -PathType Leaf) {
        try {
            . $campaignLib
            $openCampaign = Get-ActiveReleaseCampaign
            if ($openCampaign) { $id = [string]$openCampaign.id }
        }
        catch {
            $id = ''
        }
    }
    $id
}

function Get-FileContentStamp {
    param(
        [Parameter(Mandatory)][string]$BaseDir,
        [Parameter(Mandatory)][string]$RelativePath
    )
    $full = if ([System.IO.Path]::IsPathRooted($RelativePath)) { $RelativePath } else { Join-Path $BaseDir $RelativePath }
    if (-not (Test-FmsFileDoPath -LiteralPath $full -PathType Leaf)) { return $null }
    $bytes = (Get-FmsFileDoBytes $full)
    $digest = [System.Security.Cryptography.SHA256]::HashData($bytes)
    return [ordered]@{
        len    = [long]$bytes.Length
        sha256 = [System.Convert]::ToHexString($digest).ToLowerInvariant()
    }
}

function Get-GateScriptsFingerprint {
    param(
        [Parameter(Mandatory)][string]$BaseDir,
        [string]$OverrideClosureScript
    )
    $candidates = [System.Collections.Generic.List[string]]::new()
    $staticRels = @(
        'scripts/post-change.ps1',
        '.sza-profile.json',
        'build.gradle.kts',
        'settings.gradle.kts',
        'gradle.properties',
        'app_v2/build.gradle.kts',
        'wear/build.gradle.kts',
        'scripts/check_strings_localized.ps1',
        'scripts/builders/check-standard-fast.ps1',
        'scripts/docs/stamp-doc-dates.ps1',
        'scripts/devtest/ui-sweep-screens.json',
        'scripts/utils/agent-lock.ps1',
        'scripts/utils/agent-lock-domains.ps1',
        'scripts/utils/gradle-modules.ps1',
        'scripts/utils/list-new-lexemes.ps1',
        'scripts/utils/process-timeout.ps1',
        'scripts/utils/ticket-id-grammar.ps1'
    )
    foreach ($rel in $staticRels) {
        $full = Join-Path $BaseDir $rel
        if (Test-FmsFileDoPath -LiteralPath $full -PathType Leaf) {
            $candidates.Add($full)
        }
    }
    foreach ($dirRel in @('scripts/quality', 'config/detekt')) {
        $dirFull = Join-Path $BaseDir $dirRel
        if (Test-FmsFileDoPath -LiteralPath $dirFull -PathType Container) {
            foreach ($f in (Get-FmsFileDoChildItem -LiteralPath $dirFull -Recurse -File -ErrorAction SilentlyContinue)) {
                $norm = ($f.FullName -replace '\\', '/')
                if ($norm -match '(\.tests/|/tests/)') { continue }
                $candidates.Add($f.FullName)
            }
        }
    }
    if ($OverrideClosureScript -and (Test-FmsFileDoPath -LiteralPath $OverrideClosureScript -PathType Leaf)) {
        $candidates.Add((Resolve-Path -LiteralPath $OverrideClosureScript).Path)
    }

    $baseNorm = ($BaseDir -replace '\\', '/').TrimEnd('/')
    $seen = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::OrdinalIgnoreCase)
    $entries = [System.Collections.Generic.List[string]]::new()
    foreach ($abs in $candidates) {
        $resolvedAbs = (Resolve-Path -LiteralPath $abs).Path
        $normAbs = $resolvedAbs -replace '\\', '/'
        $relKey = if ($normAbs.StartsWith("$baseNorm/", [System.StringComparison]::OrdinalIgnoreCase)) {
            $normAbs.Substring($baseNorm.Length + 1)
        }
        else {
            $normAbs
        }
        if (-not $seen.Add($relKey)) { continue }
        $stamp = Get-FileContentStamp -BaseDir $BaseDir -RelativePath $resolvedAbs
        if ($stamp) {
            $entries.Add(('{0}|{1}|{2}' -f $relKey, $stamp.len, $stamp.sha256))
        }
    }
    $entries.Sort([System.StringComparer]::OrdinalIgnoreCase)
    $payload = [System.Text.Encoding]::UTF8.GetBytes($entries -join "`n")
    return [System.Convert]::ToHexString([System.Security.Cryptography.SHA256]::HashData($payload)).ToLowerInvariant()
}

function Read-ClosurePassCache {
    param([Parameter(Mandatory)][string]$Path)
    if (-not (Test-FmsFileDoPath -LiteralPath $Path -PathType Leaf)) { return $null }
    try {
        return (Get-FmsFileDoContent -LiteralPath $Path -Raw -Encoding UTF8 | ConvertFrom-Json -AsHashtable -ErrorAction Stop)
    }
    catch {
        return $null
    }
}

function Save-ClosurePassCache {
    param(
        [Parameter(Mandatory)][string]$Path,
        [Parameter(Mandatory)][hashtable]$Payload
    )
    try {
        $dir = Split-Path -Parent $Path
        if ($dir -and -not (Test-FmsFileDoPath -LiteralPath $dir)) {
            New-FmsFileDoItem -ItemType Directory -Path $dir -Force | Out-Null
        }
        $tmp = "$Path.$PID.tmp"
        $json = $Payload | ConvertTo-Json -Depth 6
        (Write-FmsFileDoText ($tmp) ($json) ([System.Text.UTF8Encoding]::new($false)))
        Move-FmsFileDoItem -Source $tmp -Destination $Path -Replace -Permanent
    }
    catch {
        Write-Host "assert-release-tier-closure: warning - could not persist cache ($($_.Exception.Message))" -ForegroundColor DarkGray
    }
}

Push-Location $root
try {
    if (-not $BaseRef) {
        $BaseRef = (& git tag --list 'v*' --sort=-creatordate 2>$null | Select-Object -First 1)
    }
    if (-not $BaseRef) {
        Write-Host 'assert-release-tier-closure: COULD NOT VERIFY (no v* release tag to compare against; pass -BaseRef)' -ForegroundColor Red
        exit 2
    }
    $baseCommitRaw = (& git rev-parse "$BaseRef^{commit}" 2>$null)
    if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($baseCommitRaw)) {
        Write-Host "assert-release-tier-closure: COULD NOT VERIFY (cannot resolve BaseRef '$BaseRef')" -ForegroundColor Red
        exit 2
    }
    $baseCommit = "$baseCommitRaw".Trim()

    $committed = @(& git diff --name-only "$BaseRef..HEAD" 2>$null)
    $dirty = @(& git diff --name-only HEAD 2>$null)
    $set = @(
        $committed + $dirty |
            ForEach-Object { ("$_".Trim() -replace '\\', '/') } |
            Where-Object { $_ -and (Test-FmsFileDoPath -LiteralPath (Join-Path $root $_) -PathType Leaf) } |
            Sort-Object -Unique
    )
}
finally { Pop-Location }

if ($set.Count -eq 0) {
    Write-Host "assert-release-tier-closure: COULD NOT VERIFY (no changed file since $BaseRef)" -ForegroundColor Red
    exit 2
}

$overrideClosureForFingerprint = if ($PSBoundParameters.ContainsKey('PostChangeScript')) { $closureScript } else { '' }
$preGateFingerprint = Get-GateScriptsFingerprint -BaseDir $root -OverrideClosureScript $overrideClosureForFingerprint

$fileStamps = @{}
foreach ($path in $set) {
    $stamp = Get-FileContentStamp -BaseDir $root -RelativePath $path
    if (-not $stamp) {
        Write-Host "assert-release-tier-closure: COULD NOT VERIFY (cannot read file '$path')" -ForegroundColor Red
        exit 2
    }
    $fileStamps[$path] = $stamp
}

$bypassCache = [bool]$NoCache -or ($env:FMS_RELEASE_TIER_CLOSURE_NO_CACHE -eq '1')
$activePassed = [ordered]@{}
$reusedFiles = [System.Collections.Generic.List[string]]::new()
$pendingFiles = [System.Collections.Generic.List[string]]::new()

if (-not $bypassCache) {
    $cached = Read-ClosurePassCache -Path $resolvedCachePath
    $cacheValid = $false
    if ($null -ne $cached -and
        $cached.ContainsKey('schema') -and [int]$cached['schema'] -eq 1 -and
        $cached.ContainsKey('baseRef') -and [string]$cached['baseRef'] -eq $BaseRef -and
        $cached.ContainsKey('baseCommit') -and [string]$cached['baseCommit'] -eq $baseCommit -and
        $cached.ContainsKey('campaignId') -and [string]$cached['campaignId'] -eq $resolvedCampaignId -and
        $cached.ContainsKey('gateFingerprint') -and [string]$cached['gateFingerprint'] -eq $preGateFingerprint -and
        $cached.ContainsKey('passedFiles') -and ($cached['passedFiles'] -is [System.Collections.IDictionary])) {
        $cacheValid = $true
    }

    if ($cacheValid) {
        $cachedFiles = $cached['passedFiles']
        $nowUtc = [datetime]::UtcNow
        foreach ($path in $set) {
            $hit = $false
            if ($cachedFiles.Contains($path)) {
                $entry = $cachedFiles[$path]
                $pre = $fileStamps[$path]
                if ($null -ne $entry -and
                    $entry.Contains('len') -and [long]$entry['len'] -eq [long]$pre.len -and
                    $entry.Contains('sha256') -and [string]$entry['sha256'] -eq [string]$pre.sha256) {
                    if ($resolvedCampaignId -ne '') {
                        $hit = $true
                    }
                    elseif ($entry.Contains('passedAtUtc')) {
                        try {
                            $passedAt = [datetime]::Parse([string]$entry['passedAtUtc'], [cultureinfo]::InvariantCulture,
                                [System.Globalization.DateTimeStyles]::AdjustToUniversal -bor [System.Globalization.DateTimeStyles]::AssumeUniversal)
                            $ageHours = ($nowUtc - $passedAt).TotalHours
                            if ($ageHours -ge 0 -and $ageHours -lt 24) {
                                $hit = $true
                            }
                        }
                        catch { $hit = $false }
                    }
                }
            }
            if ($hit) {
                $reusedFiles.Add($path)
                $activePassed[$path] = $cachedFiles[$path]
            }
            else {
                $pendingFiles.Add($path)
            }
        }
    }
    else {
        foreach ($path in $set) { $pendingFiles.Add($path) }
    }
}
else {
    foreach ($path in $set) { $pendingFiles.Add($path) }
}

if ($pendingFiles.Count -eq 0) {
    Write-Host "assert-release-tier-closure: PASS (cached - all $($set.Count) file(s) and gate scripts unchanged; pass -NoCache to force a full run)" -ForegroundColor Green
    exit 0
}

Write-Host "assert-release-tier-closure: $($set.Count) file(s) changed since $BaseRef ($($reusedFiles.Count) cached, $($pendingFiles.Count) to check), judged at the release tier"
# In-process, with the set as an array, is not enough on its own: post-change.ps1 hands the set on to its
# own child gates as ONE comma-joined argument, and a release diff of ~1 600 paths overruns the 32 767-character
# Windows command-line ceiling there - pwsh reports it as "StandardOutputEncoding is only supported when standard
# output is redirected", and the whole closure dies unjudged. Chunking by joined length keeps every child call
# under the ceiling; a scoped gate's verdict over the union equals the union of its per-chunk verdicts.
$chunks = [System.Collections.Generic.List[object]]::new()
$current = [System.Collections.Generic.List[string]]::new()
$currentLength = 0
foreach ($path in $pendingFiles) {
    if ($current.Count -gt 0 -and ($currentLength + $path.Length + 1) -gt $ChunkBudget) {
        $chunks.Add(@($current))
        $current = [System.Collections.Generic.List[string]]::new()
        $currentLength = 0
    }
    $current.Add($path)
    $currentLength += $path.Length + 1
}
if ($current.Count -gt 0) { $chunks.Add(@($current)) }

$codes = [System.Collections.Generic.List[int]]::new()
$replayLedger = Join-Path (Split-Path -Parent $resolvedCachePath) ("release-tier-gate-replay-{0}.jsonl" -f $PID)
$env:FMS_GATE_REPLAY_LEDGER = $replayLedger
try {
for ($i = 0; $i -lt $chunks.Count; $i++) {
    $chunk = @($chunks[$i])
    Write-Host "assert-release-tier-closure: chunk $($i + 1)/$($chunks.Count) - $($chunk.Count) file(s)"
    $env:FMS_GATE_REPLAY_CHUNK = "$($i + 1)/$($chunks.Count)"
    & $closureScript `
        -Files $chunk -Tier Release -GatesOnly -NoReuse -SkipScriptSuites `
        -Target 'release-tier' -Description "release pre-flight chunk $($i + 1)/$($chunks.Count) over $($chunk.Count) of $($pendingFiles.Count) pending ($($set.Count) total) changed file(s) since $BaseRef" `
        -ChangeType Mixed -Module app_v2
    $chunkExit = [int]$LASTEXITCODE
    $codes.Add($chunkExit)

    if ($chunkExit -eq 0) {
        $postGateFingerprint = Get-GateScriptsFingerprint -BaseDir $root -OverrideClosureScript $overrideClosureForFingerprint
        $unchanged = ($postGateFingerprint -eq $preGateFingerprint)
        if ($unchanged) {
            foreach ($p in $chunk) {
                $postStamp = Get-FileContentStamp -BaseDir $root -RelativePath $p
                $preStamp = $fileStamps[$p]
                if ($null -eq $postStamp -or [long]$postStamp.len -ne [long]$preStamp.len -or [string]$postStamp.sha256 -ne [string]$preStamp.sha256) {
                    $unchanged = $false
                    break
                }
            }
        }

        if ($unchanged) {
            $nowIso = [datetime]::UtcNow.ToString('o')
            foreach ($p in $chunk) {
                $activePassed[$p] = [ordered]@{
                    len         = [long]$fileStamps[$p].len
                    sha256      = [string]$fileStamps[$p].sha256
                    passedAtUtc = $nowIso
                }
            }
        }
        else {
            Write-Host "assert-release-tier-closure: chunk $($i + 1)/$($chunks.Count) modified files or gate scripts mid-run; result not cached" -ForegroundColor DarkGray
            foreach ($p in $chunk) {
                if ($activePassed.Contains($p)) { $activePassed.Remove($p) }
            }
        }
    }
    else {
        foreach ($p in $chunk) {
            if ($activePassed.Contains($p)) { $activePassed.Remove($p) }
        }
    }

    Save-ClosurePassCache -Path $resolvedCachePath -Payload ([ordered]@{
        schema          = 1
        baseRef         = $BaseRef
        baseCommit      = $baseCommit
        campaignId      = $resolvedCampaignId
        gateFingerprint = $preGateFingerprint
        updatedAtUtc    = [datetime]::UtcNow.ToString('o')
        passedFiles     = $activePassed
    })
}
}
finally {
    Remove-FmsFileDoItem -Path $replayLedger -Permanent -IgnoreErrors
    Remove-Item Env:FMS_GATE_REPLAY_LEDGER, Env:FMS_GATE_REPLAY_CHUNK -ErrorAction SilentlyContinue
}
Write-Host "assert-release-tier-closure: chunk exits $($codes -join ',')"
# A defect found in any chunk is a definite FAIL; an unverifiable chunk without one leaves the release unjudged.
if ($codes -contains 1) {
    Write-Host "assert-release-tier-closure: FAIL - a chunk found a defect (chunk exits $($codes -join ','))"
    exit 1
}
if (@($codes | Where-Object { $_ -ne 0 }).Count -gt 0) {
    Write-Host "assert-release-tier-closure: COULD NOT VERIFY - a chunk could not be judged (chunk exits $($codes -join ','))"
    exit 2
}
Write-Host 'assert-release-tier-closure: PASS'
exit 0
