#requires -Version 7.0
<#
.SYNOPSIS
    Write a dated promotion checkpoint file from GitHub repository, release and traffic counters (S1268 step 0.2).

.DESCRIPTION
    Manual tool: run by an agent or the owner when a promotion checkpoint is due; no gate or build invokes it.
    Collects repository metadata (stars, forks, open issues, description, homepage, topics, license,
    usesCustomOpenGraphImage), release counts and asset download sums (excluding .sha256 checksum files),
    and repository traffic (views, clones, referrers - marked unavailable when GitHub returns 403/404)
    from `gh api` or a pre-saved JSON fixture (`-InputJson`), and writes `<OutDir>/<Date>.md`.

.PARAMETER Repo
    GitHub repository in `<owner>/<name>` form. Defaults to `SerZhyAle/FastMediaSorter_mob_v2`.

.PARAMETER OutDir
    Directory where `<Date>.md` is written. Defaults to `temp/S1268/checkpoints`.

.PARAMETER Date
    Checkpoint date stamp (`yyyy-MM-dd`). Defaults to today's UTC date.

.PARAMETER InputJson
    Optional path to a JSON fixture matching the combined snapshot structure (`repo`, `usesCustomOpenGraphImage`,
    `releases`, `views`, `clones`, `referrers`) for offline validation without calling `gh`.

.EXAMPLE
    pwsh -NoProfile -File scripts/site/record-promotion-checkpoint.ps1 -WhatIf

.EXAMPLE
    pwsh -NoProfile -File scripts/site/record-promotion-checkpoint.ps1 -InputJson temp/S1268/fixture.json -OutDir temp/S1268/checkpoints

.NOTES
    Exit codes:
      0  checkpoint written (or -WhatIf printed target path)
      1  failed to write or validate the checkpoint output
      2  could not verify: missing `gh` CLI (without -InputJson), invalid arguments, or unreadable -InputJson
#>
[CmdletBinding(SupportsShouldProcess)]
param(
    [string] $Repo = 'SerZhyAle/FastMediaSorter_mob_v2',
    [string] $OutDir = 'temp/S1268/checkpoints',
    [string] $Date = (Get-Date).ToUniversalTime().ToString('yyyy-MM-dd'),
    [string] $InputJson,
    [string] $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

$ErrorActionPreference = 'Stop'

function Stop-Checkpoint([string]$Message, [int]$Code) {
    Write-Error "record-promotion-checkpoint: $Message" -ErrorAction Continue
    exit $Code
}

if ($Repo -notmatch '^[^/\s]+/[^/\s]+$') { Stop-Checkpoint "Repo '$Repo' must be <owner>/<name>" 2 }
if ($Date -notmatch '^\d{4}-\d{2}-\d{2}$') { Stop-Checkpoint "Date '$Date' must be yyyy-MM-dd" 2 }

$outDirFull = if ([IO.Path]::IsPathRooted($OutDir)) { $OutDir } else { Join-Path $RepoRoot $OutDir }
$outFile = Join-Path $outDirFull "$Date.md"

function Invoke-GhJson {
    param([Parameter(Mandatory)][string[]]$Args, [switch]$AllowUnavailable)
    $raw = & gh @Args 2>&1
    $code = $LASTEXITCODE
    if ($code -ne 0) {
        if ($AllowUnavailable) { return $null }
        Stop-Checkpoint "gh $($Args -join ' ') exited $code`: $($raw -join ' ')" 2
    }
    try {
        return (($raw -join "`n") | ConvertFrom-Json)
    } catch {
        if ($AllowUnavailable) { return $null }
        Stop-Checkpoint "invalid JSON from gh $($Args -join ' '): $($_.Exception.Message)" 2
    }
}

$repoObj = $null
$customOg = 'unknown'
$releases = @()
$views = $null
$clones = $null
$referrers = $null

if ($InputJson) {
    $fixturePath = if ([IO.Path]::IsPathRooted($InputJson)) { $InputJson } else { Join-Path $RepoRoot $InputJson }
    if (-not (Test-FmsFileDoPath -LiteralPath $fixturePath -PathType Leaf)) { Stop-Checkpoint "InputJson not found: $fixturePath" 2 }
    try {
        $snap = (Read-FmsFileDoText ($fixturePath) ([Text.Encoding]::UTF8)) | ConvertFrom-Json
    } catch {
        Stop-Checkpoint "InputJson unreadable: $($_.Exception.Message)" 2
    }
    $repoObj = $snap.repo
    if ($null -ne $snap.usesCustomOpenGraphImage) { $customOg = [string]([bool]$snap.usesCustomOpenGraphImage).ToString().ToLowerInvariant() }
    if ($null -ne $snap.releases) { $releases = @($snap.releases) }
    $views = $snap.views
    $clones = $snap.clones
    $referrers = $snap.referrers
} else {
    if (-not (Find-FmsFileDoProgram gh -ErrorAction SilentlyContinue)) {
        Stop-Checkpoint 'gh CLI is not installed or not on PATH (pass -InputJson for offline mode)' 2
    }
    $repoObj = Invoke-GhJson -Args @('api', "repos/$Repo")
    $parts = $Repo -split '/', 2
    $gql = Invoke-GhJson -AllowUnavailable -Args @(
        'api', 'graphql',
        '-f', "query=query { repository(owner: `"$($parts[0])`", name: `"$($parts[1])`") { usesCustomOpenGraphImage } }"
    )
    if ($gql -and $gql.data -and $gql.data.repository) {
        $customOg = ([bool]$gql.data.repository.usesCustomOpenGraphImage).ToString().ToLowerInvariant()
    }
    $relPage = 1
    $relList = [System.Collections.Generic.List[object]]::new()
    while ($relPage -le 10) {
        $chunk = Invoke-GhJson -Args @('api', "repos/$Repo/releases?per_page=100&page=$relPage")
        $items = @($chunk)
        foreach ($r in $items) { $relList.Add($r) }
        if ($items.Count -lt 100) { break }
        $relPage++
    }
    $releases = @($relList)
    $views = Invoke-GhJson -AllowUnavailable -Args @('api', "repos/$Repo/traffic/views")
    $clones = Invoke-GhJson -AllowUnavailable -Args @('api', "repos/$Repo/traffic/clones")
    $referrers = Invoke-GhJson -AllowUnavailable -Args @('api', "repos/$Repo/traffic/popular/referrers")
}

$totalDownloads = 0L
$publishedReleases = @($releases | Where-Object { -not $_.draft })
foreach ($rel in $publishedReleases) {
    foreach ($asset in @($rel.assets)) {
        if ($asset.name -match '\.sha256$') { continue }
        $totalDownloads += [int64]$asset.download_count
    }
}
$latest = $publishedReleases | Sort-Object published_at -Descending | Select-Object -First 1
$latestSummary = if ($latest) {
    $latestAssets = @($latest.assets | Where-Object { $_.name -notmatch '\.sha256$' })
    $latestDl = ($latestAssets | Measure-Object -Property download_count -Sum).Sum
    if ($null -eq $latestDl) { $latestDl = 0 }
    "$($latest.tag_name) ($($latest.published_at)): $($latestAssets.Count) non-checksum asset(s), $latestDl download(s)"
} else {
    'none'
}

$topicsList = if ($repoObj.topics -and @($repoObj.topics).Count -gt 0) { (@($repoObj.topics) -join ', ') } else { 'none' }
$licenseId = if ($repoObj.license -and $repoObj.license.spdx_id) { $repoObj.license.spdx_id } else { 'NONE' }

$viewsLine = if ($views) { "$($views.count) views ($($views.uniques) unique)" } else { 'unavailable (requires push scope or offline)' }
$clonesLine = if ($clones) { "$($clones.count) clones ($($clones.uniques) unique)" } else { 'unavailable (requires push scope or offline)' }
$refLines = if ($referrers -and @($referrers).Count -gt 0) {
    @($referrers | ForEach-Object { "- $($_.referrer): $($_.count) ($($_.uniques) unique)" })
} elseif ($null -ne $referrers) {
    @('- none')
} else {
    @('- unavailable (requires push scope or offline)')
}

$lines = [System.Collections.Generic.List[string]]::new()
$lines.Add("# Promotion Checkpoint - $Date")
$lines.Add('')
$lines.Add("- Repository: ``$Repo``")
$lines.Add("- Recorded (UTC): $((Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ'))")
$lines.Add('')
$lines.Add('## Repository')
$lines.Add('')
$lines.Add("- Stars: $($repoObj.stargazers_count)")
$lines.Add("- Forks: $($repoObj.forks_count)")
$lines.Add("- Open issues: $($repoObj.open_issues_count)")
$lines.Add("- Description: $($repoObj.description)")
$lines.Add("- Homepage: $($repoObj.homepage)")
$lines.Add("- Topics ($(@($repoObj.topics).Count)): $topicsList")
$lines.Add("- License SPDX: $licenseId")
$lines.Add("- usesCustomOpenGraphImage: $customOg")
$lines.Add('')
$lines.Add('## Releases (checksum files excluded)')
$lines.Add('')
$lines.Add("- Published releases: $($publishedReleases.Count)")
$lines.Add("- Total asset downloads: $totalDownloads")
$lines.Add("- Latest release: $latestSummary")
$lines.Add('')
$lines.Add('## Traffic (rolling 14 days)')
$lines.Add('')
$lines.Add("- Views: $viewsLine")
$lines.Add("- Clones: $clonesLine")
$lines.Add('- Referrers:')
foreach ($rl in $refLines) { $lines.Add("  $rl") }

$content = ($lines -join "`n") + "`n"

if ($PSCmdlet.ShouldProcess($outFile, 'Write promotion checkpoint')) {
    try {
        if (-not (Test-FmsFileDoPath -LiteralPath $outDirFull -PathType Container)) {
            $null = New-FmsFileDoItem -ItemType Directory -Path $outDirFull -Force
        }
        (Write-FmsFileDoText ($outFile) ($content) ([Text.UTF8Encoding]::new($false)))
    } catch {
        Stop-Checkpoint "failed writing ${outFile}: $($_.Exception.Message)" 1
    }
    Write-Host "record-promotion-checkpoint: wrote $outFile" -ForegroundColor Green
}
exit 0
