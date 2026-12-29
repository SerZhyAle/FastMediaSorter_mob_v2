#requires -Version 7.0
<#
.SYNOPSIS
    S2093: fails when a watch setting exists on one side of the phone/watch pair and not the other.

.DESCRIPTION
    The watch-settings list used to live in four independently maintained places - the transfer
    contract, the phone companion window, the watch settings screens and the published settings
    reference - so a setting added to one of them and not the others diverged silently and was found
    only when the owner could not see it where it was expected.

    S2093 made the list explicit in WearSettingsRegistry, mirrored per module. This gate checks the
    registry against every consumer derived from it and names the missing side. S2169 added the
    order dimension: the registry also declares the menu's group sequence and row order, and the
    gate compares that declaration against the rows both surfaces actually draw.

    Checks:
      1. The two WearSettingsRegistry copies list the same entry ids.
      2. A BOTH entry has a matching field in both WearSettingsPayload copies.
      3. A BOTH entry has a matching watch DataStore key.
      4. A non-BOTH entry carries a non-empty exceptionReason.
      5. A watch DataStore key a settings screen writes is present in the registry.
      6. An entry the owner can see is published in SettingsDocScopeCatalog.wearEntries.
      7. A BOTH entry's watch setter records an edit time (a stampedEdit call site).
      8. S2169 declaration completeness: the menu map names real entries exactly once, an entry
         with a watch row sits in the map exactly once, a mapped row declares its watchRowAnchor,
         a mapped non-WATCH_ONLY row declares its companionRowTag, and both registry copies agree
         on the map and on both anchor fields.
      9. S2169 watch order: each group's anchors resolve in that group's settings screens (or only
         in another group's screens, which is itself a finding), and per file the anchors follow
         the declared order.
     10. S2169 phone order: WearWatchSettingsGroup.kt draws every declared companionRowTag, and the
         rows appear grouped in the map's group order and in row order within each group. The
         wearViewMode / wearFileListViewMode / wearBackgroundMode_ prefixes match by occurrence,
         not as quoted whole tags.
     11. S2464 decoder contract table parity: every property in WearSettingsPayload has an exact
         matching entry in WearSettingsPayloadDecoder.EXPECTED with corresponding JsonKind matching
         its Kotlin type, no extra rows exist in EXPECTED, and the EXPECTED tables between phone and
         watch agree in keys, order and JsonKind.
     12. S2461 sync-time writer: markSynced is called only from the mirror store and
         MergeWearSettingsReportUseCase, across app_v2/src/main and app_v2/src/wearGms.
     13. S2620 mirrored enum vocabulary parity: for every pair in $mirroredEnums the watch enum's
         member names and the phone mirror's vocabulary are the same SET, and every field the watch
         resolves through fromNameOrDefault is declared in that table with the type its call site
         actually uses.
     14. S2799 resolver coverage: a BOTH entry is named by MergeWearSettingsReportUseCase (the phone
         merges the watch's report back into its mirror) and by ApplyWearSettingsUseCase (the watch
         applies the phone's push). Checks 2, 3 and 7 prove only that the value can travel and be
         ranked - not that either side reads it on arrival.
     15. S2923 report-reader coverage: a BOTH entry is named in the watch's outbound settings report
         (a named-argument assignment in GatherWearSettingsUseCase). Check 14 proves both sides
         resolve a field on arrival; the watch's outbound report is a hand-written list of its own,
         and a field missing from it never leaves the watch at all - which is how panelAutoHideSeconds
         sat everywhere except the one list that actually carries it to the phone.

    Check 13 is check 11 one level down. S2464 compares the field NAMES of the contract; a field
    whose value is an enum's constant name carries a second vocabulary INSIDE that value, and the two
    declarations of it are connected by nothing but matching text - the modules compile separately, so
    renaming a constant on one side alone compiles on both. The loss is silent in both directions: a
    phone-only constant is offered, chosen, sent, and collapsed to the default by fromNameOrDefault; a
    watch-only constant matches no row in the companion picker, which then shows a selection the owner
    never made. Sets, not order - declaration order already differs on a green tree, and on-screen
    order is check 9 and 10's subject. 13c is what keeps the table honest, the same job check 4 does
    for the declaration in assert-wear-mirrored-strings.ps1: a pair nobody declared produces no
    finding and no build error, so its absence is invisible unless something looks for it.

    Each side is read where it actually lives rather than where it ought to. The phone declares its
    three mirrors in two shapes - a real enum, or a const block under one prefix - since S2643 moved
    the view modes into WearSettingsPayload beside the other two. Before that they sat in the
    companion window as a listOf of value-to-label pairs and this gate read them there, because a
    gate that only starts working after an unrelated refactor lands would not have been run.

    A row literal may sit inside a helper composable defined below its call site (the bottom-helper
    idiom these screens use). Both order checks resolve such a literal to the helper's FIRST
    INVOCATION - the place the row is drawn - and repeat that walk until the root function is
    reached, because a helper is itself routinely called from another helper rather than from the
    screen's root. The result is the chain of positions from the outermost call down to the literal,
    and the two checks compare chains lexicographically, so rows are only ever ranked against each
    other at the level where their paths actually diverge. Rows written inline in the root resolve at
    their own literal position.

    S3373: one level of escalation was not enough, and a single level ranks positions taken from
    different depths. OtherSettingsScreen draws its album-art row from albumArtRows(), called inside
    otherSettingsItems(), which the root calls in turn: the album-art literal resolved to the inner
    call site while its neighbour written directly in otherSettingsItems() resolved to that function's
    own call site, far earlier in the file, and the gate reported a reversal of two rows the screen
    draws in the declared order.

    Rule 33 class, stated at birth: PER-TICKET. Its evidence exists only at the moment of the change -
    the author is the one who knows whether a new setting was meant to be one-sided - and the settings
    reference it guards is read by agents between releases, where staleness poisons decisions.

    S2824 kept that class and narrowed what it charges. Per-ticket placement says the AUTHOR pays;
    without -ChangedFiles this gate billed whichever session happened to close while someone else's
    half-written pair sat in the tree - 40 refused closures in seventeen days, nineteen of them
    consecutive. Passing the changed set makes the gate report such a divergence and decline to
    charge it (exit 3) when no file in $paths is in that set. A project-wide run passes nothing and
    is unchanged.

.PARAMETER Gate
    Fail-closed: exit 1 when a divergence is found and chargeable.

.PARAMETER Quiet
    Suppress the PASS line. Findings and the failure verdict are still printed.

.PARAMETER ChangedFiles
    Repo-relative paths of the files the caller changed, comma-joined. Supplying it lets the gate
    decline to charge a divergence when none of the files it declares in $paths is among them.
    Omit it - as assert-fast-gates.ps1 and the release path do - and every divergence stays fatal.

.NOTES
    Exit codes:
      0 - parity holds; or a divergence was reported without -Gate, matching the advisory shape of
          the sibling gates in assert-fast-gates.ps1.
      1 - a divergence was found and -Gate was passed.
      2 - a source file could not be read (a registry, a payload, the watch preferences, the doc
          catalog, a settings screen, the companion window, the watch apply use case or a mirrored
          enum declaration); or a registry parsed to zero entries; or a $mirroredEnums row parsed to
          zero members on either side; or ApplyWearSettingsUseCase yielded no enum-resolved call site
          at all - so nothing was actually checked. A caller must tell this from 1: "found a defect"
          and "did not look" are different answers, and every one of these cases would otherwise
          report the silent PASS that is exactly the failure this script exists to prevent.
      3 - S2824: a divergence was found, but no file this gate declares as an input is in
          -ChangedFiles, so it is not attributable to this run. The findings are printed. Distinct
          from 1 because the caller cannot fix it and from 0 because something IS wrong in the tree.
#>
[CmdletBinding()]
param(
    [switch]$Gate,
    [switch]$Quiet,
    # S1184/S1340: `pwsh -File` binds only the first element of a [string[]] and rejects the rest as
    # positional args, so callers comma-join and Expand-ChangedFiles splits it back.
    [string[]]$ChangedFiles
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

# S2642: the Kotlin declaration parsers are shared with assert-wear-wire-vocabulary-parity.ps1 - see
# that file's header for why one copy rather than two.
. (Join-Path $PSScriptRoot 'lib/wear-vocabulary-parsers.ps1')
# S2824: the chargeability test, shared with the other two fixed-input gates.
. (Join-Path $PSScriptRoot 'lib/fixed-input-scope.ps1')

$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)

$paths = [ordered]@{
    PhoneRegistry = 'app_v2/src/main/java/com/sza/fastmediasorter/domain/model/WearSettingsRegistry.kt'
    WatchRegistry = 'wear/src/main/java/com/sza/fastmediasorter/wear/domain/model/WearSettingsRegistry.kt'
    PhonePayload  = 'app_v2/src/main/java/com/sza/fastmediasorter/domain/model/WearSettingsPayload.kt'
    WatchPayload  = 'wear/src/main/java/com/sza/fastmediasorter/wear/domain/model/WearSettingsPayload.kt'
    WatchPrefs    = 'wear/src/main/java/com/sza/fastmediasorter/wear/data/preferences/WearPreferencesRepositoryImpl.kt'
    DocCatalog    = 'app_v2/src/main/java/com/sza/fastmediasorter/ui/settings/search/SettingsDocScopeCatalog.kt'
    WatchMediaTypes   = 'wear/src/main/java/com/sza/fastmediasorter/wear/ui/settings/MediaTypesSettingsScreen.kt'
    WatchBrowseCatalog = 'wear/src/main/java/com/sza/fastmediasorter/wear/domain/browse/BrowseCategoryCatalog.kt'
    WatchSlideshow = 'wear/src/main/java/com/sza/fastmediasorter/wear/ui/settings/SlideshowSettingsScreen.kt'
    WatchScreen    = 'wear/src/main/java/com/sza/fastmediasorter/wear/ui/settings/ScreenSettingsScreen.kt'
    WatchOther     = 'wear/src/main/java/com/sza/fastmediasorter/wear/ui/settings/OtherSettingsScreen.kt'
    PhoneRows      = 'app_v2/src/main/java/com/sza/fastmediasorter/ui/wear/companion/WearWatchSettingsGroup.kt'
    PhoneDecoder   = 'app_v2/src/main/java/com/sza/fastmediasorter/domain/model/WearSettingsPayloadDecoder.kt'
    WatchDecoder   = 'wear/src/main/java/com/sza/fastmediasorter/wear/domain/model/WearSettingsPayloadDecoder.kt'
    PhoneMerge     = 'app_v2/src/main/java/com/sza/fastmediasorter/domain/usecase/MergeWearSettingsReportUseCase.kt'
    WatchApply     = 'wear/src/main/java/com/sza/fastmediasorter/wear/domain/usecase/ApplyWearSettingsUseCase.kt'
    WatchGather    = 'wear/src/main/java/com/sza/fastmediasorter/wear/domain/usecase/GatherWearSettingsUseCase.kt'
    PhonePowerSaving = 'app_v2/src/main/java/com/sza/fastmediasorter/domain/model/PowerSavingTrigger.kt'
    WatchPowerSaving = 'wear/src/main/java/com/sza/fastmediasorter/wear/domain/model/PowerSavingTrigger.kt'
    WatchViewMode    = 'wear/src/main/java/com/sza/fastmediasorter/wear/domain/model/WearViewMode.kt'
    WatchBackgroundMode = 'wear/src/main/java/com/sza/fastmediasorter/wear/domain/model/WearBackgroundMode.kt'
    WatchColorScheme = 'wear/src/main/java/com/sza/fastmediasorter/wear/domain/model/WearColorScheme.kt'
    PhoneUnitSystem  = 'app_v2/src/main/java/com/sza/fastmediasorter/domain/model/UnitSystem.kt'
    WatchUnitSystem  = 'wear/src/main/java/com/sza/fastmediasorter/wear/domain/model/UnitSystem.kt'
}

# S2169: which files a menu group's watch rows live in (keys into $paths)...
$groupFiles = @{
    MEDIA_TYPES = @('WatchMediaTypes', 'WatchBrowseCatalog')
    SLIDESHOW   = @('WatchSlideshow')
    SCREEN      = @('WatchScreen')
    OTHER       = @('WatchOther')
}

# S2169: ...and, per file, the function that draws the group's rows. A literal found inside any
# OTHER function escalates to that function's first invocation. BrowseCategoryCatalog declares its
# type sets at object level, so it needs no root and every literal resolves where it stands.
$orderRoots = @{
    WatchMediaTypes    = 'MediaTypesSettingsScreen'
    WatchSlideshow     = 'SlideshowSettingsScreen'
    WatchScreen        = 'ScreenSettingsScreen'
    WatchOther         = 'OtherSettingsScreen'
    WatchBrowseCatalog = ''
    PhoneRows          = 'WearWatchSettingsGroup'
}

# S2620: the enum vocabularies whose MEMBER NAMES ride the settings contract as strings. One row per
# vocabulary, not per field - WearViewMode serves both viewMode and fileListViewMode.
#
# Declared here rather than in Kotlin because an annotation would have to be written twice, once per
# module, which is the hand-mirrored duplication this check exists to catch; and it cannot be derived
# from WearSettingsPayloadDecoder.EXPECTED, whose JsonKind is STRING for all five fields and so cannot
# tell a free-text field from one carrying a constant name. Same shape and lifetime as the two tables
# above, which is why it is a table here and not a .psd1 beside the script.
#
# 'Kind' says how to read a side, and there are two shapes: a real enum, or a const block under one
# prefix. There were three until S2643 - the companion window declared the view modes as a listOf of
# value-to-label pairs, the weakest of the forms, and S2620 could not consolidate it because that file
# carried three detekt findings it had not created. S2643 cleared them and moved the constants into
# WearSettingsPayload, so this row reads them by prefix like its two neighbours and the 'pairs' parser
# is gone. The listOf in the companion window survives as a label table only, and its values now come
# from the same constants this row reads.
$mirroredEnums = @(
    @{
        Name       = 'PowerSavingTrigger'
        Fields     = @('powerSavingTrigger')
        WatchKey   = 'WatchPowerSaving'; WatchKind = 'enum';  WatchType = 'PowerSavingTrigger'
        PhoneKey   = 'PhonePowerSaving'; PhoneKind = 'enum';  PhoneType = 'PowerSavingTrigger'
    },
    @{
        Name       = 'WearViewMode'
        Fields     = @('viewMode', 'fileListViewMode')
        WatchKey   = 'WatchViewMode';    WatchKind = 'enum';  WatchType = 'WearViewMode'
        PhoneKey   = 'PhonePayload';     PhoneKind = 'const'; PhonePrefix = 'VIEW_MODE_'
    },
    @{
        Name       = 'WearBackgroundMode'
        Fields     = @('backgroundMode')
        WatchKey   = 'WatchBackgroundMode'; WatchKind = 'enum';  WatchType = 'WearBackgroundMode'
        PhoneKey   = 'PhonePayload';        PhoneKind = 'const'; PhonePrefix = 'BACKGROUND_MODE_'
    },
    @{
        Name       = 'WearColorScheme'
        Fields     = @('colorScheme')
        WatchKey   = 'WatchColorScheme'; WatchKind = 'enum';  WatchType = 'WearColorScheme'
        PhoneKey   = 'PhonePayload';     PhoneKind = 'const'; PhonePrefix = 'COLOR_SCHEME_'
    },
    @{
        # S2731: PHONE_ONLY, resolved by the bespoke applyUnitSystem() the same way applyLanguage()
        # resolves appLanguage - no apply(resolver, ...) call site, so Read-AppliedEnumFields' second
        # anchor (gate.carries(...)) is what finds it.
        Name       = 'UnitSystem'
        Fields     = @('unitSystem')
        WatchKey   = 'WatchUnitSystem'; WatchKind = 'enum'; WatchType = 'UnitSystem'
        PhoneKey   = 'PhoneUnitSystem'; PhoneKind = 'enum'; PhoneType = 'UnitSystem'
    }
)

$text = @{}
foreach ($name in $paths.Keys) {
    $full = Join-Path $root $paths[$name]
    if (-not (Test-FmsFileDoPath -LiteralPath $full)) {
        Write-Error "assert-wear-settings-parity: COULD NOT VERIFY - missing $($paths[$name])" -ErrorAction Continue
        exit 2
    }
    $text[$name] = Get-FmsFileDoContent -LiteralPath $full -Raw
}

# S2655: the watch settings live in a themed section per topic, not in one class, so "the watch
# stores this key" and "the watch setter stamps this field" are questions about the whole
# data/preferences tree. Reading only WearPreferencesRepositoryImpl.kt reported every shared setting
# as unstored the day the sections were split out, while every key and every stampedEdit call was
# still exactly where it had always been.
$watchPrefsRoot = Join-Path $root 'wear/src/main/java/com/sza/fastmediasorter/wear/data/preferences'
$text.WatchPrefs = (Get-FmsFileDoChildItem -LiteralPath $watchPrefsRoot -Recurse -File -Filter '*.kt' |
    Sort-Object FullName |
    ForEach-Object { Get-FmsFileDoContent -LiteralPath $_.FullName -Raw }) -join "`n"

# One WearSettingScope( .. ) block per entry. Parsed rather than executed, because the gate has to
# read both modules and neither compiles into the other.
function Read-RegistryEntries {
    param([string]$Source, [string]$Label)

    # Split on the constructor name rather than trying to balance parentheses: an exceptionReason is a
    # concatenated multi-line string containing its own brackets, which no single regex survives.
    $entries = @()
    $chunks = $Source -split 'WearSettingScope\('
    foreach ($body in ($chunks | Select-Object -Skip 1)) {
        $field = [regex]::Match($body, 'field\s*=\s*"(?<v>[^"]+)"')
        if (-not $field.Success) { continue }
        $key = [regex]::Match($body, 'watchPreferenceKey\s*=\s*"(?<v>[^"]+)"')
        $doc = [regex]::Match($body, 'docScopeId\s*=\s*"(?<v>[^"]+)"')
        $own = [regex]::Match($body, 'ownership\s*=\s*WearSettingOwnership\.(?<v>\w+)')
        $reason = [regex]::Match($body, 'exceptionReason\s*=\s*"(?<v>[^"]+)"')
        $anchor = [regex]::Match($body, 'watchRowAnchor\s*=\s*"(?<v>[^"]+)"')
        $tag = [regex]::Match($body, 'companionRowTag\s*=\s*"(?<v>[^"]+)"')
        $entries += [pscustomobject]@{
            Field     = $field.Groups['v'].Value
            WatchKey  = if ($key.Success) { $key.Groups['v'].Value } else { $null }
            DocScope  = if ($doc.Success) { $doc.Groups['v'].Value } else { $null }
            Ownership = if ($own.Success) { $own.Groups['v'].Value } else { 'UNKNOWN' }
            Reason    = if ($reason.Success) { $reason.Groups['v'].Value } else { $null }
            Anchor    = if ($anchor.Success) { $anchor.Groups['v'].Value } else { $null }
            Tag       = if ($tag.Success) { $tag.Groups['v'].Value } else { $null }
            Source    = $Label
        }
    }
    return $entries
}

# S2169: the menuRowsByGroup declaration, group id -> ordered field list, in declaration order.
function Read-MenuMap {
    param([string]$Source)

    $map = [ordered]@{}
    foreach ($m in [regex]::Matches($Source, '"(?<group>[A-Z_]+)"\s+to\s+listOf\((?<body>[^)]*)\)')) {
        $fields = @([regex]::Matches($m.Groups['body'].Value, '"(?<f>[^"]+)"') |
            ForEach-Object { $_.Groups['f'].Value })
        $map[$m.Groups['group'].Value] = $fields
    }
    return $map
}

# S2169: where a row anchor or tag is DRAWN in one file. A literal inside a non-root function
# escalates to that function's first invocation (bottom helpers are defined below their call sites),
# and S3373 repeats the walk up to the root function, returning the whole chain of positions -
# outermost call first, literal last. Ranking two rows means comparing their chains, not two numbers
# taken from whatever depth each row happened to sit at.
function Get-RowPosition {
    param([string]$Source, [string]$Token, [string]$RootFun)

    $literal = $Source.IndexOf($Token, [System.StringComparison]::Ordinal)
    if ($literal -lt 0) { return $null }

    $chain = [System.Collections.Generic.List[int]]::new()
    $chain.Add($literal)
    $helper = $null
    $invoked = $true
    $walked = @{}
    $cursor = $literal
    while ($true) {
        $declName = $null
        foreach ($decl in [regex]::Matches($Source, '(?m)^\s*(?:private\s+|internal\s+)?fun\s+(?<name>\w+)\s*\(')) {
            if ($decl.Index -gt $cursor) { break }
            $declName = $decl.Groups['name'].Value
        }
        # A recursive helper would send the walk round the same function for ever; it resolves where
        # it stands instead.
        if ($null -eq $declName -or $declName -eq $RootFun -or $walked.ContainsKey($declName)) { break }
        $walked[$declName] = $true
        if ($null -eq $helper) { $helper = $declName }
        $call = [regex]::Match($Source, "(?<!fun\s)\b$([regex]::Escape($declName))\s*\(")
        if (-not $call.Success) {
            $invoked = $false
            break
        }
        $cursor = $call.Index
        $chain.Insert(0, $cursor)
    }
    return [pscustomobject]@{
        Chain   = $chain.ToArray()
        Draw    = $chain[0]
        Literal = $literal
        Helper  = $helper
        Invoked = $invoked
    }
}

# S3373: is $First drawn before $Second. Lexicographic over the two chains, so rows sharing an outer
# call are separated by the first position at which their paths differ.
function Test-RowBefore {
    param([pscustomobject]$First, [pscustomobject]$Second)

    $a = $First.Chain
    $b = $Second.Chain
    $shared = [Math]::Min($a.Count, $b.Count)
    for ($i = 0; $i -lt $shared; $i++) {
        if ($a[$i] -ne $b[$i]) { return $a[$i] -lt $b[$i] }
    }
    return $a.Count -lt $b.Count
}

# S2464: parses property names and their Kotlin types from data class WearSettingsPayload(...).
function Read-PayloadFields {
    param([string]$Source)

    $match = [regex]::Match($Source, '(?s)data\s+class\s+WearSettingsPayload\s*\((?<params>.*?)\)\s*(?:\{|$)')
    if (-not $match.Success) { return [ordered]@{} }
    $paramsBlock = $match.Groups['params'].Value
    $fields = [ordered]@{}
    foreach ($line in ($paramsBlock -split "`n")) {
        $cleanLine = $line.Trim()
        if ($cleanLine.StartsWith('//') -or $cleanLine.StartsWith('/*') -or [string]::IsNullOrWhiteSpace($cleanLine)) { continue }
        $cleanLine = $cleanLine -replace '//.*$', ''
        $serMatch = [regex]::Match($cleanLine, '@SerializedName\("(?<name>[^"]+)"\)')
        $valMatch = [regex]::Match($cleanLine, 'val\s+(?<name>\w+)\s*:\s*(?<type>.+?)(?:\s*=\s*.*|\s*,\s*$|\s*$)')
        if ($valMatch.Success) {
            $wireName = if ($serMatch.Success) { $serMatch.Groups['name'].Value } else { $valMatch.Groups['name'].Value }
            $propType = $valMatch.Groups['type'].Value.Trim()
            $fields[$wireName] = $propType
        }
    }
    return $fields
}

# S2464: parses the EXPECTED map entries from WearSettingsPayloadDecoder.kt (field name -> JsonKind name).
function Read-DecoderExpected {
    param([string]$Source)

    $match = [regex]::Match($Source, '(?s)EXPECTED\s*:\s*Map<String,\s*JsonKind>\s*=\s*linkedMapOf\((?<entries>.*?)\)')
    if (-not $match.Success) { return [ordered]@{} }
    $entriesBlock = $match.Groups['entries'].Value
    $expected = [ordered]@{}
    foreach ($m in [regex]::Matches($entriesBlock, '"(?<name>[^"]+)"\s+to\s+JsonKind\.(?<kind>[A-Z_]+)')) {
        $expected[$m.Groups['name'].Value] = $m.Groups['kind'].Value
    }
    return $expected
}

# S2464: maps a Kotlin type from WearSettingsPayload to its corresponding JsonKind enum name.
function Get-ExpectedJsonKind {
    param([string]$KotlinType)

    $base = $KotlinType.TrimEnd('?').Trim()
    if ($base -eq 'Boolean') { return 'BOOLEAN' }
    if ($base -in @('Int', 'Long', 'Float', 'Double', 'Short', 'Byte', 'Number')) { return 'NUMBER' }
    if ($base -eq 'String') { return 'STRING' }
    if ($base -match '^(?:Map|JsonObject|Set|List)<?') { return 'OBJECT' }
    return 'UNKNOWN'
}

# S2620: the member names of one `enum class`, in declaration order. S2642 moved the parse itself into
# scripts/quality/lib/wear-vocabulary-parsers.ps1, shared with assert-wear-wire-vocabulary-parity.ps1:
# two gates answering "what is declared in this file" must answer with one body of code, or a fix
# landed in one leaves the other reading a different vocabulary and the two disagree in silence
# (S1621). The move also fixed a live defect - the previous line-by-line scan returned one member of
# four for a single-line `enum class X { A, B, C }`, and two such sides compared as one-against-one
# and passed green while the rest of the members drifted unchecked.
function Read-EnumMembers {
    param([string]$Source, [string]$TypeName)

    return Get-KotlinEnumMember -Source $Source -TypeName $TypeName
}

# S2620: the string VALUES of `const val <Prefix>.. = ".."`. The value is what travels, not the
# constant's own name, so this returns the same vocabulary Read-EnumMembers does for the other side.
# The shared library returns name -> value; this channel compares values alone, so the keys are
# dropped here rather than in the library, where the other gate needs them (S2642 ADR-3).
function Read-ConstValues {
    param([string]$Source, [string]$Prefix)

    return @((Get-KotlinConstMap -Source $Source -Prefix $Prefix).Values)
}

# S2620: which payload fields the watch resolves through an enum, read from the apply(..) call sites
# themselves. Split on the call name for the reason Read-RegistryEntries does - the lambda bodies
# contain their own brackets and no single balanced regex survives them. Returns field -> enum type.
function Read-AppliedEnumFields {
    param([string]$Source)

    # S2731: a field enters resolution through one of two shapes - the shared apply(resolver, "field",
    # ...) helper (BOTH-owned fields, merged), or the bespoke gate.carries("field") check a one-way
    # PHONE_ONLY function like applyLanguage()/applyUnitSystem() reads directly, bypassing the resolver
    # on purpose because there is nothing on the watch side to merge against. Splitting on the first
    # anchor alone let a bespoke function's fromNameOrDefault() call bleed into the PRECEDING
    # apply(resolver, ...) field's chunk, since nothing closed that chunk until the next apply(resolver,
    # or end of file - mislabelling unitSystem's resolution as panelAutoHideSeconds' the moment
    # applyUnitSystem was added after it with no intervening apply(resolver, ...) call.
    $found = [ordered]@{}
    $anchorPattern = 'apply\(\s*resolver\s*,\s*"(?<v1>[^"]+)"|gate\.carries\(\s*"(?<v2>[^"]+)"\s*\)'
    $anchors = [regex]::Matches($Source, $anchorPattern)
    for ($i = 0; $i -lt $anchors.Count; $i++) {
        $anchor = $anchors[$i]
        $field = if ($anchor.Groups['v1'].Success) { $anchor.Groups['v1'].Value } else { $anchor.Groups['v2'].Value }
        $chunkStart = $anchor.Index + $anchor.Length
        $chunkEnd = if ($i + 1 -lt $anchors.Count) { $anchors[$i + 1].Index } else { $Source.Length }
        $chunk = $Source.Substring($chunkStart, $chunkEnd - $chunkStart)
        $resolver = [regex]::Match($chunk, '(?<type>\w+)\.fromNameOrDefault\s*\(')
        if ($resolver.Success) { $found[$field] = $resolver.Groups['type'].Value }
    }
    return $found
}

$phoneEntries = Read-RegistryEntries -Source $text.PhoneRegistry -Label 'phone'
$watchEntries = Read-RegistryEntries -Source $text.WatchRegistry -Label 'watch'

if ($phoneEntries.Count -eq 0 -or $watchEntries.Count -eq 0) {
    Write-Error 'assert-wear-settings-parity: COULD NOT VERIFY - a registry parsed to zero entries.' -ErrorAction Continue
    exit 2
}

$phoneByField = @{}
foreach ($e in $phoneEntries) { $phoneByField[$e.Field] = $e }
$watchByField = @{}
foreach ($e in $watchEntries) { $watchByField[$e.Field] = $e }

$findings = @()

# 1. Both copies list the same entry ids.
$phoneFields = $phoneEntries.Field | Sort-Object
$watchFields = $watchEntries.Field | Sort-Object
foreach ($missing in ($phoneFields | Where-Object { $_ -notin $watchFields })) {
    $findings += "S2093: '$missing' is in the phone WearSettingsRegistry and missing from the watch copy."
}
foreach ($missing in ($watchFields | Where-Object { $_ -notin $phoneFields })) {
    $findings += "S2093: '$missing' is in the watch WearSettingsRegistry and missing from the phone copy."
}

# The watch DataStore keys, and the fields the setters stamp.
$prefKeys = [regex]::Matches($text.WatchPrefs, '(?:boolean|int|long|string)PreferencesKey\("(?<v>[^"]+)"\)') |
    ForEach-Object { $_.Groups['v'].Value }
$stampedFields = [regex]::Matches($text.WatchPrefs, 'stampedEdit\("(?<v>[^"]+)"\)') |
    ForEach-Object { $_.Groups['v'].Value }
$docScopeKeys = [regex]::Matches($text.DocCatalog, 'key\s*=\s*"(?<v>[^"]+)"') |
    ForEach-Object { $_.Groups['v'].Value }

foreach ($entry in $phoneEntries) {
    $field = $entry.Field

    if ($entry.Ownership -eq 'BOTH') {
        # 2. A shared setting must ride the contract on both sides.
        if ($text.PhonePayload -notmatch "(?m)^\s*(?:@SerializedName\(""$([regex]::Escape($field))""\)\s*)?val\s+$([regex]::Escape($field))\b") {
            $findings += "S2093: '$field' is in the registry as BOTH but has no field in the phone WearSettingsPayload."
        }
        if ($text.WatchPayload -notmatch "(?m)^\s*(?:@SerializedName\(""$([regex]::Escape($field))""\)\s*)?val\s+$([regex]::Escape($field))\b") {
            $findings += "S2093: '$field' is in the registry as BOTH but has no field in the watch WearSettingsPayload."
        }
        # 3. A shared setting must be stored on the watch.
        if (-not $entry.WatchKey) {
            $findings += "S2093: '$field' is in the registry as BOTH but declares no watch DataStore key."
        } elseif ($entry.WatchKey -notin $prefKeys) {
            $findings += "S2093: '$field' names watch key '$($entry.WatchKey)', which no watch preferences section declares."
        }
        # 7. A shared setting must record when it changed, or the merge cannot rank it.
        if ($field -notin $stampedFields) {
            $findings += "S2093: '$field' is BOTH but no watch preferences setter stamps it - add stampedEdit(""$field"")."
        }
        # 14. S2799: a shared setting must also be RESOLVED on both sides. Checks 2, 3 and 7 prove the
        #     value can travel and can be ranked; neither says anyone reads it on arrival. Both
        #     resolvers name their fields in a hand-written list, so a setting added to the contract
        #     after a list was written passes every check above and is dropped in silence by whichever
        #     side omits it - which is how disableAnimations, powerSavingTrigger and panelAutoHideSeconds
        #     reached the phone over the wire and never reached its mirror.
        $escaped = [regex]::Escape($field)
        if ($text.PhoneMerge -notmatch "merge\.(?:required|optional)\(\s*""$escaped""") {
            $findings += "S2093: '$field' is BOTH but MergeWearSettingsReportUseCase does not merge it - a watch edit to it never reaches the phone mirror."
        }
        if ($text.WatchApply -notmatch "apply\(\s*resolver\s*,\s*""$escaped""") {
            $findings += "S2093: '$field' is BOTH but ApplyWearSettingsUseCase does not apply it - a phone edit to it never reaches the watch."
        }
        # 15. S2923: a shared setting must also be read back OUT on the watch. Check 14 proves both
        #     sides resolve the field on arrival, and checks 2, 3 and 7 prove it can travel - but the
        #     phone mirror only learns a watch edit through the report the watch assembles, and that
        #     assembly is a hand-written list of its own. panelAutoHideSeconds sat in the registry,
        #     the payload, the store, the decoder, the apply and the merge, and still never left the
        #     watch, because this reader was simply never written.
        if ($text.WatchGather -notmatch "(?m)^\s*$escaped\s*=") {
            $findings += "S2923: '$field' is BOTH but GatherWearSettingsUseCase does not report it - a watch edit to it never reaches the phone."
        }
    } else {
        # 4. A one-sided setting without a recorded reason is indistinguishable from a forgotten one.
        if ([string]::IsNullOrWhiteSpace($entry.Reason)) {
            $findings += "S2093: '$field' is $($entry.Ownership) with no exceptionReason - record why, or make it BOTH."
        }
    }

    # 6. What the owner can see must be published, or the reference stops describing the real set.
    if ($entry.DocScope -and $entry.DocScope -notin $docScopeKeys) {
        $findings += "S2093: '$field' names doc entry '$($entry.DocScope)', absent from SettingsDocScopeCatalog.wearEntries."
    }
}

# 5. A watch key a settings screen writes and the registry does not know about is the divergence
#    itself, arriving from the other direction.
$registryKeys = $phoneEntries.WatchKey | Where-Object { $_ }
foreach ($stamped in ($stampedFields | Sort-Object -Unique)) {
    if ($stamped -notin $phoneFields) {
        $findings += "S2093: a watch preferences setter stamps '$stamped', which is in no WearSettingsRegistry entry."
    }
}
foreach ($entry in $watchEntries) {
    if ($entry.Ownership -ne 'BOTH') { continue }
    if ($entry.WatchKey -and $entry.WatchKey -notin $registryKeys) {
        $findings += "S2093: watch registry entry '$($entry.Field)' names key '$($entry.WatchKey)', which the phone copy does not."
    }
}

# 8. S2169 declaration completeness: the menu map and the entry list describe one world, and the
#    two copies agree on it. The watch copy drives this check and check 9 (the watch menu is the
#    canonical order, ADR-1); the phone copy drives check 10.
$phoneMap = Read-MenuMap -Source $text.PhoneRegistry
$watchMap = Read-MenuMap -Source $text.WatchRegistry
if (@($phoneMap.Keys).Count -eq 0 -or @($watchMap.Keys).Count -eq 0) {
    Write-Error 'assert-wear-settings-parity: COULD NOT VERIFY - a registry parsed to an empty menu map.' -ErrorAction Continue
    exit 2
}
if ((@($phoneMap.Keys) -join '|') -ne (@($watchMap.Keys) -join '|')) {
    $findings += "S2169: menu map group sequence differs between copies - phone '$(@($phoneMap.Keys) -join ' -> ')' vs watch '$(@($watchMap.Keys) -join ' -> ')'."
} else {
    foreach ($group in $watchMap.Keys) {
        if ((@($phoneMap[$group]) -join '|') -ne (@($watchMap[$group]) -join '|')) {
            $findings += "S2169: menu map group $group differs between copies - phone [$(@($phoneMap[$group]) -join ', ')] vs watch [$(@($watchMap[$group]) -join ', ')]."
        }
    }
}
foreach ($p in $phoneEntries) {
    $w = $watchByField[$p.Field]
    if ($null -eq $w) { continue }
    if ($p.Anchor -ne $w.Anchor) {
        $findings += "S2169: '$($p.Field)' declares watchRowAnchor '$($p.Anchor)' in the phone copy and '$($w.Anchor)' in the watch copy."
    }
    if ($p.Tag -ne $w.Tag) {
        $findings += "S2169: '$($p.Field)' declares companionRowTag '$($p.Tag)' in the phone copy and '$($w.Tag)' in the watch copy."
    }
}
$mappedCount = @{}
foreach ($group in $watchMap.Keys) {
    if ($group -notin $groupFiles.Keys) {
        $findings += "S2169: menu map declares group $group, which has no settings screen in the gate's group-file table."
        continue
    }
    foreach ($f in $watchMap[$group]) {
        $mappedCount[$f] = 1 + $(if ($mappedCount.ContainsKey($f)) { $mappedCount[$f] } else { 0 })
    }
}
foreach ($f in $watchMap.Values | ForEach-Object { $_ }) {
    if ($f -notin $watchByField.Keys) {
        $findings += "S2169: menu map names field '$f', which is in no WearSettingsRegistry entry."
    }
}
foreach ($entry in $watchEntries) {
    $count = if ($mappedCount.ContainsKey($entry.Field)) { $mappedCount[$entry.Field] } else { 0 }
    if ($null -ne $entry.Anchor) {
        if ($count -eq 0) {
            $findings += "S2169: '$($entry.Field)' declares watchRowAnchor '$($entry.Anchor)' but sits in no menuRowsByGroup group."
        } elseif ($count -gt 1) {
            $findings += "S2169: '$($entry.Field)' appears $count times in menuRowsByGroup - a row has exactly one place."
        }
    } elseif ($count -gt 0) {
        $findings += "S2169: '$($entry.Field)' sits in menuRowsByGroup but declares no watchRowAnchor."
    }
    if ($count -gt 0 -and $entry.Ownership -ne 'WATCH_ONLY' -and $null -eq $entry.Tag) {
        $findings += "S2169: mapped row '$($entry.Field)' is $($entry.Ownership) but declares no companionRowTag."
    }
}

# 9. S2169 watch order: each mapped anchor resolves in its own group's screens, and per file the
#    resolved draw positions follow the declared order.
foreach ($group in $watchMap.Keys) {
    if ($group -notin $groupFiles.Keys) { continue }
    foreach ($f in $watchMap[$group]) {
        $entry = $watchByField[$f]
        if ($null -eq $entry -or $null -eq $entry.Anchor) { continue }
        $resolvingGroups = @()
        foreach ($scanGroup in $groupFiles.Keys) {
            foreach ($fileKey in $groupFiles[$scanGroup]) {
                if ($text[$fileKey].Contains($entry.Anchor)) { $resolvingGroups += $scanGroup }
            }
        }
        if ($resolvingGroups.Count -eq 0) {
            $findings += "S2169: watch row '$f' anchor '$($entry.Anchor)' matches no settings screen."
        } elseif ($group -notin $resolvingGroups) {
            $findings += "S2169: watch row '$f' anchor '$($entry.Anchor)' resolves only in group(s) [$($resolvingGroups -join ', ')], not in its own group $group."
        }
    }
    foreach ($fileKey in $groupFiles[$group]) {
        $present = @()
        foreach ($f in $watchMap[$group]) {
            $entry = $watchByField[$f]
            if ($null -eq $entry -or $null -eq $entry.Anchor) { continue }
            $pos = Get-RowPosition -Source $text[$fileKey] -Token $entry.Anchor -RootFun $orderRoots[$fileKey]
            if ($null -ne $pos) {
                $present += [pscustomobject]@{ Field = $f; Anchor = $entry.Anchor; Pos = $pos }
            }
        }
        for ($i = 1; $i -lt $present.Count; $i++) {
            $a = $present[$i - 1]
            $b = $present[$i]
            $ordered = Test-RowBefore -First $a.Pos -Second $b.Pos
            if (-not $ordered) {
                $findings += "S2169: watch group $group - '$($a.Field)' (anchor $($a.Anchor)) is declared before '$($b.Field)' (anchor $($b.Anchor)) but $($paths[$fileKey]) draws them the other way round."
            }
        }
    }
}

# 10. S2169 phone order: the companion window draws every declared tag, grouped and ordered like
#     the menu map. WATCH_ONLY rows carry no tag and no phone row.
$prevRow = $null
foreach ($group in $phoneMap.Keys) {
    if ($group -notin $groupFiles.Keys) { continue }
    foreach ($f in $phoneMap[$group]) {
        $entry = $phoneByField[$f]
        if ($null -eq $entry -or $null -eq $entry.Tag) { continue }
        $pos = Get-RowPosition -Source $text.PhoneRows -Token $entry.Tag -RootFun $orderRoots['PhoneRows']
        if ($null -eq $pos) {
            $findings += "S2169: companion row tag '$($entry.Tag)' (field $f) is declared but WearWatchSettingsGroup.kt never draws it."
            continue
        }
        if (-not $pos.Invoked) {
            $findings += "S2169: companion row tag '$($entry.Tag)' (field $f) sits inside helper '$($pos.Helper)', which the window never invokes."
            continue
        }
        if ($null -ne $prevRow) {
            $ordered = Test-RowBefore -First $prevRow.Pos -Second $pos
            if (-not $ordered) {
                $findings += "S2169: companion window draws '$($prevRow.Tag)' ($($prevRow.Field)) before '$($entry.Tag)' ($f), but the menu map declares group $($prevRow.Group) before $group with the rows in the opposite order."
            }
        }
        $prevRow = [pscustomobject]@{ Group = $group; Field = $f; Tag = $entry.Tag; Pos = $pos }
    }
}

# 11. S2464: every field in WearSettingsPayload must be listed in WearSettingsPayloadDecoder.EXPECTED
#     with matching JsonKind, no extra rows in EXPECTED, and phone/watch decoders in full symmetry.
#     A field present in the model but missing from its EXPECTED table is dropped on arrival and
#     decodes as null, so the new capability fails silently across builds (S2461/S2462 finding).
$sides = @(
    @{ Name = 'phone'; PayloadKey = 'PhonePayload'; DecoderKey = 'PhoneDecoder' },
    @{ Name = 'watch'; PayloadKey = 'WatchPayload'; DecoderKey = 'WatchDecoder' }
)
foreach ($side in $sides) {
    $payloadFields = Read-PayloadFields -Source $text[$side.PayloadKey]
    $decoderExpected = Read-DecoderExpected -Source $text[$side.DecoderKey]

    if ($payloadFields.Count -eq 0) {
        $findings += "S2464: could not parse any fields from $($side.Name) WearSettingsPayload."
        continue
    }
    if ($decoderExpected.Count -eq 0) {
        $findings += "S2464: could not parse EXPECTED map from $($side.Name) WearSettingsPayloadDecoder."
        continue
    }

    # 11a. Every field in WearSettingsPayload must have a matching EXPECTED entry with correct JsonKind
    foreach ($fName in $payloadFields.Keys) {
        if (-not $decoderExpected.Contains($fName)) {
            $findings += "S2464: '$fName' is declared in $($side.Name) WearSettingsPayload but missing from WearSettingsPayloadDecoder.EXPECTED table."
        } else {
            $expKind = Get-ExpectedJsonKind -KotlinType $payloadFields[$fName]
            $actKind = $decoderExpected[$fName]
            if ($expKind -eq 'UNKNOWN') {
                $findings += "S2464: '$fName' in $($side.Name) WearSettingsPayload has unsupported Kotlin type '$($payloadFields[$fName])'."
            } elseif ($expKind -ne $actKind) {
                $findings += "S2464: '$fName' is declared as '$($payloadFields[$fName])' in $($side.Name) WearSettingsPayload (expected JsonKind.$expKind) but WearSettingsPayloadDecoder.EXPECTED declares JsonKind.$actKind."
            }
        }
    }

    # 11b. Every entry in EXPECTED must correspond to a declared WearSettingsPayload field
    foreach ($expName in $decoderExpected.Keys) {
        if (-not $payloadFields.Contains($expName)) {
            $findings += "S2464: '$expName' is in $($side.Name) WearSettingsPayloadDecoder.EXPECTED but has no matching field in WearSettingsPayload."
        }
    }
}

# 11c. Phone and watch EXPECTED tables must be identical in keys, order, and JsonKind
$phoneExpected = Read-DecoderExpected -Source $text.PhoneDecoder
$watchExpected = Read-DecoderExpected -Source $text.WatchDecoder
if (@($phoneExpected.Keys).Count -gt 0 -and @($watchExpected.Keys).Count -gt 0) {
    if ((@($phoneExpected.Keys) -join '|') -ne (@($watchExpected.Keys) -join '|')) {
        $findings += "S2464: WearSettingsPayloadDecoder.EXPECTED field sequence differs between phone [$(@($phoneExpected.Keys) -join ', ')] and watch [$(@($watchExpected.Keys) -join ', ')]."
    } else {
        foreach ($k in $phoneExpected.Keys) {
            if ($phoneExpected[$k] -ne $watchExpected[$k]) {
                $findings += "S2464: WearSettingsPayloadDecoder.EXPECTED for '$k' differs in JsonKind: phone JsonKind.$($phoneExpected[$k]) vs watch JsonKind.$($watchExpected[$k])."
            }
        }
    }
}

# 12. S2461: the sync time may only be written where a full exchange completed. Moving this call to the
#     button press, or to an unrelated acknowledgement, makes the caption confidently wrong rather than
#     merely stale - a resources ack was doing exactly that until S2461 removed it.
$syncWriteAllowed = @('WearSettingsMirrorStore.kt', 'MergeWearSettingsReportUseCase.kt')
$syncRoots = @('app_v2/src/main', 'app_v2/src/wearGms')
foreach ($rel in $syncRoots) {
    $rootPath = Join-Path $root $rel
    if (-not (Test-FmsFileDoPath -LiteralPath $rootPath)) {
        Write-Error "assert-wear-settings-parity: COULD NOT VERIFY - missing source root $rel" -ErrorAction Continue
        exit 2
    }
    foreach ($file in Get-FmsFileDoChildItem -LiteralPath $rootPath -Recurse -File -Filter '*.kt') {
        if ($file.Name -in $syncWriteAllowed) { continue }
        if ((Get-FmsFileDoContent -LiteralPath $file.FullName -Raw) -match 'markSynced\s*\(') {
            $findings += "S2461: $($file.Name) calls markSynced - only MergeWearSettingsReportUseCase may write the sync time, because only a merged report proves a full exchange completed."
        }
    }
}

# 13. S2620: the enum vocabularies that cross the wire as strings agree member-for-member, and every
#     enum-valued field is declared as a pair. Only the field's VALUE is checked here - S2464 above
#     checks the field NAMES. A constant on one side only is lost either way: sent from the phone it
#     collapses to the watch's default in fromNameOrDefault, and reported from the watch it matches no
#     option in the companion picker, so the owner is shown a selection nobody made. fromNameOrDefault
#     is a safety net for two independently updated INSTALLS, never a licence for two declarations in
#     one checkout to differ - they are compiled from one tree at one commit.
$declaredEnumFields = @{}
foreach ($pair in $mirroredEnums) {
    $watchSet = if ($pair.WatchKind -eq 'enum') {
        Read-EnumMembers -Source $text[$pair.WatchKey] -TypeName $pair.WatchType
    } else {
        Read-ConstValues -Source $text[$pair.WatchKey] -Prefix $pair.WatchPrefix
    }
    $phoneSet = switch ($pair.PhoneKind) {
        'enum'  { Read-EnumMembers -Source $text[$pair.PhoneKey] -TypeName $pair.PhoneType }
        default { Read-ConstValues -Source $text[$pair.PhoneKey] -Prefix $pair.PhonePrefix }
    }
    foreach ($f in $pair.Fields) { $declaredEnumFields[$f] = $pair }

    # A side that parses to nothing means the parser lost its grip on a file it was pointed at, which
    # is "did not look" and not "they agree" - the distinction this script's exit 2 exists to keep.
    if (@($watchSet).Count -eq 0 -or @($phoneSet).Count -eq 0) {
        Write-Error ("assert-wear-settings-parity: COULD NOT VERIFY - mirrored pair '$($pair.Name)' parsed to " +
            "$(@($watchSet).Count) watch member(s) and $(@($phoneSet).Count) phone member(s).") -ErrorAction Continue
        exit 2
    }

    # 13b: compared as SETS. Declaration order already differs on a green tree - WearBackgroundMode
    # lists NONE first and the phone's const block lists it last - and on-screen order is S2169's
    # subject, checked above against the menu map.
    foreach ($missing in (@($watchSet) | Where-Object { $_ -notin @($phoneSet) })) {
        $findings += "S2620: '$($pair.Name)' declares '$missing' on the watch and the phone mirror does not - the watch can report a value the phone has no option for."
    }
    foreach ($missing in (@($phoneSet) | Where-Object { $_ -notin @($watchSet) })) {
        $findings += "S2620: '$($pair.Name)' declares '$missing' on the phone and the watch does not - the phone can send a value fromNameOrDefault silently collapses to the default."
    }
}

# 13c: the table cannot go stale in silence. Every field the watch resolves through fromNameOrDefault
# must be declared above, and its call-site type must be the one the row names - otherwise a row can
# point at the wrong enum and pass while checking nothing.
$appliedEnumFields = Read-AppliedEnumFields -Source $text.WatchApply
if ($appliedEnumFields.Count -eq 0) {
    Write-Error ('assert-wear-settings-parity: COULD NOT VERIFY - no enum-resolved apply() call site ' +
        'parsed out of ApplyWearSettingsUseCase.') -ErrorAction Continue
    exit 2
}
foreach ($field in $appliedEnumFields.Keys) {
    if (-not $declaredEnumFields.ContainsKey($field)) {
        $findings += "S2620: ApplyWearSettingsUseCase resolves '$field' through $($appliedEnumFields[$field]).fromNameOrDefault, which is in no `$mirroredEnums row - declare its mirrored pair so the two vocabularies are compared."
        continue
    }
    $declaredType = $declaredEnumFields[$field].WatchType
    if ($declaredType -and $appliedEnumFields[$field] -ne $declaredType) {
        $findings += "S2620: '$field' is resolved by $($appliedEnumFields[$field]).fromNameOrDefault but `$mirroredEnums declares its watch side as '$declaredType' - the row is checking a different vocabulary from the one that runs."
    }
}

if ($findings.Count -eq 0) {
    if (-not $Quiet) {
        Write-Host "assert-wear-settings-parity: PASS - $($phoneEntries.Count) watch setting(s), $($mirroredEnums.Count) mirrored enum vocabular(ies), every consumer and both row orders in step."
    }
    exit 0
}

# S2824: a divergence between files this change never opened belongs to the session that is writing
# it, not to the one closing here. $paths is the whole input set, so "no declared input in the
# changed set" is decidable without attributing each finding to a file.
if (-not (Test-FixedInputsChargeable -ChangedFiles $ChangedFiles -InputPaths @($paths.Values))) {
    Write-NotChargedVerdict -GateName 'assert-wear-settings-parity' -Findings $findings
    Write-Host 'assert-wear-settings-parity: PASS WITH ADVISORIES (see the findings above)'
    exit 3
}

Write-Error ("assert-wear-settings-parity: FAIL - " + $findings.Count + " divergence(s):`n" +
    (($findings | Sort-Object -Unique) -join "`n")) -ErrorAction Continue
if ($Gate) { exit 1 }
exit 0
