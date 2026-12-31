#requires -Version 7.0
<#
.SYNOPSIS
    Print the version of the last noLegal debug APK build, numeric part only.

.DESCRIPTION
    The delivery.versionCommand of .sza-profile.json, which the canon's build-deliver runs after the
    build. An APK carries no PE version stamp and the newest git tag names the last release rather
    than this build, so the version is read from the output-metadata.json AGP wrote beside the APK
    (S5496).

.PARAMETER MetadataPath
    The AGP output metadata. Defaults to the noLegal debug output of this repository.

.EXAMPLE
    pwsh -NoProfile -File scripts/utils/get-delivery-version.ps1

.NOTES
    Exit codes:
      0 - the version was printed as the last line
      1 - the metadata is missing or unreadable, or its versionName does not start with a version
#>
[CmdletBinding()]
param(
    [string] $MetadataPath = (Join-Path $PSScriptRoot '..\..\app_v2\build\outputs\apk\noLegal\debug\output-metadata.json')
)

$fmsGuard = "$PSScriptRoot/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

try {
    $versionName = [string](Get-FmsFileDoContent -LiteralPath $MetadataPath -Raw | ConvertFrom-Json).elements[0].versionName
}
catch {
    [Console]::Error.WriteLine("get-delivery-version: cannot read ${MetadataPath}: $($_.Exception.Message)")
    exit 1
}

if ($versionName -notmatch '^\d+(\.\d+){1,3}') {
    [Console]::Error.WriteLine("get-delivery-version: no version at the start of '$versionName'")
    exit 1
}
$Matches[0]
exit 0
