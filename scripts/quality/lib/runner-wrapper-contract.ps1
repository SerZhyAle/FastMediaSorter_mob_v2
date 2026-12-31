#requires -Version 7.0
<#
.SYNOPSIS
    S4923: the detectors behind rules J and K of assert-exit-contract.ps1 (CHECK-VERDICT 2.13, 2.15).

.DESCRIPTION
    Get-SkipBlindRunnerWrapper (rule J, contract 2.13) finds a script that starts a runner whose pass
    can hide skipped tests - a Gradle JUnit task, Pester, pytest, unittest, go test, dotnet test,
    node --test, am instrument - and either reads no skip counter or prints no skipped= count. A skip
    over a declared input turning into exit 2 is behaviour, which no static read can prove; the shared
    readers (Get-JUnitSuiteOutcome, Get-LintRulesSuiteVerdict) carry it and their suites test it.

    Get-UnmappedExitForward (rule K, contract 2.15) finds an exit that hands a native tool's own code
    to the caller: `exit $LASTEXITCODE` after the tool, a variable or .ExitCode that holds it, or an
    if / ternary with one such branch. A mapping written in the wrapper - constants per branch - is not
    a finding. A .ps1 child is not one either: a project script already answers in the 0..4 vocabulary.

    Both read the parser, so comments and fixture bodies are not code. Provenance is lexical: the
    nearest earlier invocation sets $LASTEXITCODE, a variable is its last earlier assignment, and a
    function defined in the same file is searched one level for the tool it runs. A target that cannot
    be named statically is not judged.

    Each finding carries a Key without a line number, so the shrink-only baselines survive edits above.

    Dot-source this file; it defines functions and never exits.
#>

# Tools whose exit vocabulary is their own.
$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } } }

$script:WrapperNativeLeaf = '(?i)^(gradlew|gradle|adb|maestro(?:-cli)?|python3?|py|node|npm|npx|git|gh|java|wsl|go|dotnet|bundletool|apksigner|zipalign|aapt2?|keytool|jarsigner|ffmpeg|ffprobe)(?:\.exe|\.bat|\.cmd)?$'
$script:WrapperNativeVariable = '(?i)^(?:venv)?(gradle(?:w|Wrapper|Cmd|Exe|Bat)?|adb(?:Exe|Path|Cli)?|maestro(?:Cmd|Path|Exe)?|python(?:Exe|Path)?|node(?:Exe)?|git(?:Exe)?|java(?:Exe)?|ffmpeg(?:Exe|Path)?)$'
# A Gradle task that runs a JUnit suite, as an argument spells it: bare, qualified or composed.
$script:WrapperGradleTestTask = '(?i)(^|:)(test(\$\{?\w+\}?|\w)*UnitTest|connected(\$\{?\w+\}?|\w)*AndroidTest)$|^:[\w:-]+:test$'
# Either shared reader, Pester's counter, or a read of a report's own skip attribute.
$script:WrapperSkipReader = '(?i)\b(Get-JUnitSuiteOutcome|Get-LintRulesSuiteVerdict|SkippedCount)\b|\.skipped\b|GetAttribute\(\s*[''"]skipped[''"]'

function Get-WrapperScope {
    param([System.Management.Automation.Language.Ast]$Node)
    while ($null -ne $Node -and $Node -isnot [System.Management.Automation.Language.ScriptBlockAst]) {
        $Node = $Node.Parent
    }
    return $Node
}

function Get-WrapperContext {
    param([System.Management.Automation.Language.Ast]$Ast)
    $L = 'System.Management.Automation.Language'
    $commands = @($Ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.CommandAst] }, $true) |
            Sort-Object { $_.Extent.EndOffset })
    $assignments = @{}
    foreach ($a in $Ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.AssignmentStatementAst] }, $true)) {
        if ($a.Left -isnot "$L.VariableExpressionAst") { continue }
        $name = $a.Left.VariablePath.UserPath
        if (-not $assignments.ContainsKey($name)) { $assignments[$name] = [System.Collections.Generic.List[object]]::new() }
        $assignments[$name].Add($a)
    }
    $functions = @{}
    foreach ($f in $Ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.FunctionDefinitionAst] }, $true)) {
        $functions[$f.Name] = $f
    }
    # The commands that set $LASTEXITCODE: an `&` call, a native tool, or a child shell or program by name.
    $children = @($commands | Where-Object {
            $name = $_.GetCommandName()
            $_.InvocationOperator -eq [System.Management.Automation.Language.TokenKind]::Ampersand -or
            ($name -and ((($name -split '[\\/]')[-1] -match $script:WrapperNativeLeaf) -or
                    $name -match '(?i)^(pwsh|powershell)(\.exe)?$|\.(ps1|exe|bat|cmd)$'))
        })
    return [pscustomobject]@{ Commands = $commands; Assignments = $assignments; Functions = $functions; Children = $children }
}

# The last assignment of a variable before an offset, preferring one made in the same script block.
function Get-WrapperAssignment {
    param($Context, [string]$Name, [int]$Before, $Scope)
    if (-not $Context.Assignments.ContainsKey($Name)) { return $null }
    $prior = @($Context.Assignments[$Name] | Where-Object { $_.Extent.StartOffset -lt $Before } | Sort-Object { $_.Extent.StartOffset })
    if ($prior.Count -eq 0) { return $null }
    $local = @($prior | Where-Object { [object]::ReferenceEquals((Get-WrapperScope $_), $Scope) })
    if ($local.Count -gt 0) { return $local[-1] }
    return $prior[-1]
}

# The native tool a command target names, or $null for a project script and for anything unknown.
function Resolve-WrapperTarget {
    param($Context, [System.Management.Automation.Language.Ast]$Target)
    if ($null -eq $Target) { return $null }
    if ($Target -is [System.Management.Automation.Language.VariableExpressionAst]) {
        $raw = $Target.VariablePath.UserPath
        $name = $raw -replace '(?i)^(script|global|local):', ''
        if ($name -notmatch $script:WrapperNativeVariable) { return $null }
        $tool = ($Matches[1] -replace '(?i)^(gradle|adb|maestro|python|node|git|java|ffmpeg).*$', '$1').ToLowerInvariant()
        # A variable named after a tool may still hold a project wrapper (`$adbCli = ..adb.ps1`).
        if ($Context.Assignments.ContainsKey($raw) -and
            @($Context.Assignments[$raw] | Where-Object { $_.Right.Extent.Text -match '(?i)\.ps1\b' }).Count -gt 0) { return $null }
        return $tool
    }
    $text = if ($Target -is [System.Management.Automation.Language.StringConstantExpressionAst] -or
        $Target -is [System.Management.Automation.Language.ExpandableStringExpressionAst]) { $Target.Value } else { $Target.Extent.Text }
    if ($text -match '(?i)\.ps1\b') { return $null }
    if ($text -match '(?i)\bgradlew(\.bat)?\b') { return 'gradle' }
    $leaf = ($text -split '[\\/]')[-1]
    if ($leaf -notmatch $script:WrapperNativeLeaf) { return $null }
    return ($Matches[1] -replace '(?i)^gradlew$', 'gradle' -replace '(?i)-cli$', '').ToLowerInvariant()
}

# The native tool one command names directly: its target, or the -FilePath of a process helper.
function Resolve-WrapperDirectCommand {
    param($Context, [System.Management.Automation.Language.CommandAst]$Command)
    $name = $Command.GetCommandName()
    if ($name -and $name -match '(?i)^Invoke-Gradle') { return 'gradle' }
    $elements = $Command.CommandElements
    if ($name -notin @('Invoke-ProcessWithTimeout', 'Start-Process')) {
        return Resolve-WrapperTarget -Context $Context -Target $elements[0]
    }
    for ($i = 1; $i -lt $elements.Count; $i++) {
        $el = $elements[$i]
        if ($el -isnot [System.Management.Automation.Language.CommandParameterAst] -or $el.ParameterName -ne 'FilePath') { continue }
        $value = if ($el.Argument) { $el.Argument } elseif ($i + 1 -lt $elements.Count) { $elements[$i + 1] } else { $null }
        return Resolve-WrapperTarget -Context $Context -Target $value
    }
    if ($elements.Count -gt 1) { return Resolve-WrapperTarget -Context $Context -Target $elements[1] }
    return $null
}

# As above, and for a function of this file the first tool its body runs (one level, never recursive).
function Resolve-WrapperCommand {
    param($Context, [System.Management.Automation.Language.CommandAst]$Command)
    $name = $Command.GetCommandName()
    if ($name -and $Context.Functions.ContainsKey($name) -and $name -notmatch '(?i)^Invoke-Gradle') {
        $body = $Context.Functions[$name].Body
        foreach ($inner in $body.FindAll({ param($n) $n -is [System.Management.Automation.Language.CommandAst] }, $true)) {
            $tool = Resolve-WrapperDirectCommand -Context $Context -Command $inner
            if ($tool) { return $tool }
        }
        return $null
    }
    return Resolve-WrapperDirectCommand -Context $Context -Command $Command
}

# The tool whose raw exit code an expression hands on, or $null when the expression maps it.
function Resolve-ForwardedTool {
    param($Context, [System.Management.Automation.Language.Ast]$Node, [int]$Before, $Scope, [int]$Depth = 0)
    if ($null -eq $Node -or $Depth -gt 8) { return $null }
    $branches = @()
    switch ($Node.GetType().Name) {
        'PipelineAst' { if ($Node.PipelineElements.Count -eq 1) { $branches = @($Node.PipelineElements[0]) } }
        'CommandExpressionAst' { $branches = @($Node.Expression) }
        'ParenExpressionAst' { $branches = @($Node.Pipeline) }
        'ConvertExpressionAst' { $branches = @($Node.Child) }
        'SubExpressionAst' { if ($Node.SubExpression.Statements.Count -eq 1) { $branches = @($Node.SubExpression.Statements[0]) } }
        'TernaryExpressionAst' { $branches = @($Node.IfTrue, $Node.IfFalse) }
        'IfStatementAst' {
            $blocks = @($Node.Clauses | ForEach-Object { $_.Item2 })
            if ($Node.ElseClause) { $blocks += $Node.ElseClause }
            $branches = @($blocks | Where-Object { $_.Statements.Count -gt 0 } | ForEach-Object { $_.Statements[-1] })
        }
        'VariableExpressionAst' {
            $name = $Node.VariablePath.UserPath
            if ($name -match '(?i)^(global:)?LASTEXITCODE$') {
                $child = @($Context.Children | Where-Object { $_.Extent.EndOffset -le $Before })
                if ($child.Count -eq 0) { return $null }
                return Resolve-WrapperCommand -Context $Context -Command $child[-1]
            }
            $assignment = Get-WrapperAssignment -Context $Context -Name $name -Before $Before -Scope $Scope
            if (-not $assignment) { return $null }
            return Resolve-ForwardedTool $Context $assignment.Right $assignment.Extent.StartOffset (Get-WrapperScope $assignment) ($Depth + 1)
        }
        'MemberExpressionAst' {
            if ($Node.Member.Extent.Text -ne 'ExitCode' -or
                $Node.Expression -isnot [System.Management.Automation.Language.VariableExpressionAst]) { return $null }
            $assignment = Get-WrapperAssignment -Context $Context -Name $Node.Expression.VariablePath.UserPath -Before $Before -Scope $Scope
            if (-not $assignment) { return $null }
            $command = $assignment.Right.Find({ param($n) $n -is [System.Management.Automation.Language.CommandAst] }, $true)
            if (-not $command) { return $null }
            return Resolve-WrapperCommand -Context $Context -Command $command
        }
    }
    foreach ($branch in $branches) {
        $tool = Resolve-ForwardedTool $Context $branch $Before $Scope ($Depth + 1)
        if ($tool) { return $tool }
    }
    return $null
}

# Rule K: an exit that hands a native tool's own code to the caller.
function Get-UnmappedExitForward {
    [CmdletBinding()]
    param([string[]]$Files, [string]$RepoRoot)
    foreach ($file in $Files) {
        $source = (Read-FmsFileDoText ($file))
        if ($source -notmatch '(?i)LASTEXITCODE|\.ExitCode\b') { continue }
        $ast = [System.Management.Automation.Language.Parser]::ParseInput($source, [ref]$null, [ref]$null)
        # A constant code is already a mapping, so a file with no other exit needs no provenance.
        $exits = @($ast.FindAll({ param($n)
                    $n -is [System.Management.Automation.Language.ExitStatementAst] -and $n.Pipeline -and
                    $n.Pipeline.Extent.Text -notmatch '^\d+$' }, $true))
        if ($exits.Count -eq 0) { continue }
        $context = Get-WrapperContext -Ast $ast
        $relative = [IO.Path]::GetRelativePath($RepoRoot, $file).Replace('\', '/')
        $seen = @{}
        foreach ($exit in $exits) {
            $tool = Resolve-ForwardedTool -Context $context -Node $exit.Pipeline -Before $exit.Extent.StartOffset -Scope (Get-WrapperScope $exit)
            if (-not $tool) { continue }
            $text = ($exit.Extent.Text -replace '\s+', ' ').Trim()
            $key = "$relative | $text <= $tool"
            $seen[$key] = 1 + [int]$seen[$key]
            if ($seen[$key] -gt 1) { $key = "$key #$($seen[$key])" }
            [pscustomobject]@{ File = $relative; Line = $exit.Extent.StartLineNumber; Text = $text; Tool = $tool; Key = $key }
        }
    }
}

# The skip-blind runners a parsed file starts.
function Get-StartedTestRunner {
    param($Context, [System.Management.Automation.Language.Ast]$Ast)
    $runners = [System.Collections.Generic.SortedSet[string]]::new([StringComparer]::Ordinal)
    $startsGradle = $false
    foreach ($command in $Context.Commands) {
        $name = $command.GetCommandName()
        $tool = Resolve-WrapperDirectCommand -Context $Context -Command $command
        if ($tool -eq 'gradle') { $startsGradle = $true }
        $arguments = @($command.CommandElements | Select-Object -Skip 1 | ForEach-Object { $_.Extent.Text.Trim([char[]]'''"') })
        if ($name -eq 'Invoke-Pester') { [void]$runners.Add('pester') }
        elseif ($name -eq 'pytest' -or ($tool -match '^(python3?|py)$' -and @($arguments -match '^(pytest|unittest)$').Count -gt 0)) { [void]$runners.Add('pytest') }
        elseif ($tool -in @('go', 'dotnet') -and $arguments.Count -gt 0 -and $arguments[0] -eq 'test') { [void]$runners.Add("$tool-test") }
        elseif ($tool -eq 'node' -and $arguments -contains '--test') { [void]$runners.Add('node-test') }
        elseif ($tool -eq 'adb' -and @($arguments -match '\binstrument\b').Count -gt 0) { [void]$runners.Add('instrumentation') }
    }
    if ($startsGradle) {
        $task = $Ast.Find({ param($n)
                ($n -is [System.Management.Automation.Language.StringConstantExpressionAst] -or
                    $n -is [System.Management.Automation.Language.ExpandableStringExpressionAst]) -and
                $n.Value -match $script:WrapperGradleTestTask }, $true)
        if ($task) { [void]$runners.Add('gradle-test') }
    }
    return @($runners)
}

# Rule J: a runner wrapper reads the skip counter and prints skipped=.
function Get-SkipBlindRunnerWrapper {
    [CmdletBinding()]
    param([string[]]$Files, [string]$RepoRoot)
    foreach ($file in $Files) {
        $source = (Read-FmsFileDoText ($file))
        if ($source -notmatch '(?i)UnitTest|AndroidTest|:test\b|Invoke-Pester|pytest|unittest|\bgo\b.{0,20}\btest\b|\bdotnet\b|--test\b|\binstrument\b') { continue }
        $tokens = $null
        $ast = [System.Management.Automation.Language.Parser]::ParseInput($source, [ref]$tokens, [ref]$null)
        $runners = @(Get-StartedTestRunner -Context (Get-WrapperContext -Ast $ast) -Ast $ast)
        if ($runners.Count -eq 0) { continue }
        # Comments are cut from the end backwards, so a header that describes the count cannot supply it.
        $code = $source
        $comments = @($tokens | Where-Object { $_.Kind -eq [System.Management.Automation.Language.TokenKind]::Comment } |
                Sort-Object { $_.Extent.StartOffset } -Descending)
        foreach ($comment in $comments) {
            $code = $code.Remove($comment.Extent.StartOffset, $comment.Extent.EndOffset - $comment.Extent.StartOffset)
        }
        $missing = @()
        if ($code -notmatch $script:WrapperSkipReader) { $missing += 'no read of the skip counter' }
        if ($code -notmatch '(?i)\bskipped=') { $missing += 'no skipped= count printed' }
        if ($missing.Count -eq 0) { continue }
        $relative = [IO.Path]::GetRelativePath($RepoRoot, $file).Replace('\', '/')
        foreach ($runner in $runners) {
            [pscustomobject]@{ File = $relative; Runner = $runner; Missing = ($missing -join ', '); Key = "$relative | $runner" }
        }
    }
}
