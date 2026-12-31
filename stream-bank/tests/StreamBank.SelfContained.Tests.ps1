. (Join-Path $PSScriptRoot 'TestSettings.ps1')

# The folder must run from any place, alone. These tests read the sources, so a new dependency on the surrounding
# repository or on a caller's variable fails here and not in a long run.

$bankRoot = $testBankRoot
$bankConfig = Get-BankConfig -Root $bankRoot

function Get-SourceAst {
    param([string]$Path)
    $tokens = $errors = $null
    $ast = [System.Management.Automation.Language.Parser]::ParseFile($Path, [ref]$tokens, [ref]$errors)
    if ($errors.Count) { throw "$Path does not parse: $($errors[0].Message)" }
    return $ast
}

function Find-Ast {
    param($Ast, [string]$Kind)
    $type = [type]"System.Management.Automation.Language.$Kind"
    return $Ast.FindAll({ param($node) $node -is $type }.GetNewClosure(), $true)
}

function Get-FreeVariables {
    param($Function)
    $automatic = 'true', 'false', 'null', '_', 'PSItem', 'args', 'input', 'PSScriptRoot', 'PSCommandPath', 'LASTEXITCODE', 'Matches',
        'Error', 'PSBoundParameters', 'PSCmdlet', 'MyInvocation', 'PWD', 'PID', 'PSVersionTable', '?'
    $local = @(Find-Ast $Function 'ParameterAst' | ForEach-Object { $_.Name.VariablePath.UserPath })
    $local += @(Find-Ast $Function 'AssignmentStatementAst' | ForEach-Object { Find-Ast $_.Left 'VariableExpressionAst' } |
            ForEach-Object { $_.VariablePath.UserPath })
    $local += @(Find-Ast $Function 'ForEachStatementAst' | ForEach-Object { $_.Variable.VariablePath.UserPath })
    return @(Find-Ast $Function 'VariableExpressionAst' | ForEach-Object { $_.VariablePath.UserPath } |
            Where-Object { $_ -notmatch ':' -and $automatic -notcontains $_ -and $local -notcontains $_ } | Sort-Object -Unique)
}

$codeFiles = @([IO.Directory]::GetFiles($bankRoot, 'stream-bank.ps1')) +
    @(foreach ($folder in 'modules', 'tools', 'gates') { [IO.Directory]::GetFiles((Join-Path $bankRoot $folder), '*.ps1') })
$moduleFiles = @([IO.Directory]::GetFiles((Join-Path $bankRoot 'modules'), '*.ps1'))

Describe 'stream-bank folder' {
    It 'has no function that reads a variable of its caller' {
        $found = foreach ($file in $moduleFiles) {
            foreach ($function in (Find-Ast (Get-SourceAst $file) 'FunctionDefinitionAst')) {
                foreach ($name in (Get-FreeVariables $function)) { "$($function.Name): `$$name" }
            }
        }
        ($found -join '; ') | Should Be ''
    }

    It 'passes the settings to every function that takes them' {
        $takesRun = @(foreach ($file in $moduleFiles) {
                foreach ($function in (Find-Ast (Get-SourceAst $file) 'FunctionDefinitionAst')) {
                    $names = @(Find-Ast $function 'ParameterAst' | ForEach-Object { $_.Name.VariablePath.UserPath })
                    if ($names -contains 'Run') { $function.Name }
                }
            })
        $takesRun.Count -gt 40 | Should Be $true
        $found = foreach ($file in $codeFiles) {
            foreach ($call in (Find-Ast (Get-SourceAst $file) 'CommandAst')) {
                if ($takesRun -notcontains $call.GetCommandName()) { continue }
                $named = @($call.CommandElements | Where-Object { $_ -is [System.Management.Automation.Language.CommandParameterAst] } |
                        ForEach-Object ParameterName)
                if ($named -notcontains 'Run') { "$(Split-Path -Leaf $file):$($call.Extent.StartLineNumber) $($call.GetCommandName())" }
            }
        }
        ($found -join '; ') | Should Be ''
    }

    It 'names no path of the surrounding repository outside config.psd1' {
        $texts = @([IO.Directory]::GetFiles($bankRoot, '*', [IO.SearchOption]::AllDirectories) | Where-Object {
                $relative = [IO.Path]::GetRelativePath($bankRoot, $_).Replace('\', '/')
                $relative -notmatch '^(state|data)/' -and $relative -ne 'config.psd1' -and $_ -ne $PSCommandPath -and
                $relative -ne 'tests/StreamBank.SelfContained.Tests.ps1' })
        $found = foreach ($file in $texts) {
            foreach ($hit in [regex]::Matches([IO.File]::ReadAllText($file), '(scripts|delivery|app_v2|wear|docs|dev|PLAN|temp)[/\\][\w.-]+|filedo-(cli|guard)|project-paths|CLAUDE\.md')) {
                "$(Split-Path -Leaf $file): $($hit.Value)"
            }
        }
        ($found -join '; ') | Should Be ''
    }

    It 'loads scripts of its own folder only' {
        $found = foreach ($file in $codeFiles) {
            foreach ($call in (Find-Ast (Get-SourceAst $file) 'CommandAst')) {
                if ($call.InvocationOperator -ne 'Dot') { continue }
                if ($call.Extent.Text -notmatch 'PSScriptRoot|\$(module|common|artwork)\w*(Path|Module)?$') { "$(Split-Path -Leaf $file): $($call.Extent.Text)" }
            }
        }
        ($found -join '; ') | Should Be ''
    }

    It 'keeps every address in config.psd1 and none in the code' {
        $literals = @($bankConfig.Addresses.Values)
        $found = foreach ($file in $codeFiles) {
            $strings = @(Find-Ast (Get-SourceAst $file) 'StringConstantExpressionAst' | ForEach-Object Value)
            foreach ($literal in $literals) { if ($strings -ccontains $literal) { "$(Split-Path -Leaf $file): $literal" } }
        }
        ($found -join '; ') | Should Be ''
    }

    It 'keeps the frozen delivery addresses' {
        $bankConfig.Addresses.BrowserRouteRepo | Should BeExactly 'SerZhyAle/FastMediaSorter_mob_v2'
        $bankConfig.Addresses.BrowserRouteBranch | Should BeExactly 'delivery-web-v1'
        $bankConfig.Addresses.BrowserRouteAsset | Should BeExactly 'stream-catalog.zip'
        $bankConfig.Addresses.BrowserRouteOrigin | Should BeExactly 'https://serzhyale.github.io'
        $bankConfig.Addresses.BrowserRouteReleaseTag | Should BeExactly 'delivery-so-v1'
        $bankConfig.Defaults.PublishTag | Should BeExactly 'delivery-so-v1'
    }

    It 'describes every switch of the entry in config.psd1 and gives none a second default' {
        $parameters = @((Get-SourceAst (Join-Path $bankRoot 'stream-bank.ps1')).ParamBlock.Parameters)
        $known = @($bankConfig.Switches) + @($bankConfig.Defaults.Keys) + @($bankConfig.Paths.Keys) + 'Verb'
        $names = @($parameters | ForEach-Object { $_.Name.VariablePath.UserPath })
        (@($names | Where-Object { $known -notcontains $_ }) -join ', ') | Should Be ''
        (@($bankConfig.Switches | Where-Object { $names -notcontains $_ }) -join ', ') | Should Be ''
        (@($parameters | Where-Object DefaultValue | ForEach-Object { $_.Name.VariablePath.UserPath }) -join ', ') | Should Be ''
    }

    It 'holds the same vectors as the repository around it, when there is one' {
        foreach ($name in $bankConfig.HostCopies.Keys) {
            $own = Join-Path $bankRoot $name
            Test-Path -LiteralPath $own | Should Be $true
            $copy = Join-Path (Split-Path -Parent $bankRoot) $bankConfig.HostCopies[$name]
            if (Test-Path -LiteralPath $copy) {
                [IO.File]::ReadAllText($own).Replace("`r`n", "`n") | Should BeExactly ([IO.File]::ReadAllText($copy).Replace("`r`n", "`n"))
            }
        }
    }
}
