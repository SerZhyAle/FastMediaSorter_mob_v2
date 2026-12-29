$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoBytes { param([string]$Path,[byte[]]$Bytes) [IO.File]::WriteAllBytes($Path,$Bytes) } }

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$modules = Join-Path $PSScriptRoot '..\streams\modules'
$AllowFaviconlessPublish = $false
$ExistingCsv = ''
$PublishTag = 'delivery-so-v1'
$MaxAtlasBytes = 1024
$AtlasPath = ''
$CollectionsPath = ''
. (Join-Path $modules 'StreamPublisher.Common.ps1')
. (Join-Path $modules 'StreamPublisher.Facets.ps1')
. (Join-Path $modules 'StreamPublisher.Collections.ps1')
. (Join-Path $modules 'StreamPublisher.BrowserRoute.ps1')
. (Join-Path $modules 'StreamPublisher.Delivery.ps1')

# Stand-ins for the gh executable the publication resolves; neither touches the network.
function Get-GhExe { return 'Invoke-FakeGh' }
function Invoke-FakeGh { $global:FakeGhCalls += , ($args -join ' '); $global:LASTEXITCODE = 0 }

# Pester 3 scopes a mock to its Describe or Context, so every scenario that mocks differently has its own Context.
Describe 'StreamPublisher.BrowserRoute' {
    $zip = Join-Path $TestDrive 'stream-catalog.zip'
    (Write-FmsFileDoBytes ($zip) ([byte[]](80, 75, 3, 4, 1, 2, 3)))
    $zipSha = (Get-FmsFileDoHash -Path $zip)

    Context 'writing an existing branch' {
        It 'writes the ZIP as a parentless commit and force-updates the ref' {
            $global:RouteCalls = @()
            Mock Invoke-BrowserRouteGhApi {
                $global:RouteCalls += [pscustomobject]@{ Path = $Path; Method = $Method; Body = $Body }
                if ($Path -like '*matching-refs*') { return [pscustomobject]@{ ref = 'refs/heads/delivery-web-v1' } }
                return [pscustomobject]@{ sha = "sha-$($global:RouteCalls.Count)" }
            }
            Mock Assert-StreamBrowserRoute { [pscustomobject]@{ Url = 'u'; Length = 7; Sha256 = $ExpectedSha256; AllowOrigin = '*' } }

            $probe = Publish-StreamBrowserRoute -ZipPath $zip

            $probe.Sha256 | Should Be $zipSha
            $global:RouteCalls[0].Body.content | Should BeExactly ([Convert]::ToBase64String([System.IO.File]::ReadAllBytes($zip)))
            $tree = @($global:RouteCalls | Where-Object { $_.Path -like '*/git/trees' })[0]
            $tree.Body.tree[0].path | Should BeExactly 'stream-catalog.zip'
            $tree.Body.tree[0].sha | Should BeExactly 'sha-1'
            $commit = @($global:RouteCalls | Where-Object { $_.Path -like '*/git/commits' })[0]
            @($commit.Body.parents).Count | Should Be 0
            $update = @($global:RouteCalls | Where-Object { $_.Method -eq 'PATCH' })
            $update.Count | Should Be 1
            $update[0].Path | Should BeExactly 'repos/SerZhyAle/FastMediaSorter_mob_v2/git/refs/heads/delivery-web-v1'
            $update[0].Body.force | Should Be $true
        }
    }

    Context 'a missing branch' {
        It 'creates the ref' {
            $global:RouteCalls = @()
            Mock Invoke-BrowserRouteGhApi {
                $global:RouteCalls += [pscustomobject]@{ Path = $Path; Method = $Method; Body = $Body }
                if ($Path -like '*matching-refs*') { return }
                return [pscustomobject]@{ sha = 'abc' }
            }
            Set-StreamBrowserRouteRef -CommitSha 'abc'

            @($global:RouteCalls | Where-Object { $_.Method -eq 'PATCH' }).Count | Should Be 0
            $create = @($global:RouteCalls | Where-Object { $_.Method -eq 'POST' })
            $create.Count | Should Be 1
            $create[0].Body.ref | Should BeExactly 'refs/heads/delivery-web-v1'
            $create[0].Body.sha | Should BeExactly 'abc'
        }
    }

    Context 'a current route' {
        It 'proves a route that serves the published bytes to a web origin' {
            Mock Get-StreamBrowserRouteProbe { [pscustomobject]@{ Status = 200; Readable = $true; Sha256 = $zipSha; AllowOrigin = '*'; Length = 7; Url = $Url } }
            (Assert-StreamBrowserRoute -ExpectedSha256 $zipSha.ToUpperInvariant() -TimeoutSec 0).Url | Should BeExactly (Get-StreamBrowserRouteUrl)
        }
    }

    Context 'a route without CORS' {
        It 'refuses it' {
            Mock Get-StreamBrowserRouteProbe { [pscustomobject]@{ Status = 200; Readable = $false; Sha256 = $zipSha; AllowOrigin = ''; Length = 7; Url = $Url } }
            $message = ''
            try { Assert-StreamBrowserRoute -ExpectedSha256 $zipSha -TimeoutSec 0 } catch { $message = $_.Exception.Message }
            ($message -match 'without Access-Control-Allow-Origin') | Should Be $true
        }
    }

    Context 'a stale route' {
        It 'refuses other bytes and names the repair mode' {
            Mock Get-StreamBrowserRouteProbe { [pscustomobject]@{ Status = 200; Readable = $true; Sha256 = ('0' * 64); AllowOrigin = '*'; Length = 7; Url = $Url } }
            $message = ''
            try { Assert-StreamBrowserRoute -ExpectedSha256 $zipSha -TimeoutSec 0 } catch { $message = $_.Exception.Message }
            ($message -match 'instead of the published') | Should Be $true
            ($message -match '-SyncBrowserRoute') | Should Be $true
        }
    }

    Context 'mirroring the release asset' {
        It 'mirrors nothing when the download disagrees with the release digest' {
            $global:RoutePublications = 0
            Mock Invoke-BrowserRouteGhApi {
                [pscustomobject]@{ assets = @([pscustomobject]@{ name = 'stream-catalog.zip'; browser_download_url = 'https://example.test/z'; digest = 'sha256:' + ('0' * 64) }) }
            }
            Mock Save-StreamReleaseAsset { (Write-FmsFileDoBytes ($Path) ([byte[]](1, 2, 3))) }
            Mock Publish-StreamBrowserRoute { $global:RoutePublications++ }
            $message = ''
            try { Sync-StreamBrowserRoute } catch { $message = $_.Exception.Message }
            ($message -match 'but the release records') | Should Be $true
            $global:RoutePublications | Should Be 0
        }
    }

    Context 'wiring into the publication' {
        It 'writes the route after a production upload and for no other tag' {
            $global:RoutePublications = 0
            $global:FakeGhCalls = @()
            Mock Publish-StreamBrowserRoute { $global:RoutePublications++ }
            Mock Get-StreamCollectionsSourceDir { Join-Path $TestDrive 'no-collections' }
            $work = Join-Path $TestDrive 'publish'
            New-FmsFileDoItem -ItemType Directory -Path $work -Force | Out-Null
            Set-FmsFileDoContent -LiteralPath (Join-Path $work 'streams.csv') -Value @('"name","url","favicon_index"', '"Station","https://example.test/live",""') -Encoding utf8NoBOM
            Push-Location $work
            try {
                Invoke-PublishCatalog -CsvPath 'streams.csv' -Tag 'delivery-so-v1' -AtlasFile 'absent.png' -CollectionsFile 'absent.json'
                $global:RoutePublications | Should Be 1
                Invoke-PublishCatalog -CsvPath 'streams.csv' -Tag 'test-tag' -AtlasFile 'absent.png' -CollectionsFile 'absent.json' 3>$null
                $global:RoutePublications | Should Be 1
                $global:FakeGhCalls.Count | Should Be 2
            }
            finally { Pop-Location }
        }
    }
}
