<#
.SYNOPSIS
    Stream publisher module: the browser-readable delivery route of the stream bank (STREAM-BANK 2.16, items AG-AI).

.DESCRIPTION
    A GitHub release asset answers a web page without Access-Control-Allow-Origin, so a browser cannot read
    the URL every other consumer uses. The same ZIP is therefore mirrored into the one commit of a delivery
    branch, which raw.githubusercontent.com serves with CORS. The commit has no parent, so the branch never
    accumulates a history of binaries; it is written through the Git Data API, so no local git state is
    touched; and its tree carries no .github folder, so the write starts no workflow.
#>


function Get-StreamBrowserRouteUrl {
    param([hashtable]$Run)
    $BrowserRouteAsset = $Run.BrowserRouteAsset
    $BrowserRouteBranch = $Run.BrowserRouteBranch
    $BrowserRouteRawHost = $Run.BrowserRouteRawHost
    $BrowserRouteRepo = $Run.BrowserRouteRepo
    return "$BrowserRouteRawHost/$BrowserRouteRepo/$BrowserRouteBranch/$BrowserRouteAsset"
}

# One seam for every GitHub read and write, so the tests run offline.
function Invoke-BrowserRouteGhApi {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [string]$Method = 'GET',
        [object]$Body
    )
    $ghExe = Get-GhExe
    $ghArgs = @('api', $Path, '--method', $Method)
    $bodyFile = $null
    if ($null -ne $Body) {
        # --input rather than -f: the ZIP travels as base64 and is far past the command-line length limit.
        $bodyFile = Join-Path ([System.IO.Path]::GetTempPath()) ('stream-browser-route-{0}.json' -f [guid]::NewGuid().ToString('N'))
        [IO.File]::WriteAllText($bodyFile, (ConvertTo-Json -InputObject $Body -Depth 6 -Compress))
        $ghArgs += @('--input', $bodyFile)
    }
    try {
        $response = & $ghExe @ghArgs
        if ($LASTEXITCODE -ne 0) { throw "gh api $Method $Path failed (exit $LASTEXITCODE)" }
    }
    finally {
        if ($bodyFile -and (Test-Path -LiteralPath $bodyFile)) { Remove-BankItem -Path $bodyFile }
    }
    return (($response -join "`n") | ConvertFrom-Json)
}

# One anonymous GET shaped like a web page's: it carries an Origin and follows redirects by hand, because the
# Fetch CORS check applies to every response of the chain and an automatic redirect would hide the middle ones.
function Get-StreamBrowserRouteProbe {
    param(
        [Parameter(Mandatory = $true)][string]$Url,
        [string]$Origin = $Run.BrowserRouteOrigin,
        [hashtable]$Run
    )
    $handler = [System.Net.Http.HttpClientHandler]::new()
    $handler.AllowAutoRedirect = $false
    # The raw host caches one copy per Accept-Encoding (Vary), each with its own 300 s life. A probe without
    # it reads a variant no browser reads and proves a publication minutes before a web page can see it.
    $handler.AutomaticDecompression = [System.Net.DecompressionMethods]::All
    $client = [System.Net.Http.HttpClient]::new($handler)
    $client.Timeout = [TimeSpan]::FromSeconds(120)
    try {
        $current = [uri]$Url
        for ($hop = 1; $hop -le 5; $hop++) {
            $request = [System.Net.Http.HttpRequestMessage]::new([System.Net.Http.HttpMethod]::Get, $current)
            $request.Headers.Add('Origin', $Origin)
            $response = $client.SendAsync($request).GetAwaiter().GetResult()
            $status = [int]$response.StatusCode
            $allowValues = $null
            $allow = ''
            if ($response.Headers.TryGetValues('Access-Control-Allow-Origin', [ref]$allowValues)) { $allow = [string]@($allowValues)[0] }
            $readable = ($allow -eq '*') -or ($allow -ceq $Origin)
            if ($readable -and $status -ge 300 -and $status -lt 400 -and $response.Headers.Location) {
                $current = [uri]::new($current, $response.Headers.Location)
                continue
            }
            $sha256 = ''
            $length = 0
            if ($status -eq 200) {
                $bytes = $response.Content.ReadAsByteArrayAsync().GetAwaiter().GetResult()
                $length = $bytes.Length
                $sha256 = [Convert]::ToHexString([System.Security.Cryptography.SHA256]::HashData($bytes)).ToLowerInvariant()
            }
            return [pscustomobject]@{
                Status = $status; AllowOrigin = $allow; Readable = $readable
                Length = $length; Sha256 = $sha256; Url = $current.AbsoluteUri
            }
        }
        throw "more than 5 redirects from $Url"
    }
    finally { $client.Dispose() }
}

# Returns the proving probe, or throws once the deadline passes. The deadline outlasts the 300 s cache window
# of the raw host, so a route that is merely cached still proves itself.
function Assert-StreamBrowserRoute {
    param(
        [Parameter(Mandatory = $true)][string]$ExpectedSha256,
        [int]$TimeoutSec = 600,
        [int]$PollSec = 20,
        [hashtable]$Run
    )
    $BrowserRouteOrigin = $Run.BrowserRouteOrigin
    $url = Get-StreamBrowserRouteUrl -Run $Run
    $expected = $ExpectedSha256.ToLowerInvariant()
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ($true) {
        $reason = ''
        try {
            $probe = Get-StreamBrowserRouteProbe -Run $Run -Url $url
            if (-not $probe.Readable) { $reason = "HTTP $($probe.Status) without Access-Control-Allow-Origin for $BrowserRouteOrigin" }
            elseif ($probe.Status -ne 200) { $reason = "HTTP $($probe.Status)" }
            elseif ($probe.Sha256 -cne $expected) { $reason = "sha256 $($probe.Sha256) instead of the published $expected" }
            else { return $probe }
        }
        catch { $reason = $_.Exception.Message }
        if ((Get-Date) -ge $deadline) {
            throw "Browser route not proven within $TimeoutSec s ($url): $reason. The release asset stays published; repair with stream-bank.ps1 -SyncBrowserRoute."
        }
        Write-Host ("  browser route not current yet: {0}; retrying in {1} s" -f $reason, $PollSec) -ForegroundColor DarkYellow
        Start-Sleep -Seconds $PollSec
    }
}

function Get-StreamBrowserRouteReadme {
    param([hashtable]$Run)
    $BrowserRouteAsset = $Run.BrowserRouteAsset
    $BrowserRouteReleaseTag = $Run.BrowserRouteReleaseTag
    $PublishedNames = $Run.PublishedNames
    $published = $PublishedNames.CollectScript
    $release = $BrowserRouteReleaseTag
    return @"
# Stream bank - browser delivery

Machine-written by the FastMediaSorter stream publisher (``$published``).
Every publication replaces this branch with a single commit: do not commit here by hand.

``$BrowserRouteAsset`` is byte for byte the asset of the same name on the ``$release`` release, served
here so that a web page can read it (contract ``STREAM-BANK``, items AG to AI).
"@
}

function Set-StreamBrowserRouteRef {
    param([Parameter(Mandatory = $true)][string]$CommitSha, [hashtable]$Run)
    $BrowserRouteBranch = $Run.BrowserRouteBranch
    $BrowserRouteRepo = $Run.BrowserRouteRepo
    $ref = "refs/heads/$BrowserRouteBranch"
    $git = "repos/$BrowserRouteRepo/git"
    # matching-refs answers an empty list for a missing branch; the single-ref endpoint answers 404, which gh
    # reports as a failure indistinguishable from a broken token.
    $existing = @(Invoke-BrowserRouteGhApi -Path "$git/matching-refs/heads/$BrowserRouteBranch" | Where-Object { $_.ref -ceq $ref })
    if ($existing.Count -gt 0) {
        Invoke-BrowserRouteGhApi -Path "$git/refs/heads/$BrowserRouteBranch" -Method PATCH -Body @{ sha = $CommitSha; force = $true } | Out-Null
    }
    else {
        Invoke-BrowserRouteGhApi -Path "$git/refs" -Method POST -Body @{ ref = $ref; sha = $CommitSha } | Out-Null
    }
}

function Publish-StreamBrowserRoute {
    param(
        [Parameter(Mandatory = $true)][string]$ZipPath,
        [int]$VerifyTimeoutSec = 600,
        [int]$VerifyPollSec = 20,
        [hashtable]$Run
    )
    $BrowserRouteAsset = $Run.BrowserRouteAsset
    $BrowserRouteBranch = $Run.BrowserRouteBranch
    $BrowserRouteRepo = $Run.BrowserRouteRepo
    $bytes = [IO.File]::ReadAllBytes((Resolve-Path -LiteralPath $ZipPath).Path)
    $sha256 = [Convert]::ToHexString([System.Security.Cryptography.SHA256]::HashData($bytes)).ToLowerInvariant()
    $git = "repos/$BrowserRouteRepo/git"
    Write-Host ('Browser route: writing {0:N1} KB (sha256 {1}) to branch {2} ..' -f ($bytes.Length / 1KB), $sha256, $BrowserRouteBranch) -ForegroundColor Cyan

    $zipBlob = Invoke-BrowserRouteGhApi -Path "$git/blobs" -Method POST -Body @{ content = [Convert]::ToBase64String($bytes); encoding = 'base64' }
    $readmeBlob = Invoke-BrowserRouteGhApi -Path "$git/blobs" -Method POST -Body @{ content = (Get-StreamBrowserRouteReadme -Run $Run); encoding = 'utf-8' }
    $tree = Invoke-BrowserRouteGhApi -Path "$git/trees" -Method POST -Body @{
        tree = @(
            @{ path = $BrowserRouteAsset; mode = '100644'; type = 'blob'; sha = $zipBlob.sha },
            @{ path = 'README.md'; mode = '100644'; type = 'blob'; sha = $readmeBlob.sha }
        )
    }
    # No parent: each publication replaces the branch, which therefore holds one ZIP and no history.
    $commit = Invoke-BrowserRouteGhApi -Path "$git/commits" -Method POST -Body @{
        message = "stream bank browser route: sha256 $sha256"; tree = $tree.sha; parents = @()
    }
    Set-StreamBrowserRouteRef -Run $Run -CommitSha $commit.sha

    $probe = Assert-StreamBrowserRoute -Run $Run -ExpectedSha256 $sha256 -TimeoutSec $VerifyTimeoutSec -PollSec $VerifyPollSec
    Write-Host ('Browser route proven: {0} ({1} bytes, sha256 {2}, Access-Control-Allow-Origin {3}).' -f $probe.Url, $probe.Length, $probe.Sha256, $probe.AllowOrigin) -ForegroundColor Green
    return $probe
}

# Separate from the sync so the tests can replace the one network download it makes.
function Save-StreamReleaseAsset {
    param(
        [Parameter(Mandatory = $true)][string]$Url,
        [Parameter(Mandatory = $true)][string]$Path
    )
    Invoke-WebRequest -Uri $Url -OutFile $Path -TimeoutSec 300
}

# Seeds or repairs the route from the asset every other consumer is reading right now, without a new publication.
function Sync-StreamBrowserRoute {
    param([hashtable]$Run)
    $BrowserRouteAsset = $Run.BrowserRouteAsset
    $BrowserRouteReleaseTag = $Run.BrowserRouteReleaseTag
    $BrowserRouteRepo = $Run.BrowserRouteRepo
    $release = Invoke-BrowserRouteGhApi -Path "repos/$BrowserRouteRepo/releases/tags/$BrowserRouteReleaseTag"
    $assets = @($release.assets | Where-Object { $_.name -ceq $BrowserRouteAsset })
    if ($assets.Count -ne 1) {
        throw "Release $BrowserRouteReleaseTag carries $($assets.Count) asset(s) named $BrowserRouteAsset; expected exactly one."
    }
    $target = Join-Path ([System.IO.Path]::GetTempPath()) ('stream-catalog-sync-{0}.zip' -f [guid]::NewGuid().ToString('N'))
    try {
        Save-StreamReleaseAsset -Url $assets[0].browser_download_url -Path $target
        $sha256 = Get-BankSha256 -Path $target
        if ($assets[0].digest -and $assets[0].digest -cne "sha256:$sha256") {
            throw "Downloaded $BrowserRouteAsset is sha256 $sha256 but the release records $($assets[0].digest). Not mirroring a replaced-in-flight asset; run it again."
        }
        return Publish-StreamBrowserRoute -Run $Run -ZipPath $target
    }
    finally {
        if (Test-Path -LiteralPath $target) { Remove-BankItem -Path $target }
    }
}
