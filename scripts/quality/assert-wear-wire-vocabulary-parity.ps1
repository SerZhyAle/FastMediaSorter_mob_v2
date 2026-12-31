<#
.SYNOPSIS
    S2642: a phone/watch wire vocabulary outside the settings channel diverged, or a new mirrored one
    was added without being declared here.

.DESCRIPTION
    Eight vocabularies cross the Wear Data Layer as TEXT outside the settings channel, and each exists
    as two hand-written declarations in two separately compiled modules that share no artifact. The
    two are joined by nothing but matching characters: renaming or adding on one side compiles both
    modules and surfaces as an event the far side does not recognise, a transfer outcome nobody reads,
    or a player command that stops arriving - with no build error and no message to the owner.

    The settings channel has had this check since S2620 (assert-wear-settings-parity.ps1, check 13).
    This gate is its sibling for everything else. It is a separate file rather than four more rows in
    that one because that script is thirteen checks about the settings REGISTRY - its path table names
    settings files, its synopsis promises settings, and its exit-2 text enumerates the registry, the
    payload, the watch preferences, the doc catalog and the settings screen. Rows naming
    WearDataLayerPaths and WearFileTransfer would make every one of those sentences false. The parsers
    are shared instead, which is where the duplication actually mattered (S1621).

    Two halves:

    1. COMPARISON. Each declared row is compared as a SET - declaration order is never checked,
       because the EVENT_* constants are genuinely written in a different order on the two sides and
       that is not a defect. Constant families compare their name -> value MAP rather than their value
       set: swapping two constants' values leaves the set identical while inverting the wire.

    2. DISCOVERY. Every enum declared in BOTH modules' wire model trees must appear in the table
       below. This is what makes a new vocabulary impossible to add silently - the half that outlives
       the eight rows, since the rows only cover what existed when they were written.

    Discovery keys on a name declared in both modules, so a vocabulary whose two sides are NOT
    same-named is invisible to it and can only be covered by a row. S2641 added the first such row:
    the phone's ResourceType.WATCH_TRANSFERABLE subset against the watch's parseType branch list.
    A channel of that shape must be declared here by hand - nothing will discover it.

    A row is Mirrored - the two sides must declare the same vocabulary - or LocalOnly, which asserts
    the OPPOSITE: the name is shared by coincidence and the type must never reach the wire. LocalOnly
    is not an exemption from checking, it is a different check, so the asymmetry stays legal only
    while it stays off the wire.

    A classSerializedNames row may list PhoneOnly members with a PhoneOnlyReason: members only the
    phone writes and the watch's reader never needs. A listed member the phone no longer declares is a
    finding; a list with no reason is exit 2.

.PARAMETER Gate
    Fail with exit 1 on a divergence. Without it a divergence is reported and the script exits 0,
    matching the advisory shape of the sibling gates in assert-fast-gates.ps1.

.PARAMETER Quiet
    Suppress the per-row listing; the verdict line and any finding still print.

.PARAMETER PhoneRoot
.PARAMETER WatchRoot
    Alternate module roots, for the regression suite's fixtures. Default to this repository's own.

.NOTES
    Exit codes:
      0 - parity holds; or a divergence was reported without -Gate.
      1 - a divergence was found and -Gate was passed; or a mirrored enum is declared in both modules
          and named by no row below.
      2 - a declared file could not be read, or a row parsed to zero members on either side, or a
          LocalOnly row carries no reason - so nothing was actually checked. A caller must tell this
          from 1: "found a defect" and "did not look" are different answers, and an empty parse
          reported as PASS is precisely the silent success this gate exists to prevent.
      3 - S2828: a divergence was found, but no file this gate reads is in -ChangedFiles, so it is
          not attributable to this run. The findings are printed. Distinct from 1 because the caller
          cannot fix it and from 0 because something IS wrong in the tree.

.PARAMETER ChangedFiles
    S2828: repo-relative paths of the files the caller changed, comma-joined. Supplying it lets the
    gate decline to charge a divergence between two files this change never opened - the same fork
    S2824 gave the sibling gate assert-wear-settings-parity.ps1. Omit it and every divergence stays
    fatal.
#>

[CmdletBinding()]
param(
    [switch]$Gate,
    [switch]$Quiet,
    [string]$PhoneRoot,
    [string]$WatchRoot,
    # S1184/S1340: `pwsh -File` binds only the first element of a [string[]] and rejects the rest as
    # positional args, so callers comma-join and Expand-ChangedFiles splits it back.
    [string[]]$ChangedFiles
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

. (Join-Path $PSScriptRoot 'lib/wear-vocabulary-parsers.ps1')
# S2828: the chargeability test, shared with the other fixed-input gates.
. (Join-Path $PSScriptRoot 'lib/fixed-input-scope.ps1')

$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
if (-not $PhoneRoot) { $PhoneRoot = Join-Path $root 'app_v2/src/main/java/com/sza/fastmediasorter' }
if (-not $WatchRoot) { $WatchRoot = Join-Path $root 'wear/src/main/java/com/sza/fastmediasorter/wear' }

$problems = @()
$unreadable = @()

$vocabularies = @(
    @{ Name = 'WearDataLayerPaths route constants'; Kind = 'Mirrored'; Compare = 'constMapByValuePrefix'
       PhoneFile = 'service/WearDataLayerPaths.kt'; WatchFile = 'data/wear/WearDataLayerPaths.kt'
       ValuePrefix = '/fms/' },

    @{ Name = 'EVENT_* (WearEventEnvelope.eventType)'; Kind = 'Mirrored'; Compare = 'constMap'
       PhoneFile = 'service/WearDataLayerPaths.kt'; WatchFile = 'data/wear/WearDataLayerPaths.kt'
       Prefix = 'EVENT_' },

    @{ Name = 'WearStreamTransferAck.OUTCOME_*'; Kind = 'Mirrored'; Compare = 'companionConstMap'
       PhoneFile = 'domain/model/WearStreamTransferPayload.kt'; WatchFile = 'domain/model/WearStreamTransferPayload.kt'
       Class = 'WearStreamTransferAck'; Prefix = 'OUTCOME_' },

    @{ Name = 'WearFileTransferAck.OUTCOME_*'; Kind = 'Mirrored'; Compare = 'companionConstMap'
       PhoneFile = 'domain/model/WearFileTransfer.kt'; WatchFile = 'domain/model/WearFileTransferMetadata.kt'
       Class = 'WearFileTransferAck'; Prefix = 'OUTCOME_' },

    @{ Name = 'WearFileReceiveAck.OUTCOME_*'; Kind = 'Mirrored'; Compare = 'companionConstMap'
       PhoneFile = 'domain/model/WearFileTransfer.kt'; WatchFile = 'domain/model/WearFileTransferMetadata.kt'
       Class = 'WearFileReceiveAck'; Prefix = 'OUTCOME_' },

    @{ Name = 'WearPlaybackCommand'; Kind = 'Mirrored'; Compare = 'serializedVsPlain'
       PhoneFile = 'domain/model/WearPlaybackCommand.kt'; WatchFile = 'domain/model/WearPlaybackCommand.kt'
       Type = 'WearPlaybackCommand' },

    @{ Name = 'WearOpenOnPhoneOutcome'; Kind = 'Mirrored'; Compare = 'enum'
       PhoneFile = 'domain/model/WearOpenOnPhonePayload.kt'; WatchFile = 'domain/model/WearOpenOnPhonePayload.kt'
       Type = 'WearOpenOnPhoneOutcome' },

    @{ Name = 'WearCastOrigin'; Kind = 'Mirrored'; Compare = 'enum'
       PhoneFile = 'domain/model/WearCastPayload.kt'; WatchFile = 'domain/model/WearCastPayload.kt'
       Type = 'WearCastOrigin' },

    @{ Name = 'WearCastMediaType'; Kind = 'Mirrored'; Compare = 'enum'
       PhoneFile = 'domain/model/WearCastPayload.kt'; WatchFile = 'domain/model/WearCastPayload.kt'
       Type = 'WearCastMediaType' },

    @{ Name = 'WearCastOutcome'; Kind = 'Mirrored'; Compare = 'enum'
       PhoneFile = 'domain/model/WearCastPayload.kt'; WatchFile = 'domain/model/WearCastPayload.kt'
       Type = 'WearCastOutcome' },

    @{ Name = 'WearPhoneResourceRequestKind'; Kind = 'Mirrored'; Compare = 'serializedVsPlain'
       PhoneFile = 'domain/model/WearPhoneResourcePayload.kt'; WatchFile = 'domain/model/WearPhoneResourcePayload.kt'
       Type = 'WearPhoneResourceRequestKind' },

    @{ Name = 'WearPhoneResourceResponseStatus'; Kind = 'Mirrored'; Compare = 'serializedVsPlain'
       PhoneFile = 'domain/model/WearPhoneResourcePayload.kt'; WatchFile = 'domain/model/WearPhoneResourcePayload.kt'
       Type = 'WearPhoneResourceResponseStatus' },

    # S3359: the delete round trip's answer. It travels as the one field of the ack the phone publishes,
    # and only DELETED lets the watch report a move - a member the watch does not recognise deserialises
    # to null and would be read as "not confirmed", which is safe but silently withholds a move that did
    # happen. Same pairing as the two rows above: the phone pins its names, the watch relies on them.
    @{ Name = 'WearPhoneResourceDeleteOutcome'; Kind = 'Mirrored'; Compare = 'serializedVsPlain'
       PhoneFile = 'domain/model/WearPhoneResourcePayload.kt'; WatchFile = 'domain/model/WearPhoneResourcePayload.kt'
       Type = 'WearPhoneResourceDeleteOutcome' },

    # What the watch did with a question about its own files. The phone reads an unknown member as a
    # failure, so a value added on the watch alone would hide its reason behind a general text.
    @{ Name = 'WearWatchFilesStatus'; Kind = 'Mirrored'; Compare = 'enum'
       PhoneFile = 'domain/model/WearWatchFilesPayload.kt'; WatchFile = 'domain/model/WearWatchFilesPayload.kt'
       Type = 'WearWatchFilesStatus' },

    # S2641: the one row whose two sides are not same-named, and the reason the DISCOVERY half below
    # cannot be the only guard. The phone puts ResourceType.name into a source payload after filtering
    # by the WATCH_TRANSFERABLE subset; the watch resolves it by explicit branch in parseType and drops
    # an unlisted name as a skipped record. Neither declaration is an enum the other module declares,
    # so widening one alone compiles both modules and loses the source at import with no message.
    @{ Name = 'ResourceType.WATCH_TRANSFERABLE / ImportNetworkSourcesUseCase.parseType'
       Kind = 'Mirrored'; Compare = 'namedSetVsWhenLiterals'
       PhoneFile = 'domain/model/Models.kt'; WatchFile = 'domain/usecase/ImportNetworkSourcesUseCase.kt'
       PhoneSet = 'WATCH_TRANSFERABLE'; WatchFunction = 'parseType' },

    # S3160: the browse chip vocabulary, the one string field of this channel that was outside the gate
    # (S2861 section 15.5). Like the S2641 row above it, the two sides are not same-named - the phone
    # calls its members FILTER_*, the watch TOKEN_* - so the discovery half below cannot see it, and
    # neither side is an enum it could see anyway. Compared by VALUE, which is what crosses the wire.
    # Until this row the phone answered an unrecognised token with an unnarrowed page and no log line,
    # so a divergence here was invisible on both sides at once.
    @{ Name = 'WearPhoneResourceRequest.mediaType browse vocabulary'
       Kind = 'Mirrored'; Compare = 'namedSetValues'
       PhoneFile = 'domain/usecase/ListPhoneResourcePageUseCase.kt'
       WatchFile = 'domain/browse/BrowseCategoryCatalog.kt'
       PhoneSet = 'KNOWN_MEDIA_TYPE_FILTERS'; WatchSet = 'PHONE_FILTER_TOKENS' },

    # S3161: the favourite delta's sourceId vocabulary. The phone had no copy at all until this
    # ticket - it applied every delta item by its path and never read the id - so a watch-local
    # MediaStore address reached the phone's favorites table, where it resolved to nothing or to an
    # unrelated file with the same numeric id. The fix rests entirely on both modules spelling
    # 'local' and 'voice_note' the same way, which nothing but matching characters guarantees.
    @{ Name = 'WearFavoriteDeltaItem.sourceId vocabulary'; Kind = 'Mirrored'; Compare = 'constMap'
       PhoneFile = 'domain/model/WearFavoritesPayload.kt'; WatchFile = 'domain/model/WearFavoriteRecord.kt'
       Prefix = 'SOURCE_ID_' },

    @{ Name = 'WearFileReceiveOutcome'; Kind = 'LocalOnly'; Type = 'WearFileReceiveOutcome'
       PhoneFile = 'domain/model/WearFileTransfer.kt'; WatchFile = 'domain/model/WearFileTransferMetadata.kt'
       Reason = 'Each side describes what IT did with an incoming file and never sends the value. The watch translates it into the WearFileTransferAck.OUTCOME_* vocabulary in WearTransferOutcomeCoordinator before answering; the phone consumes it locally in ReceiveWatchFileUseCase. The wire vocabulary of this channel is WearFileReceiveAck.OUTCOME_*, checked as Mirrored above. The differing member sets (phone 5, watch 3) are therefore two local models, not one drifted pair - WearFileReceiveResult beside it differs in field composition for the same reason.' },

    @{ Name = 'WearSettingOwnership'; Kind = 'LocalOnly'; Type = 'WearSettingOwnership'
       PhoneFile = 'domain/model/WearSettingsRegistry.kt'; WatchFile = 'domain/model/WearSettingsRegistry.kt'
       Reason = 'Registry metadata, not payload: it is a field of WearSettingScope declaring which side may edit a setting, read at compile time by the settings tooling and never written into a WearSettingsPayload. The registry pair it belongs to is the subject of S2620 checks 1-10, which this ticket lists as a non-goal.' },

    @{ Name = 'WearSettingsFieldIssue'; Kind = 'LocalOnly'; Type = 'WearSettingsFieldIssue'
       PhoneFile = 'domain/model/WearSettingsDecodeResult.kt'; WatchFile = 'domain/model/WearSettingsDecodeResult.kt'
       Reason = 'Decode diagnostics: a side produces it while parsing a payload that ARRIVED and consumes it locally - the watch-side SettingsPushResponder filters on WRONG_TYPE to decide what to log. It is never placed into an outgoing payload in either direction, so the two copies describe each side reading, not the two sides agreeing.' },

    # S3056: broadcast descriptor barcode prefix and schema DTO field parity
    @{ Name = 'BroadcastDescriptor COMPRESSED_PREFIX'; Kind = 'Mirrored'; Compare = 'constMap'
       PhoneFile = 'data/broadcast/BroadcastDescriptorParser.kt'; WatchFile = 'data/broadcast/BroadcastDescriptorSerializer.kt'
       Prefix = 'COMPRESSED_PREFIX' },

    @{ Name = 'BroadcastDescriptorDto @SerializedName fields'; Kind = 'Mirrored'; Compare = 'classSerializedNames'
       PhoneFile = 'data/broadcast/BroadcastDescriptorDto.kt'; WatchFile = 'data/broadcast/BroadcastDescriptorDto.kt'
       Class = 'BroadcastDescriptorDto'
       PhoneOnly = @('auth', 'credentials', 'pending')
       PhoneOnlyReason = 'The watch copy is write side only and the watch never announces a protected broadcast; a descriptor handed to the watch with auth travels as a JsonObject on stream_broadcast_pass and its pass is a separate WearBroadcastPass (S4261), so the watch DTO never reads either member. pending marks a broadcast that has not started yet: the watch announces only its own live broadcast and never produces a pending descriptor, and LIVE-BROADCAST item S makes that legal - a producer at 1.3 hands out none and a consumer that does not know the member reads an ordinary RELAY or TUNNEL descriptor.' },

    @{ Name = 'BroadcastEndpointDto @SerializedName fields'; Kind = 'Mirrored'; Compare = 'classSerializedNames'
       PhoneFile = 'data/broadcast/BroadcastEndpointDto.kt'; WatchFile = 'data/broadcast/BroadcastEndpointDto.kt'
       Class = 'BroadcastEndpointDto' }
)

function Read-SideOrNull {
    param([string]$Base, [string]$Relative, [string]$Label, [string]$Family)

    $relNormalized = $Relative -replace '[/\\]', [System.IO.Path]::DirectorySeparatorChar
    $path = Join-Path $Base $relNormalized
    if (-not (Test-FmsFileDoPath -LiteralPath $path)) {
        $script:unreadable += "$Family - $Label side missing: $Relative"
        return $null
    }
    return Get-FmsFileDoContent -LiteralPath $path -Raw
}

function Format-VocabularyMap {
    param($Map)
    return @($Map.GetEnumerator() | Sort-Object Key | ForEach-Object { "$($_.Key)=$($_.Value)" })
}

function Test-LocalOnlyStaysOffTheWire {
    param([string]$Source, [string]$Label, [hashtable]$Row)

    $found = @()

    $list = Get-KotlinEnumMemberList -Source $Source -TypeName $Row.Type
    if ($null -ne $list -and $list -match '@SerializedName') {
        $found += "$($Row.Name) [$Label] carries @SerializedName on a member - it is on the wire now, so the LocalOnly row no longer describes it. Make it Mirrored, or stop serializing it."
    }

    foreach ($m in [regex]::Matches($Source, '(?s)data\s+class\s+(?<cls>\w+)\s*\((?<body>.*?)\n\)')) {
        $body = $m.Groups['body'].Value
        if ($body -match '@SerializedName' -and $body -match ":\s*$([regex]::Escape($Row.Type))\b") {
            $found += "$($Row.Name) [$Label] is the type of a field in the serialized class $($m.Groups['cls'].Value) - it reaches the wire, so the LocalOnly row no longer describes it."
        }
    }

    return $found
}

foreach ($v in $vocabularies) {
    $phone = Read-SideOrNull -Base $PhoneRoot -Relative $v.PhoneFile -Label 'phone' -Family $v.Name
    $watch = Read-SideOrNull -Base $WatchRoot -Relative $v.WatchFile -Label 'watch' -Family $v.Name
    if ($null -eq $phone -or $null -eq $watch) { continue }

    if ($v.Kind -eq 'LocalOnly') {
        if ([string]::IsNullOrWhiteSpace($v.Reason)) {
            $unreadable += "$($v.Name) - LocalOnly row carries no Reason. A row exempting a type without saying why is a hole, not a decision."
            continue
        }
        $problems += Test-LocalOnlyStaysOffTheWire -Source $phone -Label 'phone' -Row $v
        $problems += Test-LocalOnlyStaysOffTheWire -Source $watch -Label 'watch' -Row $v
        continue
    }

    $phoneMap = [ordered]@{}
    $watchMap = [ordered]@{}
    switch ($v.Compare) {
        'constMap' {
            $phoneMap = Get-KotlinConstMap -Source $phone -Prefix $v.Prefix
            $watchMap = Get-KotlinConstMap -Source $watch -Prefix $v.Prefix
        }
        'constMapByValuePrefix' {
            $phoneMap = Get-KotlinConstMapByValuePrefix -Source $phone -ValuePrefix $v.ValuePrefix
            $watchMap = Get-KotlinConstMapByValuePrefix -Source $watch -ValuePrefix $v.ValuePrefix
        }
        'companionConstMap' {
            $phoneMap = Get-KotlinCompanionConstMap -Source $phone -ClassName $v.Class -Prefix $v.Prefix
            $watchMap = Get-KotlinCompanionConstMap -Source $watch -ClassName $v.Class -Prefix $v.Prefix
        }
        'enum' {
            Get-KotlinEnumMember -Source $phone -TypeName $v.Type | ForEach-Object { $phoneMap[$_] = $_ }
            Get-KotlinEnumMember -Source $watch -TypeName $v.Type | ForEach-Object { $watchMap[$_] = $_ }
        }
        'namedSetVsWhenLiterals' {
            # S2641: a subset declaration against a branch list. Compared as a set of names, because
            # neither side has an order the wire can observe.
            Get-KotlinNamedSetMember   -Source $phone -SetName $v.PhoneSet       | ForEach-Object { $phoneMap[$_] = $_ }
            Get-KotlinWhenBranchLiteral -Source $watch -FunctionName $v.WatchFunction | ForEach-Object { $watchMap[$_] = $_ }
        }
        'namedSetValues' {
            # S3160: both sides declare a named set of string constants, under different constant
            # names. Compared as a value SET for the same reason the rows above are - neither side has
            # an order the wire can observe.
            Get-KotlinNamedSetResolvedValue -Source $phone -SetName $v.PhoneSet | ForEach-Object { $phoneMap[$_] = $_ }
            Get-KotlinNamedSetResolvedValue -Source $watch -SetName $v.WatchSet | ForEach-Object { $watchMap[$_] = $_ }
        }
        'serializedVsPlain' {
            # The phone pins its wire names with @SerializedName and the watch relies on the member name
            # against its member list, so this is the only pairing that reflects what travels.
            Get-KotlinEnumSerializedName -Source $phone -TypeName $v.Type | ForEach-Object { $phoneMap[$_] = $_ }
            Get-KotlinEnumMember        -Source $watch -TypeName $v.Type | ForEach-Object { $watchMap[$_] = $_ }
        }
        'classSerializedNames' {
            Get-KotlinClassSerializedName -Source $phone -ClassName $v.Class | ForEach-Object { $phoneMap[$_] = $_ }
            Get-KotlinClassSerializedName -Source $watch -ClassName $v.Class | ForEach-Object { $watchMap[$_] = $_ }
        }
    }

    # A member only the phone ever writes is legal when the row names it with a reason; the watch's
    # reader skips an unknown JSON member, so the asymmetry is one-way by construction.
    if ($v.Contains('PhoneOnly')) {
        if (-not $v.Contains('PhoneOnlyReason') -or [string]::IsNullOrWhiteSpace($v.PhoneOnlyReason)) {
            $unreadable += "$($v.Name) - PhoneOnly members carry no PhoneOnlyReason."
            continue
        }
        foreach ($member in $v.PhoneOnly) {
            if (-not $phoneMap.Contains($member)) {
                $problems += "$($v.Name) - PhoneOnly member '$member' is not declared on the phone side; drop it from the row."
            }
            $phoneMap.Remove($member)
        }
    }

    if ($phoneMap.Count -eq 0) { $unreadable += "$($v.Name) - phone side parsed to zero members."; continue }
    if ($watchMap.Count -eq 0) { $unreadable += "$($v.Name) - watch side parsed to zero members."; continue }

    $phoneFmt = Format-VocabularyMap $phoneMap
    $watchFmt = Format-VocabularyMap $watchMap
    if (($phoneFmt -join ';') -ne ($watchFmt -join ';')) {
        $onlyPhone = @($phoneFmt | Where-Object { $_ -notin $watchFmt })
        $onlyWatch = @($watchFmt | Where-Object { $_ -notin $phoneFmt })
        $msg = "$($v.Name) diverges."
        if ($onlyPhone) { $msg += " Phone only: $($onlyPhone -join ', ')." }
        if ($onlyWatch) { $msg += " Watch only: $($onlyWatch -join ', ')." }
        $problems += $msg
    }
}

# Discovery. Keyed on the fact of a mirrored declaration rather than on a call shape: the eight
# families are received in as many different ways - valueOf, Gson's own adapter, a string branch -
# so there is no single call site to read, the way the settings channel's apply(..) form allowed.
function Get-DeclaredEnumName {
    param([string]$Dir)

    $names = @()
    if (-not (Test-FmsFileDoPath $Dir)) { return $names }
    foreach ($file in Get-FmsFileDoChildItem -Path $Dir -Filter 'Wear*.kt' -File) {
        $src = Get-FmsFileDoContent $file.FullName -Raw
        foreach ($m in [regex]::Matches($src, '(?m)^\s*enum\s+class\s+(?<n>\w+)')) {
            $names += $m.Groups['n'].Value
        }
    }
    return @($names | Sort-Object -Unique)
}

$phoneEnums = Get-DeclaredEnumName -Dir (Join-Path $PhoneRoot 'domain/model')
$watchEnums = Get-DeclaredEnumName -Dir (Join-Path $WatchRoot 'domain/model')
$mirroredNames = @($phoneEnums | Where-Object { $_ -in $watchEnums })

$declaredTypes = @($vocabularies | Where-Object { $_.ContainsKey('Type') } | ForEach-Object { $_.Type })
foreach ($name in $mirroredNames) {
    if ($name -notin $declaredTypes) {
        $problems += "$name is declared as an enum in BOTH modules but no row in this gate names it. Add a row - Mirrored if its names cross the wire, LocalOnly with a Reason if they do not. Silencing the check is not one of the two."
    }
}

$mirroredCount = @($vocabularies | Where-Object { $_.Kind -eq 'Mirrored' }).Count
$localCount    = @($vocabularies | Where-Object { $_.Kind -eq 'LocalOnly' }).Count

if (-not $Quiet) {
    foreach ($v in $vocabularies) { Write-Host "  [$($v.Kind)] $($v.Name)" }
}

if ($unreadable.Count -gt 0) {
    foreach ($u in $unreadable) { Write-Error "assert-wear-wire-vocabulary-parity: could not read - $u" -ErrorAction Continue }
    Write-Host 'assert-wear-wire-vocabulary-parity: COULD NOT VERIFY (a vocabulary side could not be read)'
    exit 2
}

if ($problems.Count -gt 0) {
    # S2828: the input set is both halves of what this gate actually read - the sixteen declared
    # sides of the eight rows, and the Wear*.kt files the discovery half globbed. A divergence
    # between two of them that this change never opened belongs to the session writing it.
    $declaredInputs = @($vocabularies | ForEach-Object {
            (Join-Path $PhoneRoot $_.PhoneFile), (Join-Path $WatchRoot $_.WatchFile)
        }) + @(
        (Join-Path $PhoneRoot 'domain/model'), (Join-Path $WatchRoot 'domain/model') |
            Where-Object { Test-FmsFileDoPath $_ } |
            ForEach-Object { (Get-FmsFileDoChildItem -Path $_ -Filter 'Wear*.kt' -File).FullName }
    )
    if (-not (Test-FixedInputsChargeable -ChangedFiles $ChangedFiles -InputPaths $declaredInputs)) {
        Write-NotChargedVerdict -GateName 'assert-wear-wire-vocabulary-parity' -Findings @($problems)
        Write-Host "assert-wear-wire-vocabulary-parity: PASS WITH ADVISORIES ($(@($problems).Count) divergence(s) not charged to this run)"
        exit 3
    }
    foreach ($p in $problems) { Write-Error "assert-wear-wire-vocabulary-parity: $p" -ErrorAction Continue }
    if ($Gate) { Write-Host "assert-wear-wire-vocabulary-parity: FAIL ($(@($problems).Count) divergence(s))"; exit 1 }
    Write-Host "assert-wear-wire-vocabulary-parity: PASS (report mode, -Gate not set; $(@($problems).Count) divergence(s) listed above)"
    exit 0
}

Write-Host "assert-wear-wire-vocabulary-parity: PASS - $mirroredCount mirrored vocabular(ies), $localCount local-only, $($mirroredNames.Count) mirrored enum name(s) discovered and all declared."
exit 0
