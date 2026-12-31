<#
.SYNOPSIS
  Change-based section selection and carry-forward for the Maestro suite (FMSAND-5703).

.DESCRIPTION
  Dot-sourced by maestro/run-tests.ps1, scripts/devtest/prerelease-device-half.ps1, and the
  hermetic contract suite scripts/devtest/maestro-walk-sections.tests/Run-Tests.ps1.

  Maps Maestro flows to product sections declared in maestro/walk-sections.json, computes
  deterministic SHA-256 hashes over each section's source, layout, string, and flow files plus
  shared global inputs, selects only sections changed or incomplete since last-valid-pass.json,
  merges carried passing flows back into the suite result, and updates last-valid-pass.json per
  passing section.

  Exit codes: none - a library defines functions and returns to its caller.
#>

$fmsGuard = "$PSScriptRoot/../../scripts/utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

. (Join-Path $PSScriptRoot '..\..\scripts\utils\filedo-cli.ps1')

function ConvertTo-WalkRelativePath {
    param(
        [Parameter(Mandatory)][string]$RepoRoot,
        [Parameter(Mandatory)][string]$Path
    )
    $rootNorm = [System.IO.Path]::GetFullPath($RepoRoot).TrimEnd('\', '/')
    $fullNorm = [System.IO.Path]::GetFullPath($Path)
    if ($fullNorm.StartsWith($rootNorm + [System.IO.Path]::DirectorySeparatorChar, [System.StringComparison]::OrdinalIgnoreCase)) {
        return ($fullNorm.Substring($rootNorm.Length + 1) -replace '\\', '/')
    }
    return ($Path -replace '\\', '/')
}

function ConvertTo-WalkStringMap {
    param($InputObject)
    $map = [ordered]@{}
    if ($null -eq $InputObject) { return $map }
    if ($InputObject -is [System.Collections.IDictionary]) {
        foreach ($k in ($InputObject.Keys | Sort-Object)) {
            $map[[string]$k] = [string]$InputObject[$k]
        }
        return $map
    }
    foreach ($prop in ($InputObject.PSObject.Properties | Sort-Object Name)) {
        $map[[string]$prop.Name] = [string]$prop.Value
    }
    return $map
}

function Get-WalkPropertyValue {
    param($Object, [string]$Name, $Default = $null)
    if ($null -eq $Object) { return $Default }
    if ($Object -is [System.Collections.IDictionary]) {
        if ($Object.Contains($Name)) { return $Object[$Name] }
        return $Default
    }
    $prop = $Object.PSObject.Properties[$Name]
    if ($prop) { return $prop.Value }
    return $Default
}

function Get-WalkTextSha256Hex16 {
    param([Parameter(Mandatory)][string]$Text)
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $bytes = [System.Text.UTF8Encoding]::new($false).GetBytes($Text)
        $hash = $sha.ComputeHash($bytes)
        return ([System.BitConverter]::ToString($hash)).Replace('-', '').ToLowerInvariant().Substring(0, 16)
    } finally {
        $sha.Dispose()
    }
}

function Read-WalkSectionsConfig {
    param([Parameter(Mandatory)][string]$Path)
    if (-not (Test-FmsFileDoPath -LiteralPath $Path -PathType Leaf)) {
        throw "walk sections config not found: $Path"
    }
    $raw = Get-FmsFileDoContent -LiteralPath $Path -Raw -Encoding utf8NoBOM
    $cfg = $raw | ConvertFrom-Json
    $schema = Get-WalkPropertyValue -Object $cfg -Name 'schemaVersion'
    if ([int]$schema -ne 1) {
        throw "walk sections config unsupported schemaVersion '$schema' (expected 1): $Path"
    }
    $globalPaths = @((Get-WalkPropertyValue -Object $cfg -Name 'globalPaths' -Default @()) |
        ForEach-Object { ([string]$_).Trim() -replace '\\', '/' } |
        Where-Object { $_ })

    $rawSections = @(Get-WalkPropertyValue -Object $cfg -Name 'sections' -Default @())
    if ($rawSections.Count -eq 0) {
        throw "walk sections config defines no sections: $Path"
    }

    $seenSectionIds = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    $flowToSection = @{}
    $leafCounts = @{}
    $sections = [System.Collections.Generic.List[object]]::new()

    foreach ($sec in $rawSections) {
        $id = ([string](Get-WalkPropertyValue -Object $sec -Name 'id' -Default '')).Trim()
        if (-not $id) { throw "walk section entry missing id in $Path" }
        if (-not $seenSectionIds.Add($id)) { throw "duplicate walk section id '$id' in $Path" }

        $flows = @((Get-WalkPropertyValue -Object $sec -Name 'flows' -Default @()) |
            ForEach-Object { (([string]$_).Trim() -replace '\\', '/').TrimStart('./') } |
            Where-Object { $_ })
        $paths = @((Get-WalkPropertyValue -Object $sec -Name 'paths' -Default @()) |
            ForEach-Object { (([string]$_).Trim() -replace '\\', '/').TrimStart('./') } |
            Where-Object { $_ })
        if ($flows.Count -eq 0) { throw "walk section '$id' has no flows in $Path" }
        if ($paths.Count -eq 0) { throw "walk section '$id' has no paths in $Path" }

        foreach ($f in $flows) {
            if ($flowToSection.ContainsKey($f)) {
                throw "flow '$f' is mapped to both '$($flowToSection[$f])' and '$id' in $Path"
            }
            $flowToSection[$f] = $id
            $leaf = [System.IO.Path]::GetFileName($f)
            if (-not $leafCounts.ContainsKey($leaf)) { $leafCounts[$leaf] = 0 }
            $leafCounts[$leaf]++
        }

        $sections.Add([pscustomobject]@{
            id          = $id
            description = [string](Get-WalkPropertyValue -Object $sec -Name 'description' -Default '')
            flows       = $flows
            paths       = $paths
        })
    }

    $leafToSection = @{}
    foreach ($sec in $sections) {
        foreach ($f in $sec.flows) {
            $leaf = [System.IO.Path]::GetFileName($f)
            if ($leafCounts[$leaf] -eq 1) {
                $leafToSection[$leaf] = $sec.id
            }
        }
    }

    return [pscustomobject]@{
        schemaVersion = 1
        globalPaths   = $globalPaths
        sections      = @($sections)
        flowToSection = $flowToSection
        leafToSection = $leafToSection
    }
}

function Expand-WalkSectionFiles {
    param(
        [Parameter(Mandatory)][string]$RepoRoot,
        [string[]]$Patterns = @()
    )
    $byRel = [System.Collections.Generic.Dictionary[string, object]]::new([StringComparer]::OrdinalIgnoreCase)
    $masks = [System.Collections.Generic.List[string]]::new()

    foreach ($pattern in @($Patterns)) {
        if ([string]::IsNullOrWhiteSpace($pattern)) { continue }
        $norm = ($pattern.Trim() -replace '\\', '/').TrimStart('./')
        $nativePattern = $norm -replace '/', [System.IO.Path]::DirectorySeparatorChar
        $candidate = Join-Path $RepoRoot $nativePattern

        if ($norm.IndexOfAny([char[]]@('*', '?')) -ge 0) {
            # Asked all at once after the loop; the result is sorted by path, so the order does not matter.
            $masks.Add($candidate)
        } elseif (Test-FmsFileDoPath -LiteralPath $candidate -PathType Container) {
            $files = @(Get-FmsFileDoChildItem -LiteralPath $candidate -Recurse -File -ErrorAction SilentlyContinue)
            foreach ($item in $files) {
                $rel = ConvertTo-WalkRelativePath -RepoRoot $RepoRoot -Path $item.FullName
                if (-not $byRel.ContainsKey($rel)) {
                    $byRel[$rel] = [pscustomobject]@{ RelPath = $rel; FullPath = $item.FullName }
                }
            }
        } elseif (Test-FmsFileDoPath -LiteralPath $candidate -PathType Leaf) {
            $item = Get-Item -LiteralPath $candidate
            $rel = ConvertTo-WalkRelativePath -RepoRoot $RepoRoot -Path $item.FullName
            if (-not $byRel.ContainsKey($rel)) {
                $byRel[$rel] = [pscustomobject]@{ RelPath = $rel; FullPath = $item.FullName }
            }
        }
    }

    foreach ($item in @(Get-FmsFileDoMatchedFile -Pattern $masks.ToArray())) {
        $rel = ConvertTo-WalkRelativePath -RepoRoot $RepoRoot -Path $item.FullName
        if (-not $byRel.ContainsKey($rel)) {
            $byRel[$rel] = [pscustomobject]@{ RelPath = $rel; FullPath = $item.FullName }
        }
    }

    $sorted = @($byRel.Values | Sort-Object RelPath)
    return , $sorted
}

function Get-WalkFileHashes {
    param(
        [Parameter(Mandatory)][string]$RepoRoot,
        [string[]]$Patterns = @()
    )
    $expanded = Expand-WalkSectionFiles -RepoRoot $RepoRoot -Patterns $Patterns
    $filesMap = [ordered]@{}
    $builder = [System.Text.StringBuilder]::new()
    $hashes = Get-FmsFileDoHashMap -Path @($expanded | ForEach-Object { $_.FullPath })
    foreach ($entry in $expanded) {
        $hex16 = $hashes[[System.IO.Path]::GetFullPath($entry.FullPath)].Substring(0, 16)
        $filesMap[$entry.RelPath] = $hex16
        [void]$builder.Append($entry.RelPath).Append('|').Append($hex16).Append("`n")
    }
    $fp = Get-WalkTextSha256Hex16 -Text $builder.ToString()
    return [ordered]@{
        fingerprint = $fp
        fileCount   = $filesMap.Count
        files       = $filesMap
    }
}

function Compare-WalkFileHashes {
    param(
        $PreviousFiles,
        $CurrentFiles
    )
    $prevMap = ConvertTo-WalkStringMap -InputObject $PreviousFiles
    $currMap = ConvertTo-WalkStringMap -InputObject $CurrentFiles

    $added = [System.Collections.Generic.List[string]]::new()
    $modified = [System.Collections.Generic.List[string]]::new()
    $removed = [System.Collections.Generic.List[string]]::new()

    foreach ($k in $currMap.Keys) {
        if (-not $prevMap.Contains($k)) {
            $added.Add($k)
        } elseif ($prevMap[$k] -cne $currMap[$k]) {
            $modified.Add($k)
        }
    }
    foreach ($k in $prevMap.Keys) {
        if (-not $currMap.Contains($k)) {
            $removed.Add($k)
        }
    }

    $addedArr = @($added | Sort-Object)
    $modifiedArr = @($modified | Sort-Object)
    $removedArr = @($removed | Sort-Object)
    $allArr = @((@($addedArr) + @($modifiedArr) + @($removedArr)) | Sort-Object -Unique)

    return [ordered]@{
        changed    = ($allArr.Count -gt 0)
        added      = $addedArr
        modified   = $modifiedArr
        removed    = $removedArr
        allChanged = $allArr
    }
}

function Read-WalkLastValidPass {
    param([Parameter(Mandatory)][string]$Path)
    if (-not (Test-FmsFileDoPath -LiteralPath $Path -PathType Leaf)) { return $null }
    try {
        $raw = Get-FmsFileDoContent -LiteralPath $Path -Raw -Encoding utf8NoBOM
        if ([string]::IsNullOrWhiteSpace($raw)) { return $null }
        $doc = $raw | ConvertFrom-Json
        $schema = Get-WalkPropertyValue -Object $doc -Name 'schemaVersion'
        if ([int]$schema -ne 1) { return $null }
        if ($null -eq (Get-WalkPropertyValue -Object $doc -Name 'sections')) { return $null }
        return $doc
    } catch {
        return $null
    }
}

function Select-ChangedWalkFlows {
    param(
        [Parameter(Mandatory)][string]$RepoRoot,
        [Parameter(Mandatory)]$Config,
        [object[]]$ResolvedFlows = @(),
        $LastValidPass = $null,
        [string[]]$PreviouslyFailed = @(),
        [switch]$FullWalk
    )

    $globalState = Get-WalkFileHashes -RepoRoot $RepoRoot -Patterns $Config.globalPaths
    $prevGlobalObj = Get-WalkPropertyValue -Object $LastValidPass -Name 'global'
    $prevGlobalFiles = Get-WalkPropertyValue -Object $prevGlobalObj -Name 'files'
    $globalDiff = if ($null -ne $prevGlobalObj) {
        Compare-WalkFileHashes -PreviousFiles $prevGlobalFiles -CurrentFiles $globalState.files
    } else {
        [ordered]@{ changed = $true; added = @(); modified = @(); removed = @(); allChanged = @() }
    }

    $failedSet = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    foreach ($name in @($PreviouslyFailed)) {
        if (-not [string]::IsNullOrWhiteSpace($name)) { [void]$failedSet.Add($name.Trim()) }
    }

    $sectionFlows = @{}
    foreach ($sec in $Config.sections) {
        $sectionFlows[$sec.id] = [System.Collections.Generic.List[object]]::new()
    }
    $unmappedFlowFiles = [System.Collections.Generic.List[object]]::new()
    $unmappedRelPaths = [System.Collections.Generic.List[string]]::new()

    foreach ($flowFile in @($ResolvedFlows)) {
        if ($null -eq $flowFile) { continue }
        $rel = ConvertTo-WalkRelativePath -RepoRoot $RepoRoot -Path $flowFile.FullName
        $secId = $null
        if ($Config.flowToSection.ContainsKey($rel)) {
            $secId = $Config.flowToSection[$rel]
        } elseif ($Config.leafToSection.ContainsKey($flowFile.Name)) {
            $secId = $Config.leafToSection[$flowFile.Name]
        }
        if ($secId) {
            $sectionFlows[$secId].Add($flowFile)
        } else {
            $unmappedFlowFiles.Add($flowFile)
            $unmappedRelPaths.Add($rel)
        }
    }

    $prevSectionsObj = Get-WalkPropertyValue -Object $LastValidPass -Name 'sections'
    $flowsToRun = [System.Collections.Generic.List[object]]::new()
    $carriedFlows = [System.Collections.Generic.List[object]]::new()
    $selectedSections = [System.Collections.Generic.List[object]]::new()
    $carriedSections = [System.Collections.Generic.List[object]]::new()
    $sectionStates = [ordered]@{}

    foreach ($sec in $Config.sections) {
        $secFiles = @($sectionFlows[$sec.id])
        if ($secFiles.Count -eq 0) { continue }

        $secFlowRelPaths = @($secFiles | ForEach-Object { ConvertTo-WalkRelativePath -RepoRoot $RepoRoot -Path $_.FullName })
        $secFlowNames = @($secFiles | ForEach-Object { $_.Name })
        $secState = Get-WalkFileHashes -RepoRoot $RepoRoot -Patterns (@($sec.paths) + @($secFlowRelPaths))
        $sectionStates[$sec.id] = [ordered]@{
            fingerprint = $secState.fingerprint
            fileCount   = $secState.fileCount
            files       = $secState.files
            flows       = $secFlowNames
        }

        $priorSec = Get-WalkPropertyValue -Object $prevSectionsObj -Name $sec.id
        $priorGlobalFp = [string](Get-WalkPropertyValue -Object $priorSec -Name 'globalFingerprint' -Default '')
        $priorSecFp = [string](Get-WalkPropertyValue -Object $priorSec -Name 'fingerprint' -Default '')
        $priorFlowsObj = Get-WalkPropertyValue -Object $priorSec -Name 'flows'
        $priorFilesObj = Get-WalkPropertyValue -Object $priorSec -Name 'files'
        $priorStamp = [string](Get-WalkPropertyValue -Object $priorSec -Name 'stamp' -Default '')
        $priorRecordedAt = [string](Get-WalkPropertyValue -Object $priorSec -Name 'recordedAt' -Default '')

        $failedInSec = @($secFlowNames | Where-Object { $failedSet.Contains($_) })
        $missingOrFailedPrior = @()
        $priorFlowMap = @{}
        if ($null -ne $priorFlowsObj) {
            foreach ($fn in $secFlowNames) {
                $pf = Get-WalkPropertyValue -Object $priorFlowsObj -Name $fn
                if ($null -eq $pf) {
                    $missingOrFailedPrior += $fn
                    continue
                }
                $pfPass = [bool](Get-WalkPropertyValue -Object $pf -Name 'pass' -Default $false)
                $pfStatus = [string](Get-WalkPropertyValue -Object $pf -Name 'status' -Default '')
                if (-not $pfPass -or $pfStatus -cne 'pass') {
                    $missingOrFailedPrior += $fn
                    continue
                }
                $priorFlowMap[$fn] = $pf
            }
        } else {
            $missingOrFailedPrior = @($secFlowNames)
        }

        $secDiff = if ($null -ne $priorSec) {
            Compare-WalkFileHashes -PreviousFiles $priorFilesObj -CurrentFiles $secState.files
        } else {
            [ordered]@{ changed = $true; added = @(); modified = @(); removed = @(); allChanged = @() }
        }

        $canCarry = (-not $FullWalk) -and
            ($null -ne $LastValidPass) -and
            ($null -ne $priorSec) -and
            ($priorGlobalFp -ceq $globalState.fingerprint) -and
            ($priorSecFp -ceq $secState.fingerprint) -and
            ($failedInSec.Count -eq 0) -and
            ($missingOrFailedPrior.Count -eq 0)

        if ($canCarry) {
            $carriedSections.Add([ordered]@{
                id              = $sec.id
                reason          = "unchanged since $priorStamp"
                priorStamp      = $priorStamp
                priorRecordedAt = $priorRecordedAt
                fingerprint     = $secState.fingerprint
                flows           = $secFlowNames
            })
            foreach ($ff in $secFiles) {
                $pf = $priorFlowMap[$ff.Name]
                $carriedFlows.Add([ordered]@{
                    flow                  = $ff.Name
                    pass                  = $true
                    status                = 'pass'
                    skipReason            = $null
                    log                   = (Get-WalkPropertyValue -Object $pf -Name 'log')
                    attempts              = 0
                    firstAttemptStatus    = $null
                    firstAttemptLog       = $null
                    flaky                 = $false
                    advisory              = (Get-WalkPropertyValue -Object $pf -Name 'advisory')
                    carried               = $true
                    carriedFromStamp      = $priorStamp
                    carriedFromRecordedAt = $priorRecordedAt
                    section               = $sec.id
                })
            }
        } else {
            $reasons = [System.Collections.Generic.List[string]]::new()
            $changedList = @()
            if ($FullWalk) {
                $reasons.Add('full-walk requested')
            } elseif ($null -eq $LastValidPass -or $null -eq $priorSec) {
                $reasons.Add('no prior valid pass recorded')
            } else {
                if ($priorGlobalFp -cne $globalState.fingerprint) {
                    $gNames = @($globalDiff.allChanged | Select-Object -First 5)
                    $reasons.Add("global inputs changed ($($gNames -join ', '))")
                }
                if ($priorSecFp -cne $secState.fingerprint) {
                    $changedList = @($secDiff.allChanged)
                    $reasons.Add("$($changedList.Count) file(s) changed")
                }
                if ($failedInSec.Count -gt 0) {
                    $reasons.Add("previously failed ($($failedInSec -join ', '))")
                }
                if ($missingOrFailedPrior.Count -gt 0) {
                    $reasons.Add("prior pass incomplete or missing flow ($($missingOrFailedPrior -join ', '))")
                }
                if ($reasons.Count -eq 0) {
                    $reasons.Add('section invalidated')
                }
            }

            $selectedSections.Add([ordered]@{
                id           = $sec.id
                reason       = ($reasons -join '; ')
                changedFiles = $changedList
                fingerprint  = $secState.fingerprint
                flows        = $secFlowNames
            })
            foreach ($ff in $secFiles) {
                $flowsToRun.Add($ff)
            }
        }
    }

    foreach ($uf in $unmappedFlowFiles) {
        $flowsToRun.Add($uf)
    }
    if ($unmappedFlowFiles.Count -gt 0) {
        $selectedSections.Add([ordered]@{
            id           = 'unmapped'
            reason       = 'unmapped flow(s) always run'
            changedFiles = @($unmappedRelPaths)
            fingerprint  = ''
            flows        = @($unmappedFlowFiles | ForEach-Object { $_.Name })
        })
    }

    return [ordered]@{
        mode               = $(if ($FullWalk) { 'full-walk' } else { 'changed-only' })
        fullWalk           = [bool]$FullWalk
        globalChanged      = ($null -eq $LastValidPass) -or ($globalDiff.changed)
        globalChangedFiles = @($globalDiff.allChanged)
        globalState        = $globalState
        sectionStates      = $sectionStates
        flowsToRun         = @($flowsToRun)
        carriedFlows       = @($carriedFlows)
        selectedSections   = @($selectedSections)
        carriedSections    = @($carriedSections)
        unmappedFlows      = @($unmappedRelPaths)
    }
}

function Merge-CarriedFlowsIntoResult {
    param(
        [Parameter(Mandatory)]$RunResult,
        [Parameter(Mandatory)]$Plan
    )

    $combined = [System.Collections.Generic.List[object]]::new()
    $seen = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)

    foreach ($f in @(Get-WalkPropertyValue -Object $RunResult -Name 'flows' -Default @())) {
        if ($null -eq $f) { continue }
        $name = [string](Get-WalkPropertyValue -Object $f -Name 'flow')
        if (-not $seen.Add($name)) {
            throw "flow '$name' appears in both fresh run results and carried flows"
        }
        $combined.Add($f)
    }
    foreach ($cf in @($Plan.carriedFlows)) {
        if ($null -eq $cf) { continue }
        $name = [string](Get-WalkPropertyValue -Object $cf -Name 'flow')
        if (-not $seen.Add($name)) {
            throw "flow '$name' appears in both fresh run results and carried flows"
        }
        $combined.Add($cf)
    }

    $total = $combined.Count
    $skipped = @($combined | Where-Object { ([string](Get-WalkPropertyValue -Object $_ -Name 'status')) -eq 'skip' }).Count
    $failed = @($combined | Where-Object {
        (-not [bool](Get-WalkPropertyValue -Object $_ -Name 'pass' -Default $false)) -and
        (([string](Get-WalkPropertyValue -Object $_ -Name 'status')) -ne 'skip')
    }).Count
    $carriedCount = @($Plan.carriedFlows).Count
    $freshCount = $total - $skipped - $carriedCount
    $anyExec = @($combined | Where-Object { ([string](Get-WalkPropertyValue -Object $_ -Name 'status')) -eq 'execError' }).Count -gt 0
    $reason = Get-WalkPropertyValue -Object $RunResult -Name 'reason'
    if (-not $reason -and $anyExec) {
        $reason = 'execution error (no device / runtime) in one or more flows'
    }

    $out = [ordered]@{
        pass         = ($failed -eq 0)
        total        = $total
        failed       = $failed
        skipped      = $skipped
        carried      = $carriedCount
        fresh        = $freshCount
        reason       = $reason
        launcherMode = (Get-WalkPropertyValue -Object $RunResult -Name 'launcherMode' -Default 'unknown')
        flows        = @($combined)
        walkSelection = [ordered]@{
            mode               = $Plan.mode
            ranCount           = $freshCount
            carriedCount       = $carriedCount
            globalChanged      = [bool]$Plan.globalChanged
            globalChangedFiles = @($Plan.globalChangedFiles)
            selectedSections   = @($Plan.selectedSections)
            carriedSections    = @($Plan.carriedSections)
            unmappedFlows      = @($Plan.unmappedFlows)
        }
    }

    foreach ($optKey in @('shard', 'shards', 'device', 'medianStartSeconds')) {
        $val = Get-WalkPropertyValue -Object $RunResult -Name $optKey
        if ($null -ne $val) { $out[$optKey] = $val }
    }

    return $out
}

function Update-WalkLastValidPass {
    param(
        [Parameter(Mandatory)][string]$StatePath,
        [Parameter(Mandatory)]$Plan,
        [Parameter(Mandatory)]$RunResult,
        [Parameter(Mandatory)][string]$Stamp
    )

    $existing = Read-WalkLastValidPass -Path $StatePath
    $sectionsOut = [ordered]@{}
    if ($null -ne $existing) {
        $existingSections = Get-WalkPropertyValue -Object $existing -Name 'sections'
        if ($null -ne $existingSections) {
            if ($existingSections -is [System.Collections.IDictionary]) {
                foreach ($k in $existingSections.Keys) { $sectionsOut[[string]$k] = $existingSections[$k] }
            } else {
                foreach ($prop in $existingSections.PSObject.Properties) { $sectionsOut[$prop.Name] = $prop.Value }
            }
        }
    }

    $flowResultsByName = @{}
    foreach ($f in @(Get-WalkPropertyValue -Object $RunResult -Name 'flows' -Default @())) {
        if ($null -eq $f) { continue }
        $name = [string](Get-WalkPropertyValue -Object $f -Name 'flow')
        if ($name) { $flowResultsByName[$name] = $f }
    }

    $nowStamp = (Get-Date).ToString('s')

    foreach ($sel in @($Plan.selectedSections)) {
        $secId = [string]$sel.id
        if ($secId -eq 'unmapped') { continue }
        if (-not $Plan.sectionStates.Contains($secId)) { continue }
        $secState = $Plan.sectionStates[$secId]
        $secFlowNames = @($secState.flows)
        if ($secFlowNames.Count -eq 0) { continue }

        $allPassed = $true
        $flowRecords = [ordered]@{}
        foreach ($fn in $secFlowNames) {
            if (-not $flowResultsByName.ContainsKey($fn)) { $allPassed = $false; break }
            $fr = $flowResultsByName[$fn]
            $isCarried = [bool](Get-WalkPropertyValue -Object $fr -Name 'carried' -Default $false)
            $isPass = [bool](Get-WalkPropertyValue -Object $fr -Name 'pass' -Default $false)
            $status = [string](Get-WalkPropertyValue -Object $fr -Name 'status' -Default '')
            if ($isCarried -or (-not $isPass) -or ($status -cne 'pass')) {
                $allPassed = $false
                break
            }
            $flowRecords[$fn] = [ordered]@{
                pass     = $true
                status   = 'pass'
                log      = (Get-WalkPropertyValue -Object $fr -Name 'log')
                advisory = (Get-WalkPropertyValue -Object $fr -Name 'advisory')
                flaky    = [bool](Get-WalkPropertyValue -Object $fr -Name 'flaky' -Default $false)
            }
        }

        if ($allPassed) {
            $sectionsOut[$secId] = [ordered]@{
                stamp             = $Stamp
                recordedAt        = $nowStamp
                globalFingerprint = $Plan.globalState.fingerprint
                fingerprint       = $secState.fingerprint
                files             = $secState.files
                flows             = $flowRecords
            }
        } elseif ($sectionsOut.Contains($secId)) {
            $sectionsOut.Remove($secId)
        }
    }

    $stateObj = [ordered]@{
        schemaVersion = 1
        updatedAt     = $nowStamp
        global        = [ordered]@{
            fingerprint = $Plan.globalState.fingerprint
            files       = $Plan.globalState.files
        }
        sections      = $sectionsOut
    }

    $dir = Split-Path -Parent $StatePath
    if ($dir -and -not (Test-FmsFileDoPath -LiteralPath $dir -PathType Container)) {
        New-FmsFileDoItem -ItemType Directory -Path $dir -Force | Out-Null
    }
    $tmpPath = "$StatePath.tmp.$([guid]::NewGuid().ToString('N'))"
    $json = ($stateObj | ConvertTo-Json -Depth 8).Replace("`r`n", "`n") + "`n"
    (Write-FmsFileDoText ($tmpPath) ($json) ([System.Text.UTF8Encoding]::new($false)))
    Move-FmsFileDoItem -Source $tmpPath -Destination $StatePath -Replace -Permanent -NoUndo
    return $StatePath
}
