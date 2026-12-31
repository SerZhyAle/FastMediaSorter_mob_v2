#requires -Version 7.0
<#
.SYNOPSIS
    Assert docs/SECURITY_POSTURE.md still describes what the app declares and links (S3380).

.DESCRIPTION
    The promise the product makes lives in three public forms - the privacy page, the in-app
    perm_rationale_* strings and the store-form sources - and all three render from one inventory,
    docs/SECURITY_POSTURE.md. This gate is the mechanism that makes a divergence between the
    inventory and the code a state somebody sees, instead of a store rejection months later
    (canon rules/SECURITY_AND_PRIVACY.md section 7, contract source ticket S3380).

    Seven checks, all of them derivable and none of them a judgement:

      permission-coverage   every <uses-permission> / <uses-permission-sdk-23> declared in any
                            AndroidManifest.xml of app_v2 or wear has a row in the inventory, and
                            every row names a permission some manifest declares. A declaration
                            carrying tools:node="remove" is a removal, not a declaration, and is
                            ignored on both sides.
      rationale-keys        every perm_rationale_* key a row names resolves to a <string> in
                            app_v2/src/main/res/values/strings.xml, and every wear_onboarding_*_reason
                            key in wear/src/main/res/values/strings.xml (S5081); a row whose last cell
                            ("Shown at request") starts with "yes" names at least one key (S4006).
                            A row with no key is legal only where the user is never asked, so a
                            platform runtime permission (the list in the script, and every
                            android.permission.health.*) whose last cell is not "yes" fails (S5081).
      telemetry-claim       no analytics, crash-reporting or advertising artifact appears in
                            gradle/libs.versions.toml or either module's build.gradle.kts while
                            the document claims none. The "no telemetry" claim is proven by what is
                            linked in, never by the page saying so (canon INVARIANTS 14).
      contacts-declaration  applies only while READ_CONTACTS is declared (S4030). Requires
                            store_assets/PLAY_CONTACTS_DECLARATION.md and, in docs/PLAY_PUBLISHING_STATE.md,
                            the contacts marker block (the HTML comment named by $contactsMarker below)
                            with a "**State:**" line holding one of: not filed, filed, approved, rejected,
                            extension requested. State "rejected" is refused while gradle.properties does
                            not set fms.readContacts=off (an absent property counts as on), because the next
                            release would ship a permission Google Play refused. The last PASS line shows the
                            state and its date; the Play verdict itself is read and recorded by the owner.
      location-declaration and local-network-declaration require their declaration source and a
                            recorded valid state while the matching permission is declared. A
                            rejected declaration fails until that permission is removed.
      document-shape        the document exists and carries its reconciliation date, so an
                            inventory nobody has looked at in a year says so.

    Release scope by CLAUDE.md Rule 33: the subject is the whole tree's declarations against one
    document, no changed file can be blamed for a divergence, the finding names the permission or
    the key itself, and reconciling costs the same whenever it is done. It therefore runs from
    assert-release-scope-gates.ps1 (step 0.4 of /spec-prerelease), not from post-change.ps1.

.PARAMETER RepoRoot
    Repository root to judge. Defaults to this script's grandparent.

.PARAMETER Quiet
    Print the verdict line only. Used by assert-release-scope-gates.ps1.

.PARAMETER Gate
    Accepted and ignored. assert-release-scope-gates.ps1 passes -Gate to every gate it runs, and a
    [CmdletBinding()] script that does not declare it dies on a binding error before its first line.

Exit codes:
    0  every check passed.
    1  at least one check failed; each finding is printed with its subject.
    2  could not verify - the inventory document or a required input is missing or unreadable.
#>
[CmdletBinding()]
param(
    [string]$RepoRoot,
    [switch]$Quiet,
    [switch]$Gate
)

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content }

$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

if (-not $RepoRoot) {
    $RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
}

$docPath = Join-Path $RepoRoot 'docs/SECURITY_POSTURE.md'
$stringsPath = Join-Path $RepoRoot 'app_v2/src/main/res/values/strings.xml'

if (-not (Test-FmsFileDoPath -LiteralPath $docPath)) {
    Write-Host "assert-security-posture: COULD NOT VERIFY - docs/SECURITY_POSTURE.md is missing."
    exit 2
}
if (-not (Test-FmsFileDoPath -LiteralPath $stringsPath)) {
    Write-Host "assert-security-posture: COULD NOT VERIFY - app_v2/src/main/res/values/strings.xml is missing."
    exit 2
}

$docText = Get-FmsFileDoContent -LiteralPath $docPath -Raw

# --- declared permissions, from every manifest of both modules ----------------------------------
$manifestRoots = @('app_v2/src', 'wear/src') |
    ForEach-Object { Join-Path $RepoRoot $_ } |
    Where-Object { Test-FmsFileDoPath -LiteralPath $_ }

if (-not $manifestRoots) {
    Write-Host "assert-security-posture: COULD NOT VERIFY - neither app_v2/src nor wear/src is present."
    exit 2
}

$declared = [System.Collections.Generic.HashSet[string]]::new()
foreach ($manifest in Get-FmsFileDoChildItem -Path $manifestRoots -Recurse -Filter 'AndroidManifest.xml' -File) {
    try {
        [xml]$xml = Get-FmsFileDoContent -LiteralPath $manifest.FullName -Raw
    } catch {
        Write-Host "assert-security-posture: COULD NOT VERIFY - $($manifest.FullName) is not parsable XML."
        exit 2
    }
    foreach ($node in $xml.manifest.ChildNodes) {
        if ($node.LocalName -notin @('uses-permission', 'uses-permission-sdk-23')) { continue }
        if ($node.GetAttribute('tools:node') -eq 'remove') { continue }
        $name = $node.GetAttribute('android:name')
        if ($name) { [void]$declared.Add($name) }
    }
}

# --- inventory rows -----------------------------------------------------------------------------
# A row starts with a backticked permission name in its first cell; the rationale keys are the
# backticked perm_rationale_* tokens of the same line.
$rowPattern = '(?m)^\|\s*`([A-Za-z0-9_.]+\.permission\.[A-Za-z0-9_.]+|com\.oculus\.permission\.[A-Za-z0-9_]+)`\s*\|(.*)$'
# The platform's runtime (dangerous) permissions, from the Android permission reference. A row for one
# of them cannot claim the user is never asked: the request shows a system dialog (S5081).
$runtimePermissionNames = @(
    'ACCEPT_HANDOVER', 'ACCESS_BACKGROUND_LOCATION', 'ACCESS_COARSE_LOCATION', 'ACCESS_FINE_LOCATION',
    'ACCESS_LOCAL_NETWORK', 'ACCESS_MEDIA_LOCATION', 'ACTIVITY_RECOGNITION', 'ADD_VOICEMAIL',
    'ANSWER_PHONE_CALLS', 'BLUETOOTH_ADVERTISE', 'BLUETOOTH_CONNECT', 'BLUETOOTH_SCAN', 'BODY_SENSORS',
    'BODY_SENSORS_BACKGROUND', 'CALL_PHONE', 'CAMERA', 'GET_ACCOUNTS', 'NEARBY_WIFI_DEVICES',
    'POST_NOTIFICATIONS', 'PROCESS_OUTGOING_CALLS', 'RANGING', 'READ_CALENDAR', 'READ_CALL_LOG',
    'READ_CONTACTS', 'READ_EXTERNAL_STORAGE', 'READ_MEDIA_AUDIO', 'READ_MEDIA_IMAGES', 'READ_MEDIA_VIDEO',
    'READ_MEDIA_VISUAL_USER_SELECTED', 'READ_PHONE_NUMBERS', 'READ_PHONE_STATE', 'READ_SMS', 'RECEIVE_MMS',
    'RECEIVE_SMS', 'RECEIVE_WAP_PUSH', 'RECORD_AUDIO', 'SEND_SMS', 'USE_SIP', 'UWB_RANGING',
    'WRITE_CALENDAR', 'WRITE_CALL_LOG', 'WRITE_CONTACTS', 'WRITE_EXTERNAL_STORAGE'
)
$runtimePermissions = [System.Collections.Generic.HashSet[string]]::new(
    [string[]]($runtimePermissionNames | ForEach-Object { "android.permission.$_" }))

$inventory = @{}
$askedWithoutKey = New-Object System.Collections.Generic.List[string]
$runtimeClaimedSilent = New-Object System.Collections.Generic.List[string]
foreach ($match in [regex]::Matches($docText, $rowPattern)) {
    $perm = $match.Groups[1].Value
    $keys = [regex]::Matches($match.Groups[2].Value, '`(perm_rationale_[A-Za-z0-9_]+|wear_onboarding_[A-Za-z0-9_]+_reason)`') |
        ForEach-Object { $_.Groups[1].Value }
    $inventory[$perm] = @($keys)
    $cells = $match.Groups[2].Value.TrimEnd().TrimEnd('|').Split('|')
    $shownAtRequest = $cells[-1].Trim() -match '^yes\b'
    if ($shownAtRequest -and @($keys).Count -eq 0) { $askedWithoutKey.Add($perm) }
    $isRuntime = $runtimePermissions.Contains($perm) -or $perm.StartsWith('android.permission.health.')
    if ($isRuntime -and -not $shownAtRequest) { $runtimeClaimedSilent.Add($perm) }
}

if ($inventory.Count -eq 0) {
    Write-Host "assert-security-posture: COULD NOT VERIFY - the permission table of docs/SECURITY_POSTURE.md parsed to zero rows."
    exit 2
}

$findings = New-Object System.Collections.Generic.List[string]

foreach ($perm in ($declared | Sort-Object)) {
    if (-not $inventory.ContainsKey($perm)) {
        $findings.Add("permission-coverage: $perm is declared in a manifest and has no row in docs/SECURITY_POSTURE.md.")
    }
}
foreach ($perm in ($inventory.Keys | Sort-Object)) {
    if (-not $declared.Contains($perm)) {
        $findings.Add("permission-coverage: $perm has a row in docs/SECURITY_POSTURE.md and no manifest declares it.")
    }
}

# --- rationale keys resolve ---------------------------------------------------------------------
$stringsText = Get-FmsFileDoContent -LiteralPath $stringsPath -Raw
$wearStringsRel = 'wear/src/main/res/values/strings.xml'
$wearStringsPath = Join-Path $RepoRoot $wearStringsRel
$wearStringsText = if (Test-FmsFileDoPath -LiteralPath $wearStringsPath) { Get-FmsFileDoContent -LiteralPath $wearStringsPath -Raw } else { '' }
foreach ($perm in ($inventory.Keys | Sort-Object)) {
    foreach ($key in $inventory[$perm]) {
        if ($key.StartsWith('wear_onboarding_')) {
            if ($wearStringsText -notmatch [regex]::Escape("name=`"$key`"")) {
                $findings.Add("rationale-keys: $perm names the string $key, which does not exist in $wearStringsRel.")
            }
        } elseif ($stringsText -notmatch [regex]::Escape("name=`"$key`"")) {
            $findings.Add("rationale-keys: $perm names the string $key, which does not exist in app_v2/src/main/res/values/strings.xml.")
        }
    }
}
foreach ($perm in ($askedWithoutKey | Sort-Object)) {
    $findings.Add("rationale-keys: $perm is shown at request and names no perm_rationale_* or wear_onboarding_*_reason key - the user is asked with no in-app explanation.")
}
foreach ($perm in ($runtimeClaimedSilent | Sort-Object)) {
    $findings.Add("rationale-keys: $perm is a runtime permission and its row says it is not shown at request - the user does see a system dialog; name its rationale key and write 'yes'.")
}

# --- the no-telemetry claim against the dependency set ------------------------------------------
$claimsNoTelemetry = $docText -match 'No analytics, crash-reporting or advertising SDK is linked'
if ($claimsNoTelemetry) {
    $buildInputs = @(
        'gradle/libs.versions.toml',
        'app_v2/build.gradle.kts',
        'wear/build.gradle.kts'
    ) | ForEach-Object { Join-Path $RepoRoot $_ } | Where-Object { Test-FmsFileDoPath -LiteralPath $_ }

    # Each token names a product, not a word that happens to appear in prose: a match is an artifact
    # coordinate or a version alias, which is why the search is over build inputs only.
    $telemetryTokens = @(
        'firebase', 'crashlytics', 'appcenter', 'app-center', 'sentry',
        'adjust', 'appsflyer', 'amplitude', 'mixpanel', 'flurry',
        'play-services-ads', 'admob', 'google-analytics', 'play-services-analytics'
    )
    foreach ($buildInput in $buildInputs) {
        $text = Get-FmsFileDoContent -LiteralPath $buildInput -Raw
        foreach ($token in $telemetryTokens) {
            foreach ($line in ($text -split "`r?`n")) {
                if ($line -match [regex]::Escape($token)) {
                    # A removal of a transitive component is the opposite of consuming it.
                    if ($line -match 'tools:node\s*=\s*"remove"' -or $line.TrimStart().StartsWith('//') -or $line.TrimStart().StartsWith('#')) { continue }
                    $rel = [System.IO.Path]::GetRelativePath($RepoRoot, $buildInput)
                    $findings.Add("telemetry-claim: $rel carries '$token' while docs/SECURITY_POSTURE.md claims no analytics, crash-reporting or advertising SDK is linked.")
                }
            }
        }
    }
}

# --- Contacts Permission declaration (S4030) ----------------------------------------------------
# Applies only while a manifest declares READ_CONTACTS; a build that strips it owes Google Play nothing.
# The Play verdict is read and recorded by the owner - only the record's presence and shape are derivable.
$contactsMarker = '<!-- s4030:transcribed:contacts-declaration -->'
$contactsStates = @('not filed', 'filed', 'approved', 'rejected', 'extension requested')
$contactsSummary = 'not required (permission not declared)'
if ($declared.Contains('android.permission.READ_CONTACTS')) {
    $contactsSummary = 'state=unknown date=-'
    $declarationPath = Join-Path $RepoRoot 'store_assets/PLAY_CONTACTS_DECLARATION.md'
    $statusPath = Join-Path $RepoRoot 'docs/PLAY_PUBLISHING_STATE.md'
    if (-not (Test-FmsFileDoPath -LiteralPath $declarationPath)) {
        $findings.Add("contacts-declaration: READ_CONTACTS is declared and store_assets/PLAY_CONTACTS_DECLARATION.md, the text submitted to Google Play, is missing.")
    }
    if (-not (Test-FmsFileDoPath -LiteralPath $statusPath)) {
        $findings.Add("contacts-declaration: READ_CONTACTS is declared and docs/PLAY_PUBLISHING_STATE.md, where the declaration state is recorded, is missing.")
    } else {
        $statusText = Get-FmsFileDoContent -LiteralPath $statusPath -Raw
        $markerAt = $statusText.IndexOf($contactsMarker, [System.StringComparison]::Ordinal)
        if ($markerAt -lt 0) {
            $findings.Add("contacts-declaration: docs/PLAY_PUBLISHING_STATE.md carries no '$contactsMarker' block, so nobody can tell whether the Contacts Permission declaration was filed.")
        } else {
            $block = $statusText.Substring($markerAt + $contactsMarker.Length)
            $blockEnd = $block.IndexOf('<!--', [System.StringComparison]::Ordinal)
            if ($blockEnd -ge 0) { $block = $block.Substring(0, $blockEnd) }
            $stateMatch = [regex]::Match($block, '(?m)^\*\*State:\*\*[ \t]*(.*?)[ \t]*\r?$')
            $dateMatch = [regex]::Match($block, '(?m)^\*\*Date:\*\*[ \t]*(.*?)[ \t]*\r?$')
            $contactsDate = if ($dateMatch.Success -and $dateMatch.Groups[1].Value) { $dateMatch.Groups[1].Value } else { '-' }
            if (-not $stateMatch.Success) {
                $findings.Add("contacts-declaration: the contacts block of docs/PLAY_PUBLISHING_STATE.md carries no '**State:**' line.")
            } else {
                $contactsState = $stateMatch.Groups[1].Value.ToLowerInvariant()
                $contactsSummary = "state=$contactsState date=$contactsDate"
                if ($contactsState -notin $contactsStates) {
                    $findings.Add("contacts-declaration: state '$($stateMatch.Groups[1].Value)' in docs/PLAY_PUBLISHING_STATE.md is not one of: $($contactsStates -join ', ').")
                } elseif ($contactsState -eq 'rejected') {
                    $propsPath = Join-Path $RepoRoot 'gradle.properties'
                    $switch = 'on'
                    if (Test-FmsFileDoPath -LiteralPath $propsPath) {
                        $switchMatch = [regex]::Match((Get-FmsFileDoContent -LiteralPath $propsPath -Raw), '(?m)^[ \t]*fms\.readContacts[ \t]*=[ \t]*(\S*)')
                        if ($switchMatch.Success) { $switch = $switchMatch.Groups[1].Value.ToLowerInvariant() }
                    }
                    if ($switch -ne 'off') {
                        $findings.Add("contacts-declaration: Google Play rejected the Contacts Permission declaration and fms.readContacts is '$switch' - set fms.readContacts=off in gradle.properties, per store_assets/PLAY_CONTACTS_DECLARATION.md, before the next release.")
                    }
                }
            }
        }
    }
}

# The Play declaration is relevant only while a manifest actually declares its permission.
$declarationChecks = @(
    @{ Name = 'location-declaration'; Permission = 'ACCESS_FINE_LOCATION'; Marker = '<!-- s4501:transcribed:location-declaration -->'; File = 'store_assets/PLAY_PERMISSIONS_DECLARATION.md' }
    @{ Name = 'local-network-declaration'; Permission = 'ACCESS_LOCAL_NETWORK'; Marker = '<!-- s4502:transcribed:local-network-declaration -->'; File = 'store_assets/PLAY_LOCAL_NETWORK_DECLARATION.md' }
)
$declarationSummaries = @{}
foreach ($check in $declarationChecks) {
    $name = $check.Name
    $declarationSummaries[$name] = 'not required (permission not declared)'
    if (-not $declared.Contains("android.permission.$($check.Permission)")) { continue }
    $declarationSummaries[$name] = 'state=unknown date=-'
    if (-not (Test-FmsFileDoPath -LiteralPath (Join-Path $RepoRoot $check.File))) {
        $findings.Add("${name}: $($check.Permission) is declared and $($check.File) is missing.")
    }
    $statusPath = Join-Path $RepoRoot 'docs/PLAY_PUBLISHING_STATE.md'
    if (-not (Test-FmsFileDoPath -LiteralPath $statusPath)) {
        $findings.Add("${name}: docs/PLAY_PUBLISHING_STATE.md is missing.")
        continue
    }
    $statusText = Get-FmsFileDoContent -LiteralPath $statusPath -Raw
    $markerAt = $statusText.IndexOf($check.Marker, [System.StringComparison]::Ordinal)
    if ($markerAt -lt 0) {
        $findings.Add("${name}: docs/PLAY_PUBLISHING_STATE.md carries no '$($check.Marker)' block.")
        continue
    }
    $block = $statusText.Substring($markerAt + $check.Marker.Length)
    $end = [regex]::Match($block, '(?m)^(?:<!--|#{1,6}[ \t])')
    if ($end.Success) { $block = $block.Substring(0, $end.Index) }
    $stateMatch = [regex]::Match($block, '(?m)^\*\*State:\*\*[ \t]*(.*?)[ \t]*\r?$')
    $dateMatch = [regex]::Match($block, '(?m)^\*\*Date:\*\*[ \t]*(.*?)[ \t]*\r?$')
    if (-not $stateMatch.Success) {
        $findings.Add("${name}: the declaration block carries no '**State:**' line.")
        continue
    }
    $state = $stateMatch.Groups[1].Value.ToLowerInvariant()
    $date = if ($dateMatch.Success -and $dateMatch.Groups[1].Value) { $dateMatch.Groups[1].Value } else { '-' }
    $declarationSummaries[$name] = "state=$state date=$date"
    if ($state -notin $contactsStates) {
        $findings.Add("${name}: state '$state' is not one of: $($contactsStates -join ', ').")
    } elseif ($state -eq 'rejected') {
        $findings.Add("${name}: Google Play rejected the declaration while $($check.Permission) remains declared.")
    }
}

# --- document shape -----------------------------------------------------------------------------
if ($docText -notmatch '(?m)^\*\*Last reconciled:\*\*\s*\d{4}-\d{2}-\d{2}\s*$') {
    $findings.Add("document-shape: docs/SECURITY_POSTURE.md carries no '**Last reconciled:** YYYY-MM-DD' line, so nobody can tell how old the inventory is.")
}

if ($findings.Count -gt 0) {
    foreach ($finding in $findings) { Write-Host "  $finding" }
    Write-Host "assert-security-posture: FAIL ($($findings.Count) finding(s)); $($declared.Count) declared permission(s), $($inventory.Count) inventory row(s)."
    exit 1
}

if (-not $Quiet) {
    Write-Host "  permission-coverage: $($declared.Count) declared permission(s), all present in the inventory."
    Write-Host "  rationale-keys: every named rationale string resolves, every row shown at request names one, and no runtime permission claims it is never asked."
    Write-Host "  telemetry-claim: no analytics, crash-reporting or advertising artifact in the build inputs."
    Write-Host "  contacts-declaration: $contactsSummary."
    foreach ($check in $declarationChecks) { Write-Host "  $($check.Name): $($declarationSummaries[$check.Name])." }
}
$declarationSuffix = ($declarationChecks | ForEach-Object { "$($_.Name): $($declarationSummaries[$_.Name])" }) -join '; '
Write-Host "assert-security-posture: PASS ($($inventory.Count) inventory row(s)); contacts-declaration: $contactsSummary; $declarationSuffix."
exit 0
