<#
.SYNOPSIS
    S5176 - the help screenshot capture record behind the help page footer (CONTEXT-HELP rule 8 item 7).

.DESCRIPTION
    Dot-source this file. One format shared by the screenshot capture script (the only writer) and the help
    page generator (the reader), so a footer names a version and a date only where a capture recorded them.

    The record is <image root>/captures.json:
        { "schemaVersion": 1,
          "captures": { "<help-id>-<locale>-<theme>.webp": { "version": "2.62.1203.0512", "date": "2026-12-03",
                                                             "sha256": "<hex of the image bytes>" } } }
    Entries are sorted by file name; the file is UTF-8 without BOM with LF line endings.

    ConvertTo-HelpCaptureVersion: the dotted version of an installed versionName, with everything from the first
    '-' removed (a flavor or build-type name never reaches a page); nothing when what is left is not four numbers.

    Get-HelpSentinelVersion: the defaultAppVersionName constant of app_v2/build.gradle.kts, the version a build
    carries when no packaging path stamped it. It names no build, so a capture never records it.

    Read-HelpCaptureRecords: file name -> entry. An absent file is an empty record; a malformed one throws.

    Set-HelpCaptureRecord: writes the entry of an image that exists, hashing its bytes.

    Get-HelpPageCapture: the version and date a page footer may name. Every image given must have an entry whose
    hash matches the file on disk; the oldest entry wins, so a partly recaptured page never claims the newer
    build. Otherwise nothing is returned.
#>

$script:HelpCaptureFileName = 'captures.json'
$script:HelpVersionPattern = '^\d+\.\d+\.\d+\.\d+$'
$script:HelpDatePattern = '^\d{4}-\d{2}-\d{2}$'

function ConvertTo-HelpCaptureVersion {
    param([string]$VersionName)
    $base = ([string]$VersionName).Trim().Split('-')[0]
    if ($base -match $script:HelpVersionPattern) { return $base }
}

function Get-HelpSentinelVersion {
    param([Parameter(Mandatory)][string]$GradlePath)
    $match = [regex]::Match([System.IO.File]::ReadAllText($GradlePath), '(?m)^val\s+defaultAppVersionName\s*=\s*"([^"]+)"')
    if (-not $match.Success) { throw "defaultAppVersionName not found in $GradlePath" }
    return $match.Groups[1].Value
}

function Read-HelpCaptureRecords {
    param([Parameter(Mandatory)][string]$ImageRoot)
    $records = @{}
    $path = Join-Path $ImageRoot $script:HelpCaptureFileName
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { return $records }
    # Hashtables, so a missing member reads as nothing under a strict-mode caller and reaches the message below.
    $json = [System.IO.File]::ReadAllText($path) | ConvertFrom-Json -AsHashtable
    if ($null -eq $json -or $json['schemaVersion'] -ne 1 -or $json['captures'] -isnot [System.Collections.IDictionary]) {
        throw "${path}: expected schemaVersion 1 with a captures object"
    }
    foreach ($property in $json['captures'].GetEnumerator()) {
        $value = $property.Value
        if ($value -isnot [System.Collections.IDictionary]) { throw "${path}: entry '$($property.Key)' is not an object" }
        $date = $value['date']
        # ConvertFrom-Json may hand a date-like string over as DateTime, whose text form follows the culture.
        if ($date -is [datetime]) { $date = $date.ToString('yyyy-MM-dd', [cultureinfo]::InvariantCulture) }
        $entry = [pscustomobject]@{ version = [string]$value['version']; date = [string]$date; sha256 = [string]$value['sha256'] }
        if ($entry.version -notmatch $script:HelpVersionPattern -or $entry.date -notmatch $script:HelpDatePattern -or
            $entry.sha256 -notmatch '^[0-9a-f]{64}$') {
            throw "${path}: entry '$($property.Key)' needs version, date (yyyy-MM-dd) and sha256"
        }
        $records[[string]$property.Key] = $entry
    }
    return $records
}

function Set-HelpCaptureRecord {
    param(
        [Parameter(Mandatory)][string]$ImageRoot,
        [Parameter(Mandatory)][string]$ImageName,
        [Parameter(Mandatory)][string]$Version,
        [Parameter(Mandatory)][string]$Date
    )
    $image = Join-Path $ImageRoot $ImageName
    if (-not (Test-Path -LiteralPath $image -PathType Leaf)) { throw "no image to record: $image" }
    if ($Version -notmatch $script:HelpVersionPattern) { throw "not a recordable version: '$Version'" }
    if ($Date -notmatch $script:HelpDatePattern) { throw "not a yyyy-MM-dd date: '$Date'" }
    $records = Read-HelpCaptureRecords -ImageRoot $ImageRoot
    $records[$ImageName] = [pscustomobject]@{
        version = $Version
        date    = $Date
        sha256  = (Get-FileHash -LiteralPath $image -Algorithm SHA256).Hash.ToLowerInvariant()
    }
    [string[]]$names = @($records.Keys)
    [Array]::Sort($names, [StringComparer]::Ordinal)
    $captures = [ordered]@{}
    foreach ($name in $names) {
        $entry = $records[$name]
        $captures[$name] = [ordered]@{ version = $entry.version; date = $entry.date; sha256 = $entry.sha256 }
    }
    $text = ([ordered]@{ schemaVersion = 1; captures = $captures } | ConvertTo-Json -Depth 4).Replace("`r`n", "`n") + "`n"
    $path = Join-Path $ImageRoot $script:HelpCaptureFileName
    [System.IO.File]::WriteAllText($path, $text, [System.Text.UTF8Encoding]::new($false))
}

function Get-HelpPageCapture {
    param(
        [Parameter(Mandatory)][hashtable]$Records,
        [Parameter(Mandatory)][string]$ImageRoot,
        [string[]]$ImageNames = @()
    )
    if ($ImageNames.Count -eq 0) { return }
    $entries = [System.Collections.Generic.List[object]]::new()
    foreach ($name in $ImageNames) {
        if (-not $Records.ContainsKey($name)) { return }
        $path = Join-Path $ImageRoot $name
        if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { return }
        if ((Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash -ne $Records[$name].sha256) { return }
        $entries.Add($Records[$name])
    }
    return @($entries | Sort-Object -Property date, @{ Expression = { [version]$_.version } })[0]
}
