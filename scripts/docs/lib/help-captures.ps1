<#
.SYNOPSIS
    S5176/S5519 - help screenshot capture records, screen-scoped inputsHash and CONTEXT-HELP 0.8 carry-forward freshness.

.DESCRIPTION
    Dot-source this file. One format shared by the screenshot capture script (the writer), the help page
    generator (the footer reader), and assert-help-captures-fresh.ps1 (the static rung 2 freshness gate).

    The record is <image root>/captures.json:
        { "schemaVersion": 1,
          "captures": { "<help-id>-<locale>-<theme>.webp": { "version": "2.62.1203.0512", "date": "2026-12-03",
                                                             "sha256": "<hex of the image bytes>",
                                                             "inputsHash": "<optional hex of screen inputs>" } },
          "carryForward": [ { "priorVersion": "2.62.1203.0512", "priorInputsHash": "<hex>",
                              "targetVersion": "2.62.1210.0900", "inputsHash": "<hex>",
                              "changedPaths": ["docs/content/help/main.json"],
                              "reason": "comment-only edit", "date": "2026-12-10" } ] }
    Entries are sorted by file name; the file is UTF-8 without BOM with LF line endings.

    ConvertTo-HelpCaptureVersion: the dotted version of an installed versionName, with everything from the first
    '-' removed (a flavor or build-type name never reaches a page); nothing when what is left is not four numbers.

    Get-HelpSentinelVersion: the defaultAppVersionName constant of app_v2/build.gradle.kts, the version a build
    carries when no packaging path stamped it. It names no build, so a capture never records it.

    Get-HelpCaptureInputsHash: deterministic SHA-256 of the screen-scoped inputs for <HelpId> and <Locale>:
    the page source JSON, the resolved UI string values for its elements' labelKeys (locale with English fallback),
    any layout XML declaring its elements' viewIds, and any referenced glyph SVGs.

    Read-HelpCaptureManifest / Read-HelpCaptureRecords: reads captures and optional carryForward attestations.
    An absent file is an empty manifest; a malformed one throws.

    Set-HelpCaptureRecord: writes the entry of an image that exists, hashing its bytes and storing optional
    inputsHash while preserving existing entries and carryForward attestations.

    Get-HelpPageCapture: the version and date a page footer may name. Every image given must have an entry whose
    hash matches the file on disk; the oldest entry wins, so a partly recaptured page never claims the newer
    build. Otherwise nothing is returned.

    Test-HelpCaptureFreshness: evaluates published <help>-<locale>-<theme>.webp images against captures.json
    and CONTEXT-HELP 0.8 section 13 item S (image sha256, non-sentinel version, inputsHash or hash-bound
    carry-forward attestation).
#>

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

$script:HelpCaptureFileName = 'captures.json'
if (-not (Get-Command Get-FmsFileDoSha256 -ErrorAction SilentlyContinue)) {
    . (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')
}
$script:HelpVersionPattern = '^\d+\.\d+\.\d+\.\d+$'
$script:HelpDatePattern = '^\d{4}-\d{2}-\d{2}$'
$script:HelpSha256Pattern = '^[0-9a-f]{64}$'

function ConvertTo-HelpCaptureVersion {
    param([string]$VersionName)
    $base = ([string]$VersionName).Trim().Split('-')[0]
    if ($base -match $script:HelpVersionPattern) { return $base }
}

function Get-HelpSentinelVersion {
    param([Parameter(Mandatory)][string]$GradlePath)
    $match = [regex]::Match((Read-FmsFileDoText ($GradlePath)), '(?m)^val\s+defaultAppVersionName\s*=\s*"([^"]+)"')
    if (-not $match.Success) { throw "defaultAppVersionName not found in $GradlePath" }
    return $match.Groups[1].Value
}

function Get-HelpNormalizedSha256 {
    param([Parameter(Mandatory)][string]$Text)
    $normalized = $Text.Replace("`r`n", "`n").Replace("`r", "`n")
    $bytes = [System.Text.UTF8Encoding]::new($false).GetBytes($normalized)
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        return ([System.BitConverter]::ToString($sha.ComputeHash($bytes))).Replace('-', '').ToLowerInvariant()
    } finally {
        $sha.Dispose()
    }
}

function Get-HelpStringsTable {
    param([Parameter(Mandatory)][string]$ResRoot, [Parameter(Mandatory)][string]$Locale)
    $table = @{}
    $folders = @('values')
    if ($Locale -and $Locale -ne 'en') { $folders += "values-$Locale" }
    foreach ($folder in $folders) {
        $dir = Join-Path $ResRoot $folder
        if (-not (Test-FmsFileDoPath -LiteralPath $dir -PathType Container)) { continue }
        foreach ($file in @(Get-FmsFileDoChildItem -LiteralPath $dir -Filter 'strings*.xml' -File | Sort-Object Name)) {
            $raw = (Read-FmsFileDoText ($file.FullName))
            foreach ($m in [regex]::Matches($raw, '<string\s+name="([^"]+)"[^>]*>([^<]*)</string>')) {
                $table[$m.Groups[1].Value] = [System.Net.WebUtility]::HtmlDecode($m.Groups[2].Value)
            }
        }
    }
    return $table
}

function Get-HelpCaptureInputsHash {
    param(
        [Parameter(Mandatory)][string]$RepoRoot,
        [Parameter(Mandatory)][string]$HelpId,
        [Parameter(Mandatory)][string]$Locale,
        [string]$SourceRoot = '',
        [string]$ResRoot = '',
        [string]$GlyphRoot = ''
    )
    if ([string]::IsNullOrWhiteSpace($SourceRoot)) { $SourceRoot = Join-Path $RepoRoot 'docs/content/help' }
    if ([string]::IsNullOrWhiteSpace($ResRoot)) { $ResRoot = Join-Path $RepoRoot 'app_v2/src/main/res' }
    if ([string]::IsNullOrWhiteSpace($GlyphRoot)) { $GlyphRoot = Join-Path $RepoRoot 'app_v2/src/main/assets/help/img/glyphs' }

    $sourcePath = Join-Path $SourceRoot "$HelpId.json"
    if (-not (Test-FmsFileDoPath -LiteralPath $sourcePath -PathType Leaf)) {
        throw "help source not found: $sourcePath"
    }
    $sourceRaw = (Read-FmsFileDoText ($sourcePath))
    $sourceObj = $sourceRaw | ConvertFrom-Json -AsHashtable

    $parts = [System.Collections.Generic.List[string]]::new()
    $parts.Add("source:$HelpId=" + (Get-HelpNormalizedSha256 -Text $sourceRaw))

    $labelKeys = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    $viewIds = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    $glyphs = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)

    $elements = if ($sourceObj.ContainsKey('elements') -and $null -ne $sourceObj['elements']) { @($sourceObj['elements']) } else { @() }
    foreach ($el in $elements) {
        if ($el -isnot [System.Collections.IDictionary]) { continue }
        if ($el.ContainsKey('labelKey') -and -not [string]::IsNullOrWhiteSpace([string]$el['labelKey'])) {
            $null = $labelKeys.Add([string]$el['labelKey'])
        }
        if ($el.ContainsKey('viewId') -and -not [string]::IsNullOrWhiteSpace([string]$el['viewId'])) {
            $null = $viewIds.Add([string]$el['viewId'])
        }
        if ($el.ContainsKey('glyph') -and -not [string]::IsNullOrWhiteSpace([string]$el['glyph']) -and [string]$el['glyph'] -ne 'none') {
            $null = $glyphs.Add([string]$el['glyph'])
        }
    }

    if ($labelKeys.Count -gt 0 -and (Test-FmsFileDoPath -LiteralPath $ResRoot -PathType Container)) {
        $strings = Get-HelpStringsTable -ResRoot $ResRoot -Locale $Locale
        $sortedKeys = @($labelKeys)
        [Array]::Sort($sortedKeys, [StringComparer]::Ordinal)
        foreach ($k in $sortedKeys) {
            $val = if ($strings.ContainsKey($k)) { $strings[$k] } else { '' }
            $parts.Add("string:$Locale`:$k=" + (Get-HelpNormalizedSha256 -Text $val))
        }
    }

    if ($viewIds.Count -gt 0 -and (Test-FmsFileDoPath -LiteralPath $ResRoot -PathType Container)) {
        $escaped = @($viewIds | ForEach-Object { [regex]::Escape($_) })
        [Array]::Sort($escaped, [StringComparer]::Ordinal)
        $idPattern = 'android:id="@\+?id/(?:' + ($escaped -join '|') + ')"'
        $layoutDirs = @(Get-FmsFileDoChildItem -LiteralPath $ResRoot -Directory -Filter 'layout*' -ErrorAction SilentlyContinue | Sort-Object Name)
        $matchedLayouts = [System.Collections.Generic.List[string]]::new()
        foreach ($dir in $layoutDirs) {
            foreach ($file in @(Get-FmsFileDoChildItem -LiteralPath $dir.FullName -Filter '*.xml' -File | Sort-Object Name)) {
                $xml = (Read-FmsFileDoText ($file.FullName))
                if ([regex]::IsMatch($xml, $idPattern)) {
                    $rel = "$($dir.Name)/$($file.Name)"
                    $matchedLayouts.Add("layout:$rel=" + (Get-HelpNormalizedSha256 -Text $xml))
                }
            }
        }
        $matchedLayouts.Sort([StringComparer]::Ordinal)
        foreach ($line in $matchedLayouts) { $parts.Add($line) }
    }

    if ($glyphs.Count -gt 0 -and (Test-FmsFileDoPath -LiteralPath $GlyphRoot -PathType Container)) {
        $sortedGlyphs = @($glyphs)
        [Array]::Sort($sortedGlyphs, [StringComparer]::Ordinal)
        foreach ($g in $sortedGlyphs) {
            $svgPath = Join-Path $GlyphRoot "$g.svg"
            if (Test-FmsFileDoPath -LiteralPath $svgPath -PathType Leaf) {
                $parts.Add("glyph:$g=" + (Get-HelpNormalizedSha256 -Text ((Read-FmsFileDoText ($svgPath)))))
            }
        }
    }

    return Get-HelpNormalizedSha256 -Text ($parts -join "`n")
}

function Read-HelpCaptureManifest {
    param([Parameter(Mandatory)][string]$ImageRoot)
    $records = @{}
    $carryForward = [System.Collections.Generic.List[object]]::new()
    $path = Join-Path $ImageRoot $script:HelpCaptureFileName
    if (-not (Test-FmsFileDoPath -LiteralPath $path -PathType Leaf)) {
        return [pscustomobject]@{ Records = $records; CarryForward = @() }
    }
    # Hashtables, so a missing member reads as nothing under a strict-mode caller and reaches the message below.
    $json = (Read-FmsFileDoText ($path)) | ConvertFrom-Json -AsHashtable
    if ($null -eq $json -or $json['schemaVersion'] -ne 1 -or $json['captures'] -isnot [System.Collections.IDictionary]) {
        throw "${path}: expected schemaVersion 1 with a captures object"
    }
    foreach ($property in $json['captures'].GetEnumerator()) {
        $value = $property.Value
        if ($value -isnot [System.Collections.IDictionary]) { throw "${path}: entry '$($property.Key)' is not an object" }
        $date = $value['date']
        # ConvertFrom-Json may hand a date-like string over as DateTime, whose text form follows the culture.
        if ($date -is [datetime]) { $date = $date.ToString('yyyy-MM-dd', [cultureinfo]::InvariantCulture) }
        $inputsHash = if ($value.ContainsKey('inputsHash') -and $null -ne $value['inputsHash']) { [string]$value['inputsHash'] } else { '' }
        $entry = [pscustomobject]@{
            version    = [string]$value['version']
            date       = [string]$date
            sha256     = [string]$value['sha256']
            inputsHash = $inputsHash
        }
        if ($entry.version -notmatch $script:HelpVersionPattern -or $entry.date -notmatch $script:HelpDatePattern -or
            $entry.sha256 -notmatch $script:HelpSha256Pattern) {
            throw "${path}: entry '$($property.Key)' needs version, date (yyyy-MM-dd) and sha256"
        }
        if ($entry.inputsHash -and $entry.inputsHash -notmatch $script:HelpSha256Pattern) {
            throw "${path}: entry '$($property.Key)' has malformed inputsHash"
        }
        $records[[string]$property.Key] = $entry
    }
    if ($json.ContainsKey('carryForward') -and $null -ne $json['carryForward']) {
        $cfList = @($json['carryForward'])
        for ($i = 0; $i -lt @($cfList).Count; $i++) {
            $cf = $cfList[$i]
            if ($cf -isnot [System.Collections.IDictionary]) { throw "${path}: carryForward[$i] is not an object" }
            $cfDate = $cf['date']
            if ($cfDate -is [datetime]) { $cfDate = $cfDate.ToString('yyyy-MM-dd', [cultureinfo]::InvariantCulture) }
            $priorVer = [string]$cf['priorVersion']
            $targetVer = [string]$cf['targetVersion']
            $cfHash = [string]$cf['inputsHash']
            $priorHash = if ($cf.ContainsKey('priorInputsHash') -and $null -ne $cf['priorInputsHash']) { [string]$cf['priorInputsHash'] } else { '' }
            [string[]]$changed = @()
            if ($cf.ContainsKey('changedPaths') -and $null -ne $cf['changedPaths']) {
                [string[]]$changed = @($cf['changedPaths'] | ForEach-Object { [string]$_ } | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
            }
            $reason = if ($cf.ContainsKey('reason') -and $null -ne $cf['reason']) { ([string]$cf['reason']).Trim() } else { '' }
            if ($priorVer -notmatch $script:HelpVersionPattern -or $targetVer -notmatch $script:HelpVersionPattern -or
                $cfHash -notmatch $script:HelpSha256Pattern -or ([string]$cfDate) -notmatch $script:HelpDatePattern -or
                @($changed).Count -eq 0 -or [string]::IsNullOrWhiteSpace($reason)) {
                throw "${path}: carryForward[$i] needs priorVersion, targetVersion, inputsHash, changedPaths, reason and date"
            }
            if ($priorHash -and $priorHash -notmatch $script:HelpSha256Pattern) {
                throw "${path}: carryForward[$i] has malformed priorInputsHash"
            }
            $carryForward.Add([pscustomobject]@{
                priorVersion    = $priorVer
                priorInputsHash = $priorHash
                targetVersion   = $targetVer
                inputsHash      = $cfHash
                changedPaths    = $changed
                reason          = $reason
                date            = [string]$cfDate
                imageName       = if ($cf.ContainsKey('imageName') -and $null -ne $cf['imageName']) { [string]$cf['imageName'] } else { '' }
                helpId          = if ($cf.ContainsKey('helpId') -and $null -ne $cf['helpId']) { [string]$cf['helpId'] } else { '' }
                locale          = if ($cf.ContainsKey('locale') -and $null -ne $cf['locale']) { [string]$cf['locale'] } else { '' }
            })
        }
    }
    return [pscustomobject]@{ Records = $records; CarryForward = @($carryForward) }
}

function Read-HelpCaptureRecords {
    param([Parameter(Mandatory)][string]$ImageRoot)
    return (Read-HelpCaptureManifest -ImageRoot $ImageRoot).Records
}

function Set-HelpCaptureRecord {
    param(
        [Parameter(Mandatory)][string]$ImageRoot,
        [Parameter(Mandatory)][string]$ImageName,
        [Parameter(Mandatory)][string]$Version,
        [Parameter(Mandatory)][string]$Date,
        [string]$InputsHash = ''
    )
    $image = Join-Path $ImageRoot $ImageName
    if (-not (Test-FmsFileDoPath -LiteralPath $image -PathType Leaf)) { throw "no image to record: $image" }
    if ($Version -notmatch $script:HelpVersionPattern) { throw "not a recordable version: '$Version'" }
    if ($Date -notmatch $script:HelpDatePattern) { throw "not a yyyy-MM-dd date: '$Date'" }
    if ($InputsHash -and $InputsHash -notmatch $script:HelpSha256Pattern) { throw "not a valid inputsHash: '$InputsHash'" }
    $manifest = Read-HelpCaptureManifest -ImageRoot $ImageRoot
    $records = $manifest.Records
    $records[$ImageName] = [pscustomobject]@{
        version    = $Version
        date       = $Date
        sha256     = Get-FmsFileDoSha256 -Path $image
        inputsHash = $InputsHash
    }
    [string[]]$names = @($records.Keys)
    [Array]::Sort($names, [StringComparer]::Ordinal)
    $captures = [ordered]@{}
    foreach ($name in $names) {
        $entry = $records[$name]
        $obj = [ordered]@{ version = $entry.version; date = $entry.date; sha256 = $entry.sha256 }
        if ($entry.inputsHash) { $obj['inputsHash'] = $entry.inputsHash }
        $captures[$name] = $obj
    }
    $rootObj = [ordered]@{ schemaVersion = 1; captures = $captures }
    if (@($manifest.CarryForward).Count -gt 0) {
        $cfOut = [System.Collections.Generic.List[object]]::new()
        foreach ($cf in $manifest.CarryForward) {
            $item = [ordered]@{
                priorVersion  = $cf.priorVersion
                targetVersion = $cf.targetVersion
                inputsHash    = $cf.inputsHash
                changedPaths  = @($cf.changedPaths)
                reason        = $cf.reason
                date          = $cf.date
            }
            if ($cf.priorInputsHash) { $item['priorInputsHash'] = $cf.priorInputsHash }
            if ($cf.imageName) { $item['imageName'] = $cf.imageName }
            if ($cf.helpId) { $item['helpId'] = $cf.helpId }
            if ($cf.locale) { $item['locale'] = $cf.locale }
            $cfOut.Add($item)
        }
        $rootObj['carryForward'] = @($cfOut)
    }
    $text = ($rootObj | ConvertTo-Json -Depth 6).Replace("`r`n", "`n") + "`n"
    $path = Join-Path $ImageRoot $script:HelpCaptureFileName
    (Write-FmsFileDoText ($path) ($text) ([System.Text.UTF8Encoding]::new($false)))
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
        if (-not (Test-FmsFileDoPath -LiteralPath $path -PathType Leaf)) { return }
        if ((Get-FmsFileDoSha256 -Path $path -Upper) -ne $Records[$name].sha256.ToUpperInvariant()) { return }
        $entries.Add($Records[$name])
    }
    return @($entries | Sort-Object -Property date, @{ Expression = { [version]$_.version } })[0]
}

function Test-HelpCaptureFreshness {
    param(
        [Parameter(Mandatory)][string]$RepoRoot,
        [Parameter(Mandatory)][string]$ImageRoot,
        [string]$TargetVersion = '',
        [string]$SentinelVersion = '',
        [string]$SourceRoot = '',
        [string]$ResRoot = '',
        [string]$GlyphRoot = '',
        [switch]$RequireInputsHash
    )
    $manifest = Read-HelpCaptureManifest -ImageRoot $ImageRoot
    $records = $manifest.Records
    $carryForward = @($manifest.CarryForward)
    $findings = [System.Collections.Generic.List[string]]::new()
    $hashCache = @{}
    $checked = 0
    $carried = 0

    $imageHashes = Get-FmsFileDoDirSha256Map -Path $ImageRoot
    $images = @(Get-FmsFileDoChildItem -LiteralPath $ImageRoot -Filter '*.webp' -File -ErrorAction SilentlyContinue | Sort-Object Name)
    foreach ($img in $images) {
        if ($img.Name -notmatch '^(?<help>.+)-(?<locale>[a-z]{2}(?:-[A-Za-z]+)?)-(?<theme>light|dark)\.webp$') { continue }
        $checked++
        $helpId = $Matches['help']
        $locale = $Matches['locale']
        $name = $img.Name

        if (-not $records.ContainsKey($name)) {
            $findings.Add("UNRECORDED $name")
            continue
        }
        $entry = $records[$name]
        $actualSha = if ($imageHashes.ContainsKey($name)) { $imageHashes[$name] } else { Get-FmsFileDoSha256 -Path $img.FullName }
        if ($actualSha -cne $entry.sha256) {
            $findings.Add("IMAGE-HASH-MISMATCH $name (recorded $($entry.sha256), disk $actualSha)")
            continue
        }
        if ($SentinelVersion -and $entry.version -ceq $SentinelVersion) {
            $findings.Add("SENTINEL-VERSION $name (version $($entry.version) equals build sentinel)")
            continue
        }

        $cacheKey = "$helpId|$locale"
        if (-not $hashCache.ContainsKey($cacheKey)) {
            $hashCache[$cacheKey] = Get-HelpCaptureInputsHash -RepoRoot $RepoRoot -HelpId $helpId -Locale $locale -SourceRoot $SourceRoot -ResRoot $ResRoot -GlyphRoot $GlyphRoot
        }
        $currentHash = $hashCache[$cacheKey]

        if (($RequireInputsHash -or $TargetVersion) -and [string]::IsNullOrWhiteSpace($entry.inputsHash)) {
            $findings.Add("MISSING-INPUTS-HASH $name (record lacks inputsHash)")
            continue
        }

        $inputsMatch = ([string]::IsNullOrWhiteSpace($entry.inputsHash) -or ($entry.inputsHash -ceq $currentHash))
        $versionMatch = ([string]::IsNullOrWhiteSpace($TargetVersion) -or ($entry.version -ceq $TargetVersion))
        if ($inputsMatch -and $versionMatch) { continue }

        # CONTEXT-HELP 0.8 section 13 item S: hash-bound carry-forward attestation.
        $matchedCf = $null
        foreach ($cf in $carryForward) {
            if ($cf.imageName -and $cf.imageName -cne $name) { continue }
            if ($cf.helpId -and $cf.helpId -cne $helpId) { continue }
            if ($cf.locale -and $cf.locale -cne $locale) { continue }
            if ($cf.priorVersion -cne $entry.version) { continue }
            if ($TargetVersion -and $cf.targetVersion -cne $TargetVersion) { continue }
            if ($cf.inputsHash -cne $currentHash) { continue }
            if ($cf.priorInputsHash -and $entry.inputsHash -and ($cf.priorInputsHash -cne $entry.inputsHash)) { continue }
            $matchedCf = $cf
            break
        }
        if ($null -ne $matchedCf) {
            $carried++
            continue
        }

        if (-not $inputsMatch) {
            $findings.Add("STALE-INPUTS $name (recorded $($entry.inputsHash), current $currentHash)")
        } else {
            $findings.Add("VERSION-MISMATCH $name (recorded $($entry.version), target $TargetVersion)")
        }
    }

    return [pscustomobject]@{
        Passed         = ($findings.Count -eq 0)
        Checked        = $checked
        CarriedForward = $carried
        Findings       = @($findings)
    }
}
