<#
.SYNOPSIS
  Print the parameter signature of any repo PowerShell script, or generate a
  full cheatsheet - so callers stop re-reading scripts just to recall params.

.DESCRIPTION
  Parses scripts via the PowerShell AST (robust, not regex) and reports each
  param: name, type, mandatory flag, ValidateSet/Range, and default. Discovery
  roots: scripts/ and dev/CATALOG/scripts/ (node_modules excluded).

.PARAMETER Name
  Script basename to look up (with or without .ps1). Exact match wins; otherwise
  a unique substring match is shown, an ambiguous one is listed. A repo-relative
  path ('scripts/spec_catalog/select.ps1') disambiguates basenames that repeat
  across directories - two query.ps1 exist, so -Help delegation must use a path.

.PARAMETER List
  List every discoverable script path instead of showing one.

.PARAMETER Generate
  (Re)generate docs/SCRIPT_CHEATSHEET.md with every script's signature.

.PARAMETER Check
  Drift check: rebuild the cheatsheet in memory and byte-compare (EOL-agnostic)
  against the committed docs/SCRIPT_CHEATSHEET.md. Exit 1 if stale. Used by the
  assert-script-cheatsheet-sync.ps1 gate.

.PARAMETER Root
  Repo root override. Defaults to two levels above this script.

.EXAMPLE
  pwsh -NoProfile -File scripts/utils/help.ps1 -Name insert

.NOTES
  Exit codes: 0 ok; 1 stale (-Check drift or missing cheatsheet); 2 not found;
  3 ambiguous name; 4 -Generate only: Code.Scripts is held by another session, so
  the cheatsheet was not rewritten - the place in the queue is held, wait for the
  turn and rerun (S2615). -Check, -List and a lookup take no lock: -Check is what
  the gate battery runs, and locking there would serialise it.
#>
[CmdletBinding()]
param(
    [string] $Name,
    [switch] $List,
    [switch] $Generate,
    [switch] $Check,
    [string] $Root
)

$fmsGuard = "$PSScriptRoot/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } }; function Write-FmsFileDoText { param([string]$Path,[string]$Content,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::WriteAllText($Path,$Content,$Encoding) } else { [IO.File]::WriteAllText($Path,$Content) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'filedo-cli.ps1')

if (-not $Root) {
    $Root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
}

function Get-ScriptFiles {
    param([string] $RepoRoot)
    # Three roots, matching assert-exit-contract.ps1 and the two S1872 gates. The activity
    # catalogue's four scripts were judged by the exit-contract gate and invisible to this
    # inventory - a population watched by one tool and unseen by the other is the population
    # that drifts (S1872).
    $roots = @(
        (Join-Path $RepoRoot 'scripts'),
        (Join-Path $RepoRoot 'dev\CATALOG\scripts'),
        (Join-Path $RepoRoot 'dev\ACTIVITY_CATALOG\scripts')
    ) | Where-Object { Test-FmsFileDoPath $_ }
    $files = foreach ($r in $roots) {
        Get-FmsFileDoChildItem -Path $r -Recurse -Filter *.ps1 -File -ErrorAction SilentlyContinue |
            Where-Object { $_.FullName -notmatch '\\node_modules\\' }
    }
    $files | Sort-Object FullName -Unique
}

function Get-ParamInfo {
    # Returns an ordered list of param descriptors from a script's AST param block.
    param([System.Management.Automation.Language.ParamBlockAst] $ParamBlock)
    $out = @()
    if (-not $ParamBlock) { return $out }
    foreach ($p in $ParamBlock.Parameters) {
        $pname     = $p.Name.VariablePath.UserPath
        $type      = $p.StaticType.Name
        $mandatory = $false
        $set       = $null
        $range     = $null
        foreach ($attr in $p.Attributes) {
            if ($attr -is [System.Management.Automation.Language.AttributeAst]) {
                switch ($attr.TypeName.Name) {
                    'Parameter' {
                        foreach ($na in $attr.NamedArguments) {
                            if ($na.ArgumentName -eq 'Mandatory') {
                                # Bare 'Mandatory' (ExpressionOmitted) means $true.
                                $mandatory = $na.ExpressionOmitted -or ("$($na.Argument.Extent.Text)" -match '\$true')
                            }
                        }
                    }
                    'ValidateSet' {
                        $set = ($attr.PositionalArguments | ForEach-Object { "$($_.Value)" }) -join '|'
                    }
                    'ValidateRange' {
                        $range = ($attr.PositionalArguments | ForEach-Object { "$($_.Extent.Text)" }) -join '..'
                    }
                }
            }
        }
        $default = $null
        if ($p.DefaultValue) { $default = $p.DefaultValue.Extent.Text }
        $out += [pscustomobject]@{
            Name = $pname; Type = $type; Mandatory = $mandatory
            Set = $set; Range = $range; Default = $default
        }
    }
    return $out
}

function Get-HeaderWindow {
    # How far into a file the header reaches. A flat 60-line cap used to stand in for this and
    # truncated any longer header silently: assert-exit-contract.ps1 dropped its whole 'Exit codes'
    # block out of the cheatsheet the moment its description grew, and the cheatsheet reported no
    # exit codes rather than reporting that it could not find them (S1547). The window now runs to
    # the end of a leading <# .. #> block, and never shrinks below the old 60 - so it can only
    # recover lines, never lose one.
    param([string] $Path)
    $all = @(Get-FmsFileDoContent -LiteralPath $Path -TotalCount 400 -ErrorAction SilentlyContinue)
    if ($all.Count -eq 0) { return @() }
    $open = -1
    $close = -1
    for ($i = 0; $i -lt $all.Count; $i++) {
        if ($open -lt 0) {
            if ($all[$i] -match '<#') {
                $open = $i
                if ($all[$i] -match '#>') { $close = $i; break }
            } elseif ($all[$i].Trim() -ne '' -and $all[$i] -notmatch '^\s*#') {
                # Real code before any block comment - there is no block header to measure.
                break
            }
        } elseif ($all[$i] -match '#>') { $close = $i; break }
    }
    $window = if ($close -ge 0) { [Math]::Max(60, $close + 1) } else { 60 }
    return @($all | Select-Object -First $window)
}

function Get-ExitCodeLines {
    # Best-effort: pull an 'Exit codes' section from the header comment.
    param([string] $Path)
    $head = Get-HeaderWindow -Path $Path
    $hit = @()
    $inBlock = $false
    foreach ($line in $head) {
        if ($line -match '(?i)exit\s*codes?') { $inBlock = $true; continue }
        if ($inBlock) {
            if ($line -match '^\s*#?\s*(\d+)\s+(.*)$') { $hit += ("{0} {1}" -f $Matches[1], $Matches[2].Trim()) }
            elseif ($line.Trim() -eq '' -or $line -notmatch '\d') { if ($hit.Count) { break } }
        }
    }
    return $hit
}

. (Join-Path $PSScriptRoot 'script-help-text.ps1')

function Resolve-SignatureSource {
    <#
    .SYNOPSIS
        The file whose SIGNATURE describes a path: the shipped harness script when the local file
        is a generated forwarder (S2402), the local file otherwise.
    .DESCRIPTION
        A forwarder carries no param block and a synopsis about itself, so parsing it would answer
        "(no param block)" for 74 scripts - which is precisely the re-reading this cheatsheet exists
        to prevent. The target is read out of the forwarder's own resolution rather than guessed:
        the harness-relative path it names, under the first root that has it.
    #>
    param([Parameter(Mandatory)][string] $Path)
    $body = Get-FmsFileDoContent -LiteralPath $Path -Raw -ErrorAction SilentlyContinue
    if (-not $body -or $body -notmatch 'Forwarder to the canon-shipped harness script ([^\s]+)') { return $Path }
    $harnessRel = $Matches[1]
    $candidates = @()
    if ($env:SZA_HARNESS_ROOT) { $candidates += $env:SZA_HARNESS_ROOT }
    $cache = Join-Path $env:USERPROFILE '.claude\plugins\cache\sza-unified-rules\sza'
    if (Test-FmsFileDoPath -LiteralPath $cache) {
        $candidates += @(Get-FmsFileDoChildItem -LiteralPath $cache -Directory -ErrorAction SilentlyContinue |
            ForEach-Object {
                $v = $null
                [void][version]::TryParse($_.Name, [ref]$v)
                [pscustomobject]@{ Path = $_.FullName; Version = $v }
            } | Sort-Object @{ Expression = { $null -ne $_.Version }; Descending = $true },
                            @{ Expression = { $_.Version }; Descending = $true } |
            ForEach-Object { Join-Path $_.Path 'tools\harness' })
    }
    # S2452: the checkout default is held by project-paths.ps1 alone. The dot-source sits inside
    # this function, so the resolver's own names stay local to it and reach no caller. A resolver
    # that is absent or throws costs nothing here - the two candidates above are the ones that
    # resolve in practice, and a miss falls through to returning the forwarder's own path.
    $checkout = $env:SZA_CANON_ROOT
    if (-not $checkout) {
        $resolver = Join-Path $PSScriptRoot 'project-paths.ps1'
        if (Test-FmsFileDoPath -LiteralPath $resolver) {
            try { . $resolver; $checkout = Get-CanonRoot } catch { $checkout = $null }
        }
    }
    if ($checkout) { $candidates += (Join-Path $checkout 'tools\harness') }
    foreach ($c in $candidates) {
        $p = Join-Path $c $harnessRel
        if (Test-FmsFileDoPath -LiteralPath $p) { return $p }
    }
    # The harness is not installed: describing the forwarder is honest, and its own text says so.
    return $Path
}

function Get-Signature {
    param([System.IO.FileInfo] $File, [string] $RepoRoot)
    $errs = $null
    # The path stays this repository's - that is what a caller types - while the signature comes
    # from whatever actually implements it.
    $source = Resolve-SignatureSource -Path $File.FullName
    $ast = [System.Management.Automation.Language.Parser]::ParseFile($source, [ref]$null, [ref]$errs)
    $rel = $File.FullName.Substring($RepoRoot.Length).TrimStart('\','/') -replace '\\','/'
    # GetHelpContent() returns nothing when a #requires line sits above the help block, and this
    # repository puts #requires on line 1 by convention - so the parser alone reported a synopsis
    # for zero of 371 scripts (S1872). Get-ScriptSynopsis tries the parser first, then reads the
    # leading comment block literally.
    $synopsis = Get-ScriptSynopsis -Path $source -Ast $ast
    $params = Get-ParamInfo -ParamBlock $ast.ParamBlock
    [pscustomobject]@{
        Rel = $rel; Synopsis = $synopsis; Params = $params
        Exits = (Get-ExitCodeLines -Path $source)
        ParseError = [bool]($errs -and $errs.Count)
    }
}

function Format-Signature {
    param($Sig)
    $lines = @($Sig.Rel)
    if ($Sig.Synopsis) { $lines += ('  ' + ($Sig.Synopsis -replace '\s+', ' ').Trim()) }
    $params = @($Sig.Params)
    if ($params.Count -eq 0) {
        $lines += '  (no param block)'
    } else {
        $lines += '  Params:'
        $w = ($params | ForEach-Object { $_.Name.Length } | Measure-Object -Maximum).Maximum
        foreach ($p in $params) {
            $flag = if ($p.Mandatory) { '(req)' } else { '     ' }
            $seg  = '    -{0}  {1}  [{2}]' -f $p.Name.PadRight($w), $flag, $p.Type
            if ($null -ne $p.Default) { $seg += ' = ' + $p.Default }
            if ($p.Set)   { $seg += '  {' + $p.Set + '}' }
            if ($p.Range) { $seg += '  {range ' + $p.Range + '}' }
            $lines += $seg
        }
    }
    if (@($Sig.Exits).Count) { $lines += ('  Exit: ' + (@($Sig.Exits) -join '; ')) }
    return ($lines -join "`n")
}

function Build-CheatsheetText {
    # Single source of the cheatsheet markdown, shared by -Generate and -Check so
    # the written file and the drift check can never diverge in format.
    param([object[]] $Files, [string] $RepoRoot)
    $md = New-Object System.Collections.Generic.List[string]
    $md.Add('# Script Cheatsheet')
    $md.Add('')
    $md.Add('Auto-generated by `scripts/utils/help.ps1 -Generate`. Do not hand-edit.')
    $md.Add('Regenerate after adding or changing any script parameter block.')
    $md.Add('')
    $bySub = $Files | Group-Object { Split-Path (($_.FullName.Substring($RepoRoot.Length).TrimStart('\','/')) -replace '\\','/') -Parent }
    foreach ($grp in ($bySub | Sort-Object Name)) {
        $md.Add('## ' + $grp.Name)
        $md.Add('')
        foreach ($f in ($grp.Group | Sort-Object Name)) {
            $sig = Get-Signature -File $f -RepoRoot $RepoRoot
            $md.Add('### ' + (Split-Path $sig.Rel -Leaf))
            if ($sig.Synopsis) { $md.Add(($sig.Synopsis -replace '\s+', ' ').Trim()) }
            $md.Add('')
            $md.Add('```')
            $md.Add((Format-Signature -Sig $sig))
            $md.Add('```')
            $md.Add('')
        }
    }
    return (($md -join "`n") + "`n")
}

$allFiles = Get-ScriptFiles -RepoRoot $Root

if ($List) {
    $allFiles | ForEach-Object { $_.FullName.Substring($Root.Length).TrimStart('\','/') -replace '\\','/' }
    exit 0
}

if ($Generate) {
    $outPath = Join-Path $Root 'docs\SCRIPT_CHEATSHEET.md'
    # S2615: assert-script-cheatsheet-sync.ps1 names this command in its refusal, so an agent runs
    # it without deciding to - which is exactly when a rewrite of a shared render target must be
    # ordered against the sibling that is editing docs/ by hand.
    . (Join-Path $PSScriptRoot 'code-lock-scope.ps1')
    $codeScope = $null
    try {
        $codeScope = Enter-CodeLockOrExit -Path @($outPath) -Reason 'help.ps1 -Generate (docs/SCRIPT_CHEATSHEET.md)'
        $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
        (Write-FmsFileDoText ($outPath) ((Build-CheatsheetText -Files $allFiles -RepoRoot $Root)) ($utf8NoBom))
        Write-Host ("Wrote {0} ({1} scripts)" -f ($outPath.Substring($Root.Length).TrimStart('\','/')), @($allFiles).Count) -ForegroundColor Green
    }
    finally { Exit-CodeLockScope -Scope $codeScope }
    exit 0
}

if ($Check) {
    $outPath = Join-Path $Root 'docs\SCRIPT_CHEATSHEET.md'
    if (-not (Test-FmsFileDoPath $outPath)) {
        Write-Error 'docs/SCRIPT_CHEATSHEET.md missing - run: help.ps1 -Generate' -ErrorAction Continue
        exit 1
    }
    $fresh     = (Build-CheatsheetText -Files $allFiles -RepoRoot $Root) -replace "`r`n", "`n"
    $committed = ((Read-FmsFileDoText ($outPath))) -replace "`r`n", "`n"
    if ($committed -ne $fresh) {
        Write-Error 'docs/SCRIPT_CHEATSHEET.md is stale - run: pwsh -NoProfile -File scripts/utils/help.ps1 -Generate' -ErrorAction Continue
        exit 1
    }
    Write-Host 'script-cheatsheet: in sync' -ForegroundColor Green
    exit 0
}

if (-not $Name) {
    Write-Host 'Usage: help.ps1 -Name <script> | -List | -Generate' -ForegroundColor Cyan
    exit 0
}

if ($Name -match '[\\/]') {
    # Path form: match the repo-relative tail, so a basename shared by several
    # directories (query.ps1) resolves to exactly one script.
    $tail = ($Name -replace '\\','/').TrimStart('./')
    if ($tail -notmatch '\.ps1$') { $tail += '.ps1' }
    $match = $allFiles | Where-Object {
        (($_.FullName.Substring($Root.Length).TrimStart('\','/') -replace '\\','/')) -ieq $tail
    }
} else {
    $needle = $Name -replace '\.ps1$',''
    $exact = $allFiles | Where-Object { $_.BaseName -ieq $needle }
    $match = if ($exact) { $exact } else { $allFiles | Where-Object { $_.BaseName -like "*$needle*" } }
}

if (-not $match) {
    Write-Error "No script matching '$Name' under scripts/ or dev/CATALOG/scripts/." -ErrorAction Continue
    exit 2
}
if (@($match).Count -gt 1) {
    Write-Host "Ambiguous '$Name' - candidates:" -ForegroundColor Yellow
    $match | ForEach-Object { '  ' + ($_.FullName.Substring($Root.Length).TrimStart('\','/') -replace '\\','/') }
    exit 3
}

Write-Host (Format-Signature -Sig (Get-Signature -File (@($match)[0]) -RepoRoot $Root))
exit 0
