#requires -Version 7.0
<#
.SYNOPSIS
    Gate: the release artifact is bound to the tested build - tested tree equals tagged tree equals
    built tree, plus the versionCode read back from the built bundle (BUILD-EVIDENCE 0.10 rule 8).

.DESCRIPTION
    The release AAB is not the build CI tested. /skill-release pushes the DEBUG branch (step 7),
    android-ci.yml tests that head, the branch is merged into main with --no-ff and tagged in the
    FastMediaSorter_release worktree (steps 8-9), and `a.ps1 r` rebuilds there (step 12). A merge
    commit whose main side carried a commit the DEBUG branch lacked, a worktree left with a tracked
    edit, or a `git pull` inside `a.ps1 r` that moved main after the tag all produce an artifact
    from a tree nobody tested, and nothing before this gate compared them.

    Binding chosen by the owner (S4057, 2026-10-02): the tested tree equals the tagged tree, plus a
    version read back from the built artifact. Checks, each fatal:

      tested   the tree of -TestedRef differs from the tree of -Tag
      built    the worktree HEAD tree differs from the tree of -Tag
      dirty    the worktree carries a tracked modification (staged or not)
      version  with -ExpectedVersionCode: the newest output-metadata.json under -BundleDir carries
               another versionCode

    Trees are compared, not commits: the --no-ff merge commit is a different commit with the same
    tree when main had nothing the DEBUG branch lacked, which is the bound case.

    One difference is bound by construction: store changelogs alone
    (fastlane/metadata/android/<locale>/changelogs/<versionCode>.txt). /skill-release step 12a commits
    them to main after step 11 has already branched the next DEBUG line, so every release tag carries
    the previous release's changelogs and no DEBUG head does (release 46, 2026-10-20: the only
    difference was the three 261014150.txt files). They are store text, not build input, and enter no
    artifact. A tested difference made only of such paths is reported and passes; any other path in
    the difference still refuses. Gitignored inputs
    copied in by scripts/release-worktree-sync.txt (signing, local.properties, prebuilt AARs) are
    outside the tracked tree and outside this binding.

.PARAMETER Worktree
    The release worktree the artifact was built in. Default: the sibling FastMediaSorter_release.

.PARAMETER Tag
    The release tag, e.g. release/v2.62.1234.567.

.PARAMETER TestedRef
    The ref CI tested - the pushed DEBUG head, e.g. origin/DEBUG-v041.

.PARAMETER ExpectedVersionCode
    The versionCode the release was pinned to. Omit to skip the read-back.

.PARAMETER BundleDir
    Where to read the built output-metadata.json. Default: <Worktree>/app_v2/build/outputs/bundle,
    then <Worktree>/app_v2/build/outputs/apk/standard/release - AGP writes no metadata next to a
    bundle, and the standard APK comes from the same pinned a.ps1 r invocation.

.EXAMPLE
    pwsh -NoProfile -File scripts/quality/assert-release-tree-binding.ps1 -Tag release/v$NEW_VERSION -TestedRef origin/$CURRENT_DEBUG -ExpectedVersionCode $NEW_VERSION_CODE

.NOTES
    Exit codes (CLAUDE.md Rule 7):
      0  bound - every check passed.
      1  refused - at least one check failed; the artifact is not bound to the tested build.
      2  cannot verify - the worktree, a ref or the bundle metadata could not be read.
#>
[CmdletBinding()]
param(
    [string]$Worktree,
    [Parameter(Mandatory)][string]$Tag,
    [Parameter(Mandatory)][string]$TestedRef,
    [string]$ExpectedVersionCode,
    [string]$BundleDir
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

function Exit-CannotVerify([string]$Why) {
    Write-Host "assert-release-tree-binding: COULD NOT VERIFY - $Why" -ForegroundColor Yellow
    exit 2
}

if (-not $Worktree) {
    $Worktree = Join-Path (Split-Path -Parent (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path) 'FastMediaSorter_release'
}
if (-not (Test-FmsFileDoPath -LiteralPath $Worktree)) { Exit-CannotVerify "worktree not found: $Worktree" }

function Get-TreeId([string]$Ref) {
    $out = & git -C $Worktree rev-parse --verify --quiet "$Ref^{tree}" 2>$null
    if ($LASTEXITCODE -ne 0 -or -not $out) { return $null }
    return "$out".Trim()
}

. (Join-Path $PSScriptRoot 'lib/check-subject.ps1')
Write-CheckSubject -Axes ([ordered]@{
        module   = 'app_v2'
        worktree = $Worktree
        tag      = $Tag
        tested   = $TestedRef
    })

$tagTree = Get-TreeId $Tag
if (-not $tagTree) { Exit-CannotVerify "ref '$Tag' does not resolve in $Worktree" }
$testedTree = Get-TreeId $TestedRef
if (-not $testedTree) { Exit-CannotVerify "ref '$TestedRef' does not resolve in $Worktree" }
$headTree = Get-TreeId 'HEAD'
if (-not $headTree) { Exit-CannotVerify "HEAD does not resolve in $Worktree" }

$findings = [System.Collections.Generic.List[string]]::new()

$storeChangelogPath = '^fastlane/metadata/android/[^/]+/changelogs/\d+\.txt$'
if ($testedTree -ne $tagTree) {
    $diffPaths = @(& git -C $Worktree diff --name-only $TestedRef $Tag 2>$null)
    if ($LASTEXITCODE -ne 0) { Exit-CannotVerify "git diff $TestedRef $Tag failed in $Worktree" }
    $untested = @($diffPaths | Where-Object { $_ -and $_ -notmatch $storeChangelogPath })
    if ($untested.Count -eq 0 -and $diffPaths.Count -gt 0) {
        Write-Host "assert-release-tree-binding: tested tree differs only in $($diffPaths.Count) store changelog file(s), which enter no artifact - $(($diffPaths | Select-Object -First 3) -join ', ')"
    } else {
        $findings.Add("tested: $TestedRef tree $testedTree differs from $Tag tree $tagTree - the tag carries changes CI never tested: $(($untested | Select-Object -First 5) -join ', ').")
    }
}
if ($headTree -ne $tagTree) {
    $findings.Add("built: worktree HEAD tree $headTree differs from $Tag tree $tagTree - the artifact was built from another tree than the tag.")
}

$dirty = & git -C $Worktree status --porcelain --untracked-files=no 2>$null
if ($LASTEXITCODE -ne 0) { Exit-CannotVerify "git status failed in $Worktree" }
if ($dirty) {
    $findings.Add("dirty: the worktree carries tracked modifications - $((@($dirty) | Select-Object -First 5) -join '; ').")
}

if ($ExpectedVersionCode) {
    # AGP writes no output-metadata.json next to a bundle, only next to an APK. a.ps1 r builds the
    # standard release APK in the same gradle invocation with the same -Pfms.version* pin, so its
    # metadata is the read-back when no explicit -BundleDir was given.
    $searchDirs = if ($BundleDir) { @($BundleDir) } else {
        @((Join-Path $Worktree 'app_v2/build/outputs/bundle'), (Join-Path $Worktree 'app_v2/build/outputs/apk/standard/release'))
    }
    $meta = $null
    foreach ($dir in $searchDirs) {
        $meta = Get-FmsFileDoChildItem -LiteralPath $dir -Filter 'output-metadata.json' -File -Recurse -ErrorAction SilentlyContinue |
            Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
        if ($meta) { break }
    }
    if (-not $meta) { Exit-CannotVerify "no output-metadata.json under $($searchDirs -join ' or ')" }
    try { $element = @((Get-FmsFileDoContent -LiteralPath $meta.FullName -Raw | ConvertFrom-Json).elements)[0] }
    catch { Exit-CannotVerify "unreadable $($meta.FullName): $($_.Exception.Message)" }
    if (-not $element) { Exit-CannotVerify "$($meta.FullName) declares no elements" }
    if ("$($element.versionCode)" -ne "$ExpectedVersionCode") {
        $findings.Add("version: $($meta.FullName) carries versionCode $($element.versionCode), the release is pinned to $ExpectedVersionCode.")
    }
}

if ($findings.Count -eq 0) {
    Write-Host "assert-release-tree-binding: PASS - BOUND ($Tag = $TestedRef = worktree HEAD, tree $tagTree)." -ForegroundColor Green
    exit 0
}

Write-Host ("assert-release-tree-binding: FAIL - REFUSED - {0} finding(s)" -f $findings.Count) -ForegroundColor Red
foreach ($f in $findings) { Write-Host "  - $f" -ForegroundColor Red }
exit 1
