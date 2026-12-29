<#
assert-hook-inventory.ps1 - S1604.

Fails when the set of REGISTERED Claude Code hooks and the inventory in
docs/AGENT_HOOKS.md disagree, in either direction.

Why this exists: five of the eleven registered hooks were named in no file an
agent reads, and two of those five alter the tool call itself - one refuses a
Grep/Glob, one rewrites Read input. An agent refused by an undocumented guard
cannot find out what refused it. The divergence is mechanically detectable, and
the batch that produced these hooks measured ungated rules at 1-8% against ~99%
for gated ones, so this is a gate rather than a sentence (S1604 ADR-2).

Asymmetric scope, by design (S1604 strategic section 6 item 1):
  - The PROJECT half (.claude/settings.json) is judged strictly and always. It
    is version-controlled, so the verdict reproduces on any machine.
  - The GLOBAL half (~/.claude/settings.json) is judged only when that file is
    readable. Where it is absent the gate prints one advisory line and does not
    fail - a red that cannot be fixed from the repository is a red that teaches
    people to bypass the gate.

A top-level .ps1 in .claude/hooks/ that is registered nowhere is reported as an
advisory, not a failure: it is dead weight rather than a documentation gap, and
the inventory deliberately lists live hooks only.

Third comparison - the rule sheet (S2872):
  docs/NON_CLAUDE_RUNTIME_RULES.md is where a runtime with no hooks meets these
  rules, and for that runtime the sheet IS the enforcement - a hook it does not
  mention is a rule nobody outside Claude Code will ever be told. So every name
  in the inventory must also appear, backticked, in the sheet's "## The rules"
  block (it guards a decision the model makes) or in its "## Not portable" block
  (it does not, and the sheet says why). A name in neither fails the gate; the
  author picks a side rather than leaving the sheet silently behind the hooks.
  The comparison reuses the inventory names already parsed above - a second
  parser could disagree with the first about the same table (the S1621 rule).
  An absent sheet is exit 2, matching how a missing inventory is answered: "the
  sheet is gone" and "the sheet forgot a hook" call for opposite reactions.

Fourth comparison - MCP servers (S2918):
  An MCP tool call passes every hook not written for it and every Rule 23 lock, so
  a registered MCP server whose one-way tools nothing guards is the gap research 04
  of S2918 found: mobile-mcp's uninstall tool could run on the owner's phone with
  nothing in front of it. The "## MCP servers" table in docs/AGENT_HOOKS.md is
  compared with the mcpServers keys of .mcp.json in both directions, and every
  one-way tool on a .mcp.json row must be matched by some PreToolUse matcher in
  .claude/settings.json, each matcher read as a regex anchored over its
  alternatives. Only .mcp.json is judged: it is the tracked config, while
  .vscode/mcp.json is gitignored and per machine, so a verdict on it would not
  reproduce on a fresh checkout - the reason the global hook half is advisory.
  The matchers come from the same settings walk that yields the registered hook
  names, so the two comparisons cannot disagree about one file (S1621). An absent
  .mcp.json means no servers; an unparsable one is exit 2.

Fifth comparison - the plugin's own registrations (S4295):
  The canon plugin (-PluginName, default 'sza') ships guards that the hand-wired global
  registrations used to carry, and registers them in the hooks/hooks.json of its INSTALLED cache
  - a third registration source beside the two settings files. The cache is found through
  ~/.claude/plugins/installed_plugins.json, never by a version-pinned path, because the plugin's
  version moves with every canon release. An inventory row declares it is served by the plugin in
  its Home cell: `plugin` when the plugin ships a script of the row's own name, or
  `plugin, in <script>.ps1` (backticked) when the plugin folded the check into another script - the
  canon's guard-bash.ps1 absorbed three of them - so the row names the contract text of one check
  while the registration it needs is the absorbing script's. A plugin row is judged against the
  plugin's registrations and never against the settings files.
  Like the global half, this one is judged only where it is readable: no installed_plugins.json, a
  plugin that is not installed for this repository, one the global settings disable, or an
  unreadable hooks file each print one advisory and judge nothing, because a red that a fresh
  checkout cannot reproduce teaches people to bypass the gate. The opposite direction is an
  advisory too: a hook the plugin registers that the inventory does not name is reported but does
  not fail, since the plugin inventories its own hooks in its hooks/README.md and a plugin update
  must not turn this repository red before anyone can read what changed.

-AllowAbsentInput (S4380): the caller declaring a checkout without .claude/ acceptable for this run.
assert-fast-gates.ps1 passes it for the GitHub Static Gates clone. With it the absence ends
`assert-hook-inventory: NOT APPLICABLE (..)` with exit 0, counted with the skipped and never with the
passed (CHECK-VERDICT 0.12 item A.1); without it the same absence is exit 2 (lib/absent-input.ps1).

Usage:
    pwsh -NoProfile -File scripts/quality/assert-hook-inventory.ps1
    pwsh -NoProfile -File scripts/quality/assert-hook-inventory.ps1 -Gate

Exit codes (CLAUDE.md Rule 7):
  0  in sync, or a divergence was reported without -Gate (advisories may print in both)
  1  a real divergence between the registered set, the inventory, the rule sheet and the MCP server table, with -Gate
  2  could not verify - .claude/ is absent from this checkout (unless -AllowAbsentInput), the inventory, .claude/settings.json or the rule sheet is missing or unparsable, or .mcp.json is unparsable
#>

[CmdletBinding()]
param(
    # Set by scripts/quality/assert-fast-gates.ps1. Turns a reported divergence into
    # a failing exit code, matching the convention of every sibling gate.
    [switch]$Gate,

    [string]$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path,

    # Overridable so the contract tests can exercise the "global half absent"
    # branch against a fixture instead of the real per-machine settings file.
    [string]$GlobalSettingsPath = (Join-Path $HOME '.claude/settings.json'),

    # S2872. Overridable for the same reason as the line above - a fixture can
    # exercise the "sheet names no hook" and "sheet absent" branches without
    # damaging the real sheet.
    [string]$RuleSheetPath = (Join-Path $RepoRoot 'docs/NON_CLAUDE_RUNTIME_RULES.md'),

    # S2918. Overridable for the same reason as -RuleSheetPath: fixtures exercise the
    # "server with no row" and "unguarded one-way tool" branches without a live .mcp.json.
    [string]$McpConfigPath = (Join-Path $RepoRoot '.mcp.json'),

    # S4295. Overridable for the same reason as -GlobalSettingsPath: fixtures exercise the "plugin
    # absent / disabled / not installed here" branches without the real per-machine plugin cache.
    [string]$InstalledPluginsPath = (Join-Path $HOME '.claude/plugins/installed_plugins.json'),

    # S4295. The plugin whose installed hooks/hooks.json counts as a registration source.
    [string]$PluginName = 'sza',
    [switch]$AllowAbsentInput
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$InventoryPath = Join-Path $RepoRoot 'docs/AGENT_HOOKS.md'
$ProjectSettings = Join-Path $RepoRoot '.claude/settings.json'
$ProjectHookDir = Join-Path $RepoRoot '.claude/hooks'
$GlobalSettings = $GlobalSettingsPath

$advisories = New-Object System.Collections.Generic.List[string]
$failures = New-Object System.Collections.Generic.List[string]

function Get-SettingsHookGroups([string]$Path) {
    # The one walk over a settings file's hooks block. Both the registered-name set and the
    # PreToolUse matcher list come from here, so they cannot disagree about one file (S1621).
    $groups = New-Object System.Collections.Generic.List[object]
    $json = Get-FmsFileDoContent -LiteralPath $Path -Raw | ConvertFrom-Json
    if (-not $json.PSObject.Properties['hooks']) { return , $groups }
    foreach ($hookEvent in $json.hooks.PSObject.Properties) {
        foreach ($group in @($hookEvent.Value)) {
            $groups.Add([pscustomobject]@{ Event = $hookEvent.Name; Group = $group })
        }
    }
    return , $groups
}

function Get-HookNamesFromSettings([string]$Path) {
    # Returns the set of <name>.ps1 a settings file actually RUNS as a hook.
    #
    # The script that runs is the argument of `-File`; every other `.ps1` on the command line is
    # data, not a registration. S3299 registered a hook behind a shell `case` whose pre-filter
    # pattern mentions `a.ps1`, and a scan of all `.ps1` tokens reported the launcher itself as an
    # undocumented hook - a divergence that no edit to docs/AGENT_HOOKS.md could ever clear,
    # because the name it demanded is not a hook. Falls back to the old whole-command scan when a
    # command names no `-File`, so a differently shaped registration is still seen rather than
    # silently dropped: this gate's whole purpose is that an unlisted hook cannot hide.
    $names = New-Object System.Collections.Generic.HashSet[string]
    foreach ($entry in (Get-SettingsHookGroups $Path)) {
        foreach ($hook in @($entry.Group.hooks)) {
            if (-not $hook.command) { continue }
            # Not $matches: that is an automatic variable, and overwriting it here would clobber
            # the capture groups of any -match the caller ran.
            $fileRefs = [regex]::Matches($hook.command, '(?i)-File\s+"?[^"\s]*?([A-Za-z0-9._-]+)\.ps1')
            if ($fileRefs.Count -eq 0) {
                $fileRefs = [regex]::Matches($hook.command, '([A-Za-z0-9._-]+)\.ps1')
            }
            foreach ($m in $fileRefs) {
                [void]$names.Add($m.Groups[1].Value)
            }
        }
    }
    return $names
}

function Get-PreToolUseMatchers([string]$Path) {
    # S2918. Matchers of PreToolUse groups that actually run a hook command.
    $matchers = New-Object System.Collections.Generic.List[string]
    foreach ($entry in (Get-SettingsHookGroups $Path)) {
        if ($entry.Event -ne 'PreToolUse') { continue }
        $matcher = [string]$entry.Group.matcher
        if ([string]::IsNullOrWhiteSpace($matcher)) { continue }
        if (-not (@($entry.Group.hooks) | Where-Object { $_.command })) { continue }
        $matchers.Add($matcher)
    }
    return , $matchers
}

function Test-ToolMatched([string]$ToolName, $Matchers) {
    foreach ($matcher in $Matchers) {
        try {
            if ([regex]::IsMatch($ToolName, "^(?:$matcher)$")) { return $true }
        } catch {
            # A matcher that is not a valid regex cannot cover a tool name; the next one may.
            continue
        }
    }
    return $false
}

function Get-McpRowsFromInventory([string]$Path) {
    # S2918. Reads ONLY the "## MCP servers" table. Server name = first column's backticked token,
    # config = third column's first backticked token, one-way tools = every backticked token in the
    # fifth column ("none" carries no backticks and yields an empty list).
    $rows = New-Object System.Collections.Generic.List[object]
    $sectionSeen = $false
    $inSection = $false
    foreach ($line in (Get-FmsFileDoContent -LiteralPath $Path)) {
        if ($line -match '^##\s') {
            $inSection = ($line -match '^##\s+MCP servers\s*$')
            if ($inSection) { $sectionSeen = $true }
            continue
        }
        if (-not $inSection) { continue }
        if ($line -notmatch '^\|') { continue }
        $cols = $line -split '\|'
        if ($cols.Count -lt 7) { continue }
        $server = [regex]::Match($cols[1].Trim(), '^`([^`]+)`$')
        if (-not $server.Success) { continue }
        $config = [regex]::Match($cols[3], '`([^`]+)`')
        $tools = @([regex]::Matches($cols[5], '`([^`]+)`') | ForEach-Object { $_.Groups[1].Value })
        $rows.Add([pscustomobject]@{
            Server = $server.Groups[1].Value
            Config = if ($config.Success) { $config.Groups[1].Value } else { '' }
            Tools  = $tools
        })
    }
    return [pscustomobject]@{ SectionSeen = $sectionSeen; Rows = $rows }
}

function Get-InventoryRows([string]$Path) {
    # Reads ONLY the "## Inventory" table, so hook names mentioned in the surrounding prose (this
    # gate, a.ps1, query.ps1) are never mistaken for inventory entries. The name is the first
    # column; the Home column (fourth) is read only to learn whether the plugin serves the row
    # (S4295), and the name list is derived from these rows - a second parser could disagree with
    # the first about the same table (S1621).
    $rows = New-Object System.Collections.Generic.List[object]
    $inTable = $false
    foreach ($line in (Get-FmsFileDoContent -LiteralPath $Path)) {
        if ($line -match '^##\s') {
            $inTable = ($line -match '^##\s+Inventory\s*$')
            continue
        }
        if (-not $inTable) { continue }
        if ($line -notmatch '^\|') { continue }
        $cols = $line -split '\|'
        if ($cols.Count -lt 2) { continue }
        $m = [regex]::Match($cols[1].Trim(), '^`([A-Za-z0-9._-]+)\.ps1`$')
        if (-not $m.Success) { continue }
        $name = $m.Groups[1].Value
        $servedBy = $null
        $homeCell = if ($cols.Count -gt 4) { $cols[4].Trim() } else { '' }
        if ($homeCell -match '^plugin\b') {
            $absorbing = [regex]::Match($homeCell, '`([A-Za-z0-9._-]+)\.ps1`')
            $servedBy = if ($absorbing.Success) { $absorbing.Groups[1].Value } else { $name }
        }
        $rows.Add([pscustomobject]@{ Name = $name; ServedBy = $servedBy })
    }
    return , $rows
}

function Get-PluginHookRegistration([string]$InstalledPath, [string]$Plugin, [string]$GlobalPath, [string]$Repo) {
    # S4295. The hooks the installed plugin registers for THIS repository, or the reason none can be
    # judged. Judged = false is never a failure: the cache is per-machine, like ~/.claude/settings.json.
    $names = New-Object System.Collections.Generic.HashSet[string]
    $notJudged = {
        param([string]$Why)
        [pscustomobject]@{ Judged = $false; Names = $names; Note = "$Why - the plugin half was not judged" }
    }

    if (-not (Test-FmsFileDoPath -LiteralPath $InstalledPath)) {
        return (& $notJudged "$InstalledPath is absent on this machine")
    }
    try {
        $installed = Get-FmsFileDoContent -LiteralPath $InstalledPath -Raw | ConvertFrom-Json
    } catch {
        return (& $notJudged "$InstalledPath is present but unparsable")
    }

    $enabled = $null
    if (Test-FmsFileDoPath -LiteralPath $GlobalPath) {
        try {
            $globalJson = Get-FmsFileDoContent -LiteralPath $GlobalPath -Raw | ConvertFrom-Json
            if ($globalJson.PSObject.Properties['enabledPlugins']) { $enabled = $globalJson.enabledPlugins }
        } catch {
            # An unreadable settings file says nothing about enablement; the plugin is taken as enabled.
            $enabled = $null
        }
    }

    $entries = New-Object System.Collections.Generic.List[object]
    $disabled = $false
    $repoPath = [System.IO.Path]::GetFullPath($Repo).TrimEnd('\', '/')
    if ($installed.PSObject.Properties['plugins'] -and $null -ne $installed.plugins) {
        foreach ($p in $installed.plugins.PSObject.Properties) {
            if ($p.Name -notlike "$Plugin@*") { continue }
            if ($null -ne $enabled -and $enabled.PSObject.Properties[$p.Name] -and $enabled.PSObject.Properties[$p.Name].Value -eq $false) {
                $disabled = $true
                continue
            }
            foreach ($e in @($p.Value)) {
                # A project-scoped install belongs to one repository; another repository's hooks do not run here.
                if ($e.PSObject.Properties['projectPath'] -and $e.projectPath) {
                    $scoped = [System.IO.Path]::GetFullPath([string]$e.projectPath).TrimEnd('\', '/')
                    if ($scoped -ne $repoPath) { continue }
                }
                $entries.Add($e)
            }
        }
    }
    if ($entries.Count -eq 0) {
        if ($disabled) { return (& $notJudged "plugin '$Plugin' is installed but disabled in ~/.claude/settings.json") }
        return (& $notJudged "plugin '$Plugin' is not installed for this repository")
    }

    $judged = $false
    foreach ($e in $entries) {
        if (-not $e.installPath -or -not (Test-FmsFileDoPath -LiteralPath $e.installPath)) { continue }
        $judged = $true
        $hooksFile = Join-Path $e.installPath 'hooks/hooks.json'
        if (-not (Test-FmsFileDoPath -LiteralPath $hooksFile)) { continue }
        try {
            foreach ($n in (Get-HookNamesFromSettings $hooksFile)) { [void]$names.Add($n) }
        } catch {
            return (& $notJudged "$hooksFile is present but unparsable")
        }
    }
    if (-not $judged) {
        return (& $notJudged "the installed cache of plugin '$Plugin' is missing on disk")
    }
    return [pscustomobject]@{ Judged = $true; Names = $names; Note = '' }
}

function Get-HookNamesFromRuleSheet([string]$Path) {
    # S2872. Reads the backticked tokens inside the two sections that constitute the sheet's
    # coverage - "## The rules" and "## Not portable" - and nowhere else, so a hook named only
    # in the intro or in the closure section does not count as covered. Both the bare base name
    # and the `<name>.ps1` spelling are accepted: the sheet writes an imperative's hook without
    # the extension and cites a script path with it, and demanding one spelling would be a
    # formatting rule wearing a gate's clothes.
    $names = New-Object System.Collections.Generic.HashSet[string]
    $inSection = $false
    foreach ($line in (Get-FmsFileDoContent -LiteralPath $Path)) {
        if ($line -match '^##\s') {
            $inSection = ($line -match '^##\s+(The rules|Not portable)\s*$')
            continue
        }
        if (-not $inSection) { continue }
        foreach ($m in [regex]::Matches($line, '`([A-Za-z0-9._/-]+)`')) {
            $token = $m.Groups[1].Value
            [void]$names.Add($token)
            if ($token -match '^(.+)\.ps1$') { [void]$names.Add($Matches[1]) }
        }
    }
    # The comma is load-bearing: PowerShell unrolls an enumerable on output, so a sheet naming no
    # hook would return NOTHING and the caller's $sheetNames.Contains() would throw on $null -
    # which is exactly the "sheet forgot everything" case this comparison exists to report.
    return , $names
}

function Compare-Half([string]$Label, $Registered, $Inventory, $PluginServed) {
    foreach ($n in ($Registered | Sort-Object)) {
        if (-not $Inventory.Contains($n)) {
            $failures.Add("$Label hook '$n.ps1' is registered but absent from docs/AGENT_HOOKS.md")
        }
    }
    foreach ($n in ($Inventory | Sort-Object)) {
        # A plugin-served row is judged against the plugin's registrations, never the settings files.
        if ($PluginServed.Contains($n)) { continue }
        if (-not $Registered.Contains($n)) {
            $failures.Add("inventory names '$n.ps1' but it is registered in no settings file")
        }
    }
}

# --- read the inventory -------------------------------------------------------

. (Join-Path $PSScriptRoot 'lib/absent-input.ps1')

# S3075: .claude/ is gitignored whole, so the project half of this gate has no subject on a fresh
# clone, a release worktree or a CI runner. Asked before the inventory is parsed: the project
# settings file is what the gate compares the inventory AGAINST, so without it there is nothing to
# verify either way, and the exit-2 branch below would say "broken" about a published absence.
if (-not (Test-FmsFileDoPath -LiteralPath (Join-Path $RepoRoot '.claude'))) {
    Exit-InputAbsent -Gate 'assert-hook-inventory' -Path '.claude/' `
        -Reason 'gitignored - present only on a workstation checkout' -Allow:$AllowAbsentInput
}

if (-not (Test-FmsFileDoPath -LiteralPath $InventoryPath)) {
    Write-Error "hook-inventory: docs/AGENT_HOOKS.md not found - cannot verify" -ErrorAction Continue
    Write-Host 'assert-hook-inventory: COULD NOT VERIFY (docs/AGENT_HOOKS.md not found)'
    exit 2
}

try {
    $inventoryRows = Get-InventoryRows $InventoryPath
} catch {
    Write-Error "hook-inventory: could not parse docs/AGENT_HOOKS.md - $($_.Exception.Message)" -ErrorAction Continue
    Write-Host 'assert-hook-inventory: COULD NOT VERIFY (docs/AGENT_HOOKS.md could not be parsed)'
    exit 2
}

$inventory = New-Object System.Collections.Generic.HashSet[string]
$pluginServed = New-Object System.Collections.Generic.HashSet[string]
foreach ($row in $inventoryRows) {
    [void]$inventory.Add($row.Name)
    if ($row.ServedBy) { [void]$pluginServed.Add($row.Name) }
}

if ($inventory.Count -eq 0) {
    Write-Error "hook-inventory: the '## Inventory' table in docs/AGENT_HOOKS.md yielded no hook names - cannot verify" -ErrorAction Continue
    Write-Host 'assert-hook-inventory: COULD NOT VERIFY (the inventory table yielded no hook names)'
    exit 2
}

# --- project half: strict, always --------------------------------------------

if (-not (Test-FmsFileDoPath -LiteralPath $ProjectSettings)) {
    Write-Error "hook-inventory: .claude/settings.json not found - cannot verify the project half" -ErrorAction Continue
    Write-Host 'assert-hook-inventory: COULD NOT VERIFY (.claude/settings.json not found)'
    exit 2
}

try {
    $projectRegistered = Get-HookNamesFromSettings $ProjectSettings
} catch {
    Write-Error "hook-inventory: could not parse .claude/settings.json - $($_.Exception.Message)" -ErrorAction Continue
    Write-Host 'assert-hook-inventory: COULD NOT VERIFY (.claude/settings.json could not be parsed)'
    exit 2
}

# --- global half: only when the per-machine settings file is readable ---------

$globalRegistered = New-Object System.Collections.Generic.HashSet[string]
$globalJudged = $false

if (Test-FmsFileDoPath -LiteralPath $GlobalSettings) {
    try {
        $globalRegistered = Get-HookNamesFromSettings $GlobalSettings
        $globalJudged = $true
    } catch {
        $advisories.Add("~/.claude/settings.json is present but unparsable - the global half was not judged")
    }
} else {
    $advisories.Add("~/.claude/settings.json is absent on this machine - the global half was not judged")
}

# The inventory covers both homes, so compare it against the union of whatever
# was actually judged. Judging each half against the whole inventory would
# report every global hook as missing whenever the global file is absent.
$registered = New-Object System.Collections.Generic.HashSet[string]
foreach ($n in $projectRegistered) { [void]$registered.Add($n) }
foreach ($n in $globalRegistered) { [void]$registered.Add($n) }

if ($globalJudged) {
    Compare-Half 'registered' $registered $inventory $pluginServed
} else {
    # Only the project half can be judged in both directions. An inventory entry
    # that is not registered in the project settings may legitimately be a global
    # hook this machine does not carry, so it cannot be called a failure here.
    foreach ($n in ($projectRegistered | Sort-Object)) {
        if (-not $inventory.Contains($n)) {
            $failures.Add("project hook '$n.ps1' is registered but absent from docs/AGENT_HOOKS.md")
        }
    }
}

# --- plugin half: the installed plugin's own registrations (S4295) --------------
# Judged only where the installed cache is readable, for the same reason as the global half.

$plugin = Get-PluginHookRegistration $InstalledPluginsPath $PluginName $GlobalSettings $RepoRoot
if (-not $plugin.Judged) {
    $advisories.Add($plugin.Note)
} else {
    foreach ($row in $inventoryRows) {
        if (-not $row.ServedBy) { continue }
        if (-not $plugin.Names.Contains($row.ServedBy)) {
            $failures.Add("inventory names '$($row.Name).ps1' as served by the '$PluginName' plugin through '$($row.ServedBy).ps1', but the installed plugin registers no such hook")
        }
    }
    $pluginDocumented = New-Object System.Collections.Generic.HashSet[string]
    foreach ($row in $inventoryRows) {
        [void]$pluginDocumented.Add($row.Name)
        if ($row.ServedBy) { [void]$pluginDocumented.Add($row.ServedBy) }
    }
    foreach ($n in ($plugin.Names | Sort-Object)) {
        if (-not $pluginDocumented.Contains($n)) {
            $advisories.Add("plugin hook '$n.ps1' is registered by the '$PluginName' plugin but named in no row of docs/AGENT_HOOKS.md - the plugin inventories it in its own hooks/README.md")
        }
    }
}

# --- third comparison: the rule sheet (S2872) ---------------------------------
# Judged against the INVENTORY, not against the registered set: the inventory is the
# version-controlled list, so this half of the verdict reproduces on any machine exactly as the
# project half above does, while the global half may simply be absent here.

if (-not (Test-FmsFileDoPath -LiteralPath $RuleSheetPath)) {
    Write-Error "hook-inventory: $RuleSheetPath not found - cannot verify the rule sheet" -ErrorAction Continue
    Write-Host 'assert-hook-inventory: COULD NOT VERIFY (the rule sheet was not found)'
    exit 2
}

try {
    $sheetNames = Get-HookNamesFromRuleSheet $RuleSheetPath
} catch {
    Write-Error "hook-inventory: could not parse $RuleSheetPath - $($_.Exception.Message)" -ErrorAction Continue
    Write-Host 'assert-hook-inventory: COULD NOT VERIFY (the rule sheet could not be parsed)'
    exit 2
}

foreach ($n in ($inventory | Sort-Object)) {
    if (-not $sheetNames.Contains($n)) {
        $failures.Add("hook '$n.ps1' is in docs/AGENT_HOOKS.md but named in neither section of docs/NON_CLAUDE_RUNTIME_RULES.md - add an imperative under '## The rules' if it guards a decision the model makes, or a line under '## Not portable' saying why it gives no rule")
    }
}

# --- fourth comparison: MCP servers (S2918) -----------------------------------

$mcpServers = New-Object System.Collections.Generic.List[string]
if (Test-FmsFileDoPath -LiteralPath $McpConfigPath) {
    try {
        $mcpJson = Get-FmsFileDoContent -LiteralPath $McpConfigPath -Raw | ConvertFrom-Json
    } catch {
        Write-Error "hook-inventory: could not parse $McpConfigPath - $($_.Exception.Message)" -ErrorAction Continue
        Write-Host 'assert-hook-inventory: COULD NOT VERIFY (the .mcp.json file could not be parsed)'
        exit 2
    }
    if ($null -ne $mcpJson -and $mcpJson.PSObject.Properties['mcpServers'] -and $null -ne $mcpJson.mcpServers) {
        foreach ($p in $mcpJson.mcpServers.PSObject.Properties) { $mcpServers.Add($p.Name) }
    }
}

$mcpTable = Get-McpRowsFromInventory $InventoryPath
$trackedRows = @($mcpTable.Rows | Where-Object { $_.Config -eq '.mcp.json' })

if ($mcpServers.Count -gt 0 -and -not $mcpTable.SectionSeen) {
    $failures.Add(".mcp.json registers $($mcpServers.Count) MCP server(s) but docs/AGENT_HOOKS.md has no '## MCP servers' section - add one row per server with its one-way tools and their guard")
} else {
    $rowNames = @($mcpTable.Rows | ForEach-Object { $_.Server })
    foreach ($s in ($mcpServers | Sort-Object)) {
        if ($rowNames -notcontains $s) {
            $failures.Add("MCP server '$s' is in .mcp.json but has no row in the '## MCP servers' table of docs/AGENT_HOOKS.md - add it with its one-way tools and the hook that guards them")
        }
    }
    foreach ($row in $trackedRows) {
        if ($mcpServers -notcontains $row.Server) {
            $failures.Add("the '## MCP servers' table names '$($row.Server)' with config .mcp.json, but .mcp.json does not register it - drop the row or register the server")
        }
    }
    $matchers = Get-PreToolUseMatchers $ProjectSettings
    foreach ($row in $trackedRows) {
        foreach ($tool in $row.Tools) {
            $full = "mcp__$($row.Server)__$tool"
            if (-not (Test-ToolMatched $full $matchers)) {
                $failures.Add("one-way MCP tool '$full' is matched by no PreToolUse matcher in .claude/settings.json - register the guard in the same change that registers the server")
            }
        }
    }
}

# --- advisory: a hook file that nothing registers ------------------------------

if (Test-FmsFileDoPath -LiteralPath $ProjectHookDir) {
    foreach ($f in (Get-FmsFileDoChildItem -LiteralPath $ProjectHookDir -Filter '*.ps1' -File)) {
        if (-not $registered.Contains($f.BaseName)) {
            $advisories.Add("'.claude/hooks/$($f.Name)' is registered in no settings file - dead hook")
        }
    }
}

# --- verdict ------------------------------------------------------------------

foreach ($a in $advisories) { Write-Host "hook-inventory: ADVISORY - $a" }

if ($failures.Count -gt 0) {
    foreach ($f in $failures) { Write-Host "hook-inventory: FAIL - $f" }
    Write-Host "hook-inventory: expected: 0 | actual: $($failures.Count) divergence(s). Fix docs/AGENT_HOOKS.md or the registration - CLAUDE.md Rule 29."
    Write-Host @'
  Registering, removing or re-registering a hook edits the inventory in the SAME change. A hook
  changes what your tool calls do - refusing one, rewriting its input, attaching context - and a
  hook nobody documented is indistinguishable from a broken tool: the call behaves oddly and there
  is nothing to read. The two halves are judged differently on purpose. The project half travels
  with the repository, so it is judged strictly. The global half is per-machine and simply absent
  on a fresh checkout, so it is judged only where it is readable - failing on a file that cannot
  exist here would make the gate unpassable for everyone but this workstation.

  A row whose Home cell says `plugin` is judged against the installed canon plugin's own
  hooks/hooks.json (S4295), found through ~/.claude/plugins/installed_plugins.json. When the plugin
  folded the check into another script, write `plugin, in `<script>.ps1`` so the row names the
  script that is actually registered; a plugin release that renames or drops it shows up here.

  The same change also edits docs/NON_CLAUDE_RUNTIME_RULES.md (S2872). For a runtime with no hooks
  that sheet is the whole enforcement, so a hook it does not mention is a rule nobody outside
  Claude Code will ever be told. Either the hook guards a decision the model can make, and the
  sheet states it as an imperative, or it does not, and the sheet says so under "Not portable".
  Both answers are cheap; leaving the sheet silent is the only expensive one.

  An MCP server registered in .mcp.json gets a row under "## MCP servers" in the same change, and
  every one-way tool on that row needs a registered PreToolUse matcher (S2918). No other hook sees
  an MCP call, and the unattended runner bypasses permission prompts, so an unguarded uninstall
  tool is one call away from a device whose content cannot be restored.
'@
    # The reason must sit immediately before the exit: assert-exit-contract.ps1 walks back a bounded
    # number of lines looking for a printed reason, and the block above is longer than that window.
    Write-Error ("hook-inventory: FAIL - {0} divergence(s) between docs/AGENT_HOOKS.md and the live registrations." -f $failures.Count) -ErrorAction Continue
    if ($Gate) { Write-Host "assert-hook-inventory: FAIL ($($failures.Count) divergence(s) between docs/AGENT_HOOKS.md and the live registrations)"; exit 1 }
    Write-Host "assert-hook-inventory: PASS (report mode, -Gate not set; $($failures.Count) divergence(s) above)"
    exit 0
}

$halves = @('project')
if ($globalJudged) { $halves += 'global' }
if ($plugin.Judged) { $halves += 'plugin' }
$scope = if ($halves.Count -eq 1) { 'project only' } else { $halves -join ' + ' }
$liveCount = New-Object System.Collections.Generic.HashSet[string]
foreach ($n in $registered) { [void]$liveCount.Add($n) }
foreach ($n in $plugin.Names) { [void]$liveCount.Add($n) }
Write-Host "assert-hook-inventory: PASS ($($liveCount.Count) registered hook(s), $scope; rule sheet covers all $($inventory.Count) inventory hook(s); $($mcpServers.Count) .mcp.json server(s) listed and guarded)"
exit 0
