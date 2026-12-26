<#
.SYNOPSIS
    Rename file-service cmdlets and [IO] members in own scripts to FileDO guard calls (FMSAND-6003).

.DESCRIPTION
    Works on the syntax tree, so strings and comments are never touched. A call stays native, and is
    reported, when it sits in a loop (one process per iteration - batch it by hand), in a parameter
    default (runs before the library is loaded) or in a job, thread or remote script block (the
    function is not visible there). Generated forwarders, test folders, the FileDO libraries and
    scripts that define their own matching cmdlet function are skipped whole.

    Supported -Operations values: TestPath, GetContent, SetContent, AddContent, NewItem, IoMembers.
    The inserted or updated loader line falls back to native aliases/functions for every guard
    function referenced in the file when filedo-guard.ps1 is not beside the script.
    Byte order mark and line endings are kept; a result that does not parse is not written.

    Exit codes: 0 done, 1 a file failed to convert, 2 no input file.

.PARAMETER Path
    One or more files or directories to scan (comma-separated allowed).

.PARAMETER Operations
    Operations to convert: TestPath, GetContent, SetContent, AddContent, NewItem, IoMembers.
    Default: TestPath.

.PARAMETER IncludeLoops
    Also convert calls sitting inside loops (use only when explicitly intended).

.PARAMETER DryRun
    Report planned edits without writing files.

.EXAMPLE
    pwsh -NoProfile -File scripts/utils/convert-to-filedo-guard.ps1 -Path scripts/metrics -DryRun
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string[]]$Path,
    [string[]]$Operations = @('TestPath'),
    [switch]$IncludeLoops,
    [switch]$DryRun
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$allowedOps = @('TestPath', 'GetContent', 'SetContent', 'AddContent', 'NewItem', 'IoMembers')
$opSet = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
foreach ($op in ($Operations -split ',')) {
    $t = $op.Trim()
    if (-not $t) { continue }
    if ($allowedOps -notcontains $t) {
        Write-Error "Unknown -Operations value '$t'. Allowed: $($allowedOps -join ', ')" -ErrorAction Continue
        exit 2
    }
    [void]$opSet.Add($t)
}

$library = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot 'filedo-guard.ps1'))
$files = @(foreach ($p in ($Path -split ',')) {
        $full = (Resolve-Path -LiteralPath $p).ProviderPath
        if ([IO.Directory]::Exists($full)) { [IO.Directory]::EnumerateFiles($full, '*.ps1', 'AllDirectories') } else { $full }
    })
if (-not $files.Count) { Write-Host 'no input file'; exit 2 }

$detached = 'Start-Job', 'Start-ThreadJob', 'Invoke-Command', 'icm', 'sajb'

$cmdRenameMap = @{}
if ($opSet.Contains('TestPath'))   { $cmdRenameMap['Test-Path']   = 'Test-FmsFileDoPath' }
if ($opSet.Contains('GetContent')) { $cmdRenameMap['Get-Content'] = 'Get-FmsFileDoContent' }
if ($opSet.Contains('SetContent')) { $cmdRenameMap['Set-Content'] = 'Set-FmsFileDoContent' }
if ($opSet.Contains('AddContent')) { $cmdRenameMap['Add-Content'] = 'Add-FmsFileDoContent' }
if ($opSet.Contains('NewItem'))    { $cmdRenameMap['New-Item']    = 'New-FmsFileDoItem' }

$fallbackByGuard = [ordered]@{
    'Test-FmsFileDoPath'   = 'Set-Alias -Name Test-FmsFileDoPath -Value Test-Path'
    'Get-FmsFileDoContent' = 'Set-Alias -Name Get-FmsFileDoContent -Value Get-Content'
    'Set-FmsFileDoContent' = 'Set-Alias -Name Set-FmsFileDoContent -Value Set-Content'
    'Add-FmsFileDoContent' = 'Set-Alias -Name Add-FmsFileDoContent -Value Add-Content'
    'New-FmsFileDoItem'    = 'Set-Alias -Name New-FmsFileDoItem -Value New-Item'
    'Read-FmsFileDoText'   = 'function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }'
    'Read-FmsFileDoLines'  = 'function Read-FmsFileDoLines { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllLines($Path,$Encoding) } else { [IO.File]::ReadAllLines($Path) } }'
    'Write-FmsFileDoText'  = 'function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } }'
    'Add-FmsFileDoAppendedText' = 'function Add-FmsFileDoAppendedText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::AppendAllText($Path,$Content,$Encoding) } else { [IO.File]::AppendAllText($Path,$Content) } }'
}

function Test-InIteration($Node) {
    for ($up = $Node.Parent; $up; $up = $up.Parent) {
        if ($up -is [System.Management.Automation.Language.LoopStatementAst]) { return $true }
        if ($up -is [System.Management.Automation.Language.CommandAst] -and "$($up.GetCommandName())" -in 'ForEach-Object', '%', 'foreach', 'Where-Object', '?', 'where') { return $true }
    }
    return $false
}

# Functions of this file that are called once per item, directly or through another such function.
function Get-RepeatedFunctionName($Ast) {
    $calls = @($Ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.CommandAst] }, $true))
    $defined = @($Ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.FunctionDefinitionAst] }, $true))
    $names = @($defined | ForEach-Object Name)
    $repeated = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    do {
        $grown = $false
        foreach ($call in $calls) {
            $name = "$($call.GetCommandName())"
            if ($name -notin $names -or $repeated.Contains($name)) { continue }
            $perItem = Test-InIteration $call
            for ($up = $call.Parent; $up -and -not $perItem; $up = $up.Parent) {
                if ($up -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $repeated.Contains($up.Name)) { $perItem = $true }
            }
            if ($perItem) { $null = $repeated.Add($name); $grown = $true }
        }
    } while ($grown)
    return , $repeated
}

function Get-StayReason($Node, $Repeated) {
    $cur = $Node.Parent
    $inLoop = $false
    while ($cur) {
        if ($cur -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $Repeated.Contains($cur.Name)) { $inLoop = $true }
        if ($cur -is [System.Management.Automation.Language.ParamBlockAst]) { return 'param-default' }
        if ($cur -is [System.Management.Automation.Language.LoopStatementAst]) { $inLoop = $true }
        if ($cur -is [System.Management.Automation.Language.CommandAst]) {
            $name = "$($cur.GetCommandName())"
            if ($name -in $detached) { return 'detached-block' }
            if ($name -in 'ForEach-Object', '%', 'foreach', 'Where-Object', '?', 'where') {
                if ($cur.Extent.Text -match '(?i)\s-Parallel\b') { return 'detached-block' }
                $inLoop = $true
            }
        }
        if ($cur -is [System.Management.Automation.Language.InvokeMemberExpressionAst] -and "$($cur.Member.Extent.Text)" -in 'AddScript') { return 'detached-block' }
        $cur = $cur.Parent
    }
    if ($inLoop -and -not $IncludeLoops) { return 'loop' }
    return $null
}

function Test-NewItemIsDirectory($Command) {
    $els = @($Command.CommandElements)
    for ($i = 1; $i -lt $els.Count; $i++) {
        $el = $els[$i]
        if ($el -is [System.Management.Automation.Language.CommandParameterAst]) {
            $pn = $el.ParameterName.ToLowerInvariant()
            if ($pn -eq 'itemtype' -or $pn -eq 'type') {
                $valNode = if ($el.Argument) { $el.Argument } elseif ($i + 1 -lt $els.Count) { $els[$i + 1] } else { $null }
                if ($null -eq $valNode) { return $false }
                $val = $valNode.Extent.Text.Trim("'", '"').ToLowerInvariant()
                return ($val -eq 'directory' -or $val -eq 'dir')
            }
        }
    }
    return $false
}

function Convert-IoMemberCall($Node) {
    $typeName = ($Node.Expression.TypeName.Name -replace '^System\.', '').ToLowerInvariant()
    $member = $Node.Member.Extent.Text
    $args = @($Node.Arguments)
    # Never touch the guard bootstrap check or any call inside the loader line itself.
    if ($Node.Extent.Text -match '^\[\s*(?:System\.)?IO\.File\s*\]::Exists\(\s*\$fmsGuard\b') { return $null }
    if ($Node.Extent.StartScriptPosition.Line -match 'if \(\[IO\.File\]::Exists\(\$fmsGuard\)\)') { return $null }

    if ($typeName -eq 'io.file') {
        if ($member -ieq 'Exists' -and $args.Count -eq 1) {
            return "(Test-FmsFileDoPath -LiteralPath ($($args[0].Extent.Text)) -PathType Leaf)"
        }
        if ($member -ieq 'ReadAllText' -and ($args.Count -eq 1 -or $args.Count -eq 2)) {
            $a = "($($args[0].Extent.Text))"
            if ($args.Count -eq 2) { $a += " ($($args[1].Extent.Text))" }
            return "(Read-FmsFileDoText $a)"
        }
        if ($member -ieq 'ReadAllLines' -and ($args.Count -eq 1 -or $args.Count -eq 2)) {
            $a = "($($args[0].Extent.Text))"
            if ($args.Count -eq 2) { $a += " ($($args[1].Extent.Text))" }
            return "@(Read-FmsFileDoLines $a)"
        }
        if ($member -ieq 'WriteAllText' -and ($args.Count -eq 2 -or $args.Count -eq 3)) {
            $a = "($($args[0].Extent.Text)) ($($args[1].Extent.Text))"
            if ($args.Count -eq 3) { $a += " ($($args[2].Extent.Text))" }
            return "(Write-FmsFileDoText $a)"
        }
        if ($member -ieq 'AppendAllText' -and ($args.Count -eq 2 -or $args.Count -eq 3)) {
            $a = "($($args[0].Extent.Text)) ($($args[1].Extent.Text))"
            if ($args.Count -eq 3) { $a += " ($($args[2].Extent.Text))" }
            return "(Add-FmsFileDoAppendedText $a)"
        }
    }
    elseif ($typeName -eq 'io.directory') {
        if ($member -ieq 'Exists' -and $args.Count -eq 1) {
            return "(Test-FmsFileDoPath -LiteralPath ($($args[0].Extent.Text)) -PathType Container)"
        }
        if ($member -ieq 'CreateDirectory' -and $args.Count -eq 1) {
            return "(New-FmsFileDoItem -ItemType Directory -Force -Path ($($args[0].Extent.Text)))"
        }
    }
    return $null
}

function Build-FallbackClause([string[]]$UsedGuards) {
    $parts = @(foreach ($g in $fallbackByGuard.Keys) {
            if ($UsedGuards -contains $g) { $fallbackByGuard[$g] }
        })
    return ($parts -join '; ')
}

$failed = 0
$totals = @{ files = 0; renamed = 0; loop = 0; 'param-default' = 0; 'detached-block' = 0; 'non-dir' = 0 }
foreach ($file in $files) {
    $name = [IO.Path]::GetFileName($file)
    if ($file -match '[\\/][^\\/]*tests?[\\/]' -or $name -match '(?i)tests\.ps1$' -or $name -in 'filedo-guard.ps1', 'filedo-cli.ps1', 'filedo-cli-steps.ps1', 'test-filedo-cli-steps.ps1', 'convert-to-filedo-guard.ps1') { continue }

    $bytes = [IO.File]::ReadAllBytes($file)
    $bom = $bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF
    $encoding = [Text.UTF8Encoding]::new($false, $true)
    try {
        $offset = if ($bom) { 3 } else { 0 }
        $text = $encoding.GetString($bytes, $offset, $bytes.Length - $offset)
    } catch { Write-Host "SKIP not-utf8 $file"; continue }
    if ($text -match '(?im)^#.*\b(generated|forwarder)\b') { continue }

    $parseErrors = $null
    $ast = [System.Management.Automation.Language.Parser]::ParseInput($text, [ref]$null, [ref]$parseErrors)
    if ($parseErrors.Count) { Write-Host "SKIP does-not-parse $file"; continue }

    $skipOwn = $false
    foreach ($cmdName in $cmdRenameMap.Keys) {
        $esc = [regex]::Escape($cmdName)
        if ($ast.Find({ param($n) $n -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -match "(?i)^(script:|global:)?$esc$" }, $true)) {
            Write-Host "SKIP own-$cmdName $file"
            $skipOwn = $true
            break
        }
    }
    if ($skipOwn) { continue }

    $repeated = Get-RepeatedFunctionName $ast
    $edits = [System.Collections.Generic.List[object]]::new()
    $addedGuards = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)

    if ($cmdRenameMap.Count -gt 0) {
        foreach ($command in $ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.CommandAst] -and $cmdRenameMap.ContainsKey("$($n.GetCommandName())") }, $true)) {
            $cmdName = "$($command.GetCommandName())"
            $reason = Get-StayReason $command $repeated
            if ($reason) { $totals[$reason]++; Write-Verbose "$reason $($file):$($command.Extent.StartLineNumber)"; continue }
            if ($cmdName -ieq 'New-Item' -and -not (Test-NewItemIsDirectory $command)) {
                $totals['non-dir']++
                Write-Verbose "non-dir $($file):$($command.Extent.StartLineNumber)"
                continue
            }
            $target = $cmdRenameMap[$cmdName]
            $head = $command.CommandElements[0].Extent
            $edits.Add([pscustomobject]@{ Start = $head.StartOffset; Length = $head.EndOffset - $head.StartOffset; Text = $target })
            [void]$addedGuards.Add($target)
        }
    }

    if ($opSet.Contains('IoMembers')) {
        $ioNodes = @($ast.FindAll({
                    param($n)
                    $n -is [System.Management.Automation.Language.InvokeMemberExpressionAst] -and
                    $n.Expression -is [System.Management.Automation.Language.TypeExpressionAst] -and
                    $n.Expression.TypeName.Name -match '^(System\.)?IO\.(File|Directory)$'
                }, $true))
        # Sort longest-first and avoid overlapping nested IO member replacements in the same expression.
        $claimedRanges = [System.Collections.Generic.List[object]]::new()
        foreach ($m in ($ioNodes | Sort-Object { $_.Extent.StartOffset } -Descending)) {
            $replacement = Convert-IoMemberCall $m
            if ($null -eq $replacement) { continue }
            $reason = Get-StayReason $m $repeated
            if ($reason) { $totals[$reason]++; Write-Verbose "$reason $($file):$($m.Extent.StartLineNumber)"; continue }
            $s = $m.Extent.StartOffset
            $e = $m.Extent.EndOffset
            $overlaps = $false
            foreach ($r in $claimedRanges) {
                if ($s -lt $r.End -and $e -gt $r.Start) { $overlaps = $true; break }
            }
            if ($overlaps) { continue }
            $claimedRanges.Add([pscustomobject]@{ Start = $s; End = $e })
            $edits.Add([pscustomobject]@{ Start = $s; Length = $e - $s; Text = $replacement })
            foreach ($g in $fallbackByGuard.Keys) {
                if ($replacement.Contains($g)) { [void]$addedGuards.Add($g) }
            }
        }
    }

    if (-not $edits.Count) { continue }
    if ($ast.BeginBlock -or $ast.ProcessBlock -or $ast.DynamicParamBlock) { Write-Host "SKIP named-blocks $file"; continue }

    $allUsedGuards = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    foreach ($g in $addedGuards) { [void]$allUsedGuards.Add($g) }
    # Scan AST excluding the injected loader line so fallback stubs never keep unused aliases.
    $bodyForRefs = [regex]::Replace($text, 'if \(\[IO\.File\]::Exists\(\$fmsGuard\)\) \{ \. \$fmsGuard \} else \{ [^\r\n]+ \}', '')
    foreach ($g in $fallbackByGuard.Keys) {
        if ($bodyForRefs -match ('\b' + [regex]::Escape($g) + '\b')) { [void]$allUsedGuards.Add($g) }
    }
    $fallbackClause = Build-FallbackClause @($allUsedGuards)

    $loaderRx = [regex]'if \(\[IO\.File\]::Exists\(\$fmsGuard\)\) \{ \. \$fmsGuard \} else \{ [^\r\n]+ \}'
    if ($text -notmatch 'filedo-guard\.ps1') {
        $eol = if ($text.Contains("`r`n")) { "`r`n" } else { "`n" }
        $relative = [IO.Path]::GetRelativePath([IO.Path]::GetDirectoryName($file), $library) -replace '\\', '/'
        $load = "`$fmsGuard = `"`$PSScriptRoot/$relative`"" + $eol +
            "if ([IO.File]::Exists(`$fmsGuard)) { . `$fmsGuard } else { $fallbackClause }"
        if ($ast.ParamBlock) {
            $at = $ast.ParamBlock.Extent.EndOffset
            $edits.Add([pscustomobject]@{ Start = $at; Length = 0; Text = "$eol$eol$load" })
        } else {
            $statements = @($ast.EndBlock.Statements)
            $at = $statements[0].Extent.StartOffset
            if ($ast.UsingStatements.Count) { $at = $ast.UsingStatements[-1].Extent.EndOffset; $load = "$eol$eol$load" } else { $load = "$load$eol$eol" }
            $edits.Add([pscustomobject]@{ Start = $at; Length = 0; Text = $load })
        }
    } else {
        $lm = $loaderRx.Match($text)
        if ($lm.Success) {
            $newLoader = "if ([IO.File]::Exists(`$fmsGuard)) { . `$fmsGuard } else { $fallbackClause }"
            if ($lm.Value -ne $newLoader) {
                $edits.Add([pscustomobject]@{ Start = $lm.Index; Length = $lm.Length; Text = $newLoader })
            }
        }
    }

    $result = $text
    foreach ($edit in ($edits | Sort-Object Start -Descending)) {
        $result = $result.Remove($edit.Start, $edit.Length).Insert($edit.Start, $edit.Text)
    }
    $after = $null
    $null = [System.Management.Automation.Language.Parser]::ParseInput($result, [ref]$null, [ref]$after)
    if ($after.Count) { $failed++; Write-Host "FAIL result-does-not-parse $file : $($after[0].Message)"; continue }

    $count = @($edits | Where-Object { $_.Length -gt 0 -and $_.Text -notlike 'if ([IO.File]::Exists($fmsGuard))*' }).Count
    $totals.files++
    $totals.renamed += $count
    Write-Host "$(if ($DryRun) { 'WOULD' } else { 'DONE' }) $count $([IO.Path]::GetRelativePath((Get-Location).ProviderPath, $file))"
    if (-not $DryRun) { [IO.File]::WriteAllText($file, $result, [Text.UTF8Encoding]::new($bom)) }
}

Write-Host "files=$($totals.files) renamed=$($totals.renamed) native: loop=$($totals.loop) param-default=$($totals['param-default']) detached=$($totals['detached-block']) non-dir=$($totals['non-dir']) failed=$failed"
exit ([int]($failed -gt 0))
