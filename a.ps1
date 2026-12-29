#!/usr/bin/env pwsh
<#
.SYNOPSIS
    FastMediaSorter project scripts launcher
.DESCRIPTION
    Quick alias launcher for common project scripts
.PARAMETER Command
    Script command to execute:
    r    - Build AAB Release
    vr   - Build VR Release APK
    cc   - Commit without push
    id   - Install Standard Debug APK on device (no launch)
    ind  - Install noLegal Debug APK on device (no launch)
    ivn  - Install noLegal Debug APK on device (no launch)
    dc   - Build Debug Clean
    d    - Fast reusable debug build
    db   - Fast reusable debug build (without zip)
    dav  - Debug build with timestamped app version
    fk   - Fast Kotlin compile check (standard; -Flavor picks another)
    fkn  - Fast Kotlin compile check (noLegal)
    fr   - Fast resources/manifest check (-Flavor applies)
    fc   - Fast code + resources check (-Flavor applies)
           Every flavor is reachable on fk/fr/fc without a dedicated letter:
           -Flavor Standard|NoLegal|Lite|Photos|Legacy|Vr|Xr|Foss, e.g. `.\a.ps1 fc -Flavor Lite`.
           This is how "build every affected variant" is satisfied - each call takes
           BUILD.LOCK, so no direct gradlew invocation is needed.
    fu   - Fast full unit-test suite (app_v2)
    fa   - Fast instrumented-test COMPILE check (app_v2 androidTest; does not run them)
    fam  - RUN the Room migration tests on a connected device (the database-upgrade proof)
           Takes -DeviceId <serial>. With several devices attached it now REFUSES and lists
           them instead of installing on each one, the owner's phone included (S2363).
    fst  - Device self-test: provision + the WHOLE instrumented suite (two passes) + verdict
           Takes -DeviceId <serial> (required). Long - background it. Ends with no app on the device.
    fw   - Fast Kotlin compile check, wear module (standard flavor)
    fwn  - Fast Kotlin compile check, wear module (noLegal flavor)
    fwr  - Fast resources/manifest check, wear module (standard flavor)
    fwrn - Fast resources/manifest check, wear module (noLegal flavor)
    fwu  - Fast unit-test suite, wear module (standard flavor)
    fwun - Fast unit-test suite, wear module (noLegal flavor)
           fk/fkn/fr/fc/fu all check app_v2. A change under wear/ needs fw/fwr/fwu -
           the phone target exits 0 without looking at the watch module at all.
           fw covers only the flavor the module declares first, standard. Since S2486 the
           two wear flavors compile different code, so a change under wear/src/standard or
           wear/src/noLegal needs fwn as well - fw alone passes on a binding declared once.
           The same now holds for resources: S2458 created wear/src/noLegal/AndroidManifest.xml,
           so the flavors merge DIFFERENT manifests and fwr sees only the one with no permission
           in it. A change to a flavor manifest needs fwrn, and its merged output is the only
           place the permission's presence or absence can actually be read.
    flr  - Fast lint-rules detector test suite (:lint-rules:test)
    fl   - Android lint, app_v2 (:app_v2:lintStandardDebug) - runs long, background it
    fll  - Android lint, app_v2 legacy flavor (:app_v2:lintLegacyDebug, NewApi against minSdk 24) - runs long, background it
    flw  - Android lint, wear (:wear:lintStandardDebug) - runs long, background it
    ff   - S4488: THE between-release check. Runs the fast tier (checks of 5 s or less) over the files
           you changed and nothing slower: .\a.ps1 ff -Files "a.kt,b.md". It judges and stops - no dev-log
           row, no catalog sync. The closure with the row is post-change.ps1, fast tier by default in an agent shell.
    fg   - Fast static gates batch (neuroslop+pm+listener+flavor+ticket-log; -IncludeDetekt opt-in).
           Agent shell: the fast-tier members only. -Tier Release (or FMS_TIER=Release) runs the whole batch.    fs   - Script regression suites (bare = full sweep, background it; -ChangedFiles "<paths>", -ListOnly)
    mb   - Run standard macrobenchmark suite
    gbp  - Generate standard baseline profile
    cd   - Clean + Debug + Zip
    cdb  - Clean + Debug (without zip)
    cls  - Clean Gradle caches
    c    - Commit & Push
    ch   - Check Typo/Lint
    s    - Setup Test Media
    bp   - Build and Push All
    ss   - Show unresolved specs (alias: sca-specs)
    bf   - Show last build failure block
    bfd  - Build failure digest (structured JSON + verdict)
    nl   - Build noLegal Release
    nd   - Build noLegal Debug
    wd   - Build Wear OS Debug and distribute APK
    iw   - Build and install noLegal Wear OS Debug APK on a selected watch
    wfr  - Signed release bundle of the watch face for the Play upload
    wfd  - Build and verify watch face debug APK (:watchface), optionally install (-Install [-DeviceId <id>])
    r0   - Portfolio worker for this repository: `pq start -Repo <key>`, so every pass has a ticket
           lease and a row in the portfolio ledger (S4541). Extra options go to pq (`-MaxTickets`,
           `-Until`, `-Drain`, `-Ticket`); `-DryRun` shows what would start. Stop it with `pq stop`.
    r1   - Run the release queue unattended, instance A (one fresh claude process per ticket)
    r2   - Same, instance B - the second parallel stream, staggered so it does not race A
    r3   - Same, instance C - the third parallel stream, staggered further so it does not race A or B
           Order comes from PLAN/RELEASE_QUEUE.md; the model is picked per ticket (Opus where a
           decision is left, Sonnet for Implemented and tier 1-2). Options forward through, e.g.
           `.\a.ps1 r1 -MaxTickets 5 -TimeoutMinutes 45`.
           Each of the three prints its own progress into its console as it goes - status flips,
           closure verdicts, phase posts - read live from the agent chat, plus a still-working line
           every 10 quiet minutes. Watch all of them from a spare window instead:
           `pwsh -NoProfile -File scripts/utils/watch-agent-progress.ps1`.
           Each start cleans stale ticket leases first (same as `ul`), so a ticket a killed
           instance was on - still Draft/Tactical/Partial/whatever it was, never "done" - is
           immediately eligible again instead of reading as held for up to 45 minutes.
    rs   - Stop the runners: each finishes the ticket it is on, then exits.
           `.\a.ps1 rs -Instance b` stops one; `.\a.ps1 rs -Kill` also kills the children.
    rm   - Monitor: running children, claimed tickets, locks, and what each instance finished
           (-Watch to refresh, -Json for the snapshot object).
    rmw  - Monitor page: start the detached writer and open temp/monitor/index.html in the browser;
           refreshes every 3 s from the same snapshot as rm (-Stop, -Status).
           `.\a.ps1 rm -Watch` refreshes until Ctrl+C.
    pv   - Play vitals watch (S2917): read Android vitals from the Reporting API, rewrite the two measured
           blocks and file a Draft on a red band (-Check writes nothing, -NoFile files no ticket).
    chat - Agent chat (S2372): what sibling sessions are doing and what they measured; verb and
           options ride in via $Rest, e.g. `.\a.ps1 chat -Verb Status`, `.\a.ps1 chat -Verb Find -Topic "check:*"`.
    ub   - Unlock build: clear EVERY build domain (Build.Phone + Build.Wear) and its queue when
           the holder is stale or dead. Per domain: ubp (Build.Phone), ubw (Build.Wear).
    uc   - Unlock code: the same across EVERY code domain (Code.Phone + Code.Wear + Code.Scripts).
           Per domain: ucp (Code.Phone), ucw (Code.Wear), ucs (Code.Scripts).
           All REFUSE a lock whose holder is still live and print who holds it; add -Force
           once the holder is confirmed gone - that also drops that domain's whole queue.
    uqb  - Withdraw this session's own place in EVERY build domain queue; locks untouched.
           Per domain: uqbp (Build.Phone), uqbw (Build.Wear).
    uqc  - The same across every code domain queue; per domain: uqcp (Code.Phone),
           uqcw (Code.Wear), uqcs (Code.Scripts). Use after abandoning a queued intent: the
           eviction sweep will not clear it, since it judges the owning session and that
           session is alive.
    ul   - Unlock leases: drop the ticket leases a killed flow left behind, keeping every one a
           running child or a held lock still vouches for. Prints why each went or stayed.
           `.\a.ps1 ul -Force` drops the lot without asking anything.
    adb  - adb swiss-army passthrough (scripts\devtest\adb.ps1); verb + options ride in via $Rest
    adb-devices / adb-shot / adb-log / adb-current / adb-launch / adb-logcat-clear - fixed-verb shortcuts
    android-device - shared portfolio Android testing tool forwarder (scripts\devtest\android-device.ps1)
.EXAMPLE
    .\a.ps1 d
    .\a d
.EXAMPLE
    .\a.ps1 r1
    .\a.ps1 r2
    .\a.ps1 r3
    .\a.ps1 rm
    .\a.ps1 rs
.EXAMPLE
    .\a.ps1 adb devices
    .\a.ps1 adb log -Tail 400 -Grep S0035
    .\a.ps1 adb-shot -DeviceId emulator-5554
.NOTES
    Exit codes: the target script's own exit code is returned unchanged. The launcher adds only these:
    1  unknown command, a target script that does not exist, or a release-worktree refusal;
    2  a flag on the command line contradicts the target's preset;
    3  a queue-runner start refused by an active release freeze;
    4  a queue-runner start refused because the declared concurrency bound is crossed;
    6  S4488: a release-tier target (a build, the unit suite, lint, a compile check - anything
       scripts/quality/gate-tiers.json records over 5 s) was asked for in an agent shell outside a release
       run. Nothing ran. Fast check: .\a.ps1 ff -Files "<paths>". Release run or owner-named run:
       FMS_TIER=Release in the environment.
#>

param(
    [string]$Command = ''
)

$fmsGuard = "$PSScriptRoot/scripts/utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

. (Join-Path $PSScriptRoot 'scripts\utils\filedo-cli.ps1')

# Everything after <Command> is forwarded verbatim to the target script (after its preset
# Args), e.g. `.\a.ps1 adb log -Tail 400 -Grep S0035` or `.\a.ps1 adb shot -DeviceId X`.
# Reading the automatic $args (simple-script mode) rather than a declared
# ValueFromRemainingArguments parameter is deliberate: $args captures -flag tokens too,
# which an advanced-binding param would reject ("a positional parameter cannot be found").
$Rest = $args

$ErrorActionPreference = "Stop"

# Get project root directory. This one file keeps the literal answer: a.ps1 IS one of the three
# marker files the resolver walks for, so asking the resolver here would make the marker depend on
# what it identifies (S2326 step 04.2).
$ProjectRoot = $PSScriptRoot

# Sibling directories (the release worktree below) resolve through the shared resolver.
. "$PSScriptRoot\scripts\utils\project-paths.ps1"

# --- S2412: keep a Gradle daemon away from the caller's pipe ------------------------------------
#
# A daemon born under an agent's tool call inherits that call's stdout handle and outlives the
# build, so the call never sees EOF and hangs until the tool's own timeout - measured 2026-09-03 at
# 9 min 11 s past the point the script itself had finished, with every lock that session held still
# taken. Running the target in a child whose streams are FILES removes the pipe from what the daemon
# can inherit. a.ps1 is the seam because it is the one entry point an agent is obliged to use
# (CLAUDE.md Rule 25), which beats patching 99 gradlew call sites in 50 scripts.

function Test-GradleBackedScript {
    param([string]$Path)

    # Read from the target's own text, never from a list of target names: there are 73 targets here
    # and the gradle-backed subset changes whenever one is added, so a list would go stale silently
    # and the hang would come back for exactly the target nobody remembered to add.
    # `gradlew` is the invocation itself; `Enter-BuildLockOrExit` is what Rule 23 obliges every
    # gradle entry point to call, and catches a target that assembles its command line elsewhere.
    $text = Get-FmsFileDoContent -LiteralPath $Path -Raw -ErrorAction SilentlyContinue
    if (-not $text) { return $false }
    return ($text -match 'gradlew') -or ($text -match 'Enter-BuildLockOrExit')
}

function Test-StdoutIsolationWanted {
    param([string]$Path)

    # FMS_ISOLATE_STDOUT is the escape hatch for the transitive case the text test cannot see - a
    # target that reaches gradle only through another script, `fg -IncludeDetekt` being the one such
    # target today. 1 forces isolation on, 0 forces it off.
    switch ($env:FMS_ISOLATE_STDOUT) {
        '1' { return $true }
        '0' { return $false }
    }
    # Redirected stdout means a pipe or a file, which is the agent; a console is the owner in a
    # terminal, who has never reproduced this and would only lose the colour of the output.
    return [Console]::IsOutputRedirected -and (Test-GradleBackedScript -Path $Path)
}

function ConvertTo-ChildArgumentList {
    param($Preset, $Extra)

    # A hashtable splat binds by name in-process but cannot cross a process boundary, so the preset
    # is flattened to tokens here. Switches carry no value; everything else becomes two tokens.
    $flat = @()
    # An extra `-Instance b` replaces the preset's `-Instance a`; passing both is a binding error.
    $overridden = @($Extra | Where-Object { "$_" -match '^-([A-Za-z_][\w-]*)' } | ForEach-Object { $Matches[1] })
    if ($Preset -is [hashtable]) {
        foreach ($key in $Preset.Keys) {
            if ($overridden -contains $key) { continue }
            $value = $Preset[$key]
            if ($value -is [bool]) {
                if ($value) { $flat += "-$key" }
            }
            else {
                $flat += "-$key"
                $flat += "$value"
            }
        }
    }
    elseif ($Preset) {
        $flat += @($Preset | ForEach-Object { "$_" })
    }
    foreach ($token in $Extra) {
        # `pwsh -File` hands `-Flag:false` over as two tokens, the second a [bool], and a child
        # `pwsh -File` would split `-Flag:false` the same way and bind the flag as set. A switch
        # given $false is the switch absent, so the flag is dropped; $true keeps the bare flag.
        if ($token -is [bool] -and $flat.Count -gt 0 -and $flat[-1] -match '^-[A-Za-z_][\w-]*$') {
            if (-not $token) { $flat = @($flat | Select-Object -SkipLast 1) }
            continue
        }
        $flat += "$token"
    }
    return , $flat
}

function Resolve-TargetParameterName {
    param($Parameters, [string]$Token)

    foreach ($parameter in $Parameters.Values) {
        if ($parameter.Name -ieq $Token -or ($parameter.Aliases -icontains $Token)) { return $parameter }
    }
    return $null
}

function Split-ExtraArgsByName {
    param([string]$Path, $Extra)

    # Under `pwsh -File a.ps1 <cmd> -Flag` the automatic $args holds plain strings without the
    # named-argument marker an interactive call carries, so an array splat binds `-Flag` as a
    # positional VALUE (S4196: `r1 -DryRun` launched a child for a ticket named "-DryRun").
    # Tokens naming a declared parameter of the target are rebound by name; anything else stays
    # positional, which keeps a negative number working. A target with no param block (every canon
    # forwarder, the runner included) cannot say which token is a switch, and re-splatting its $args
    # leaks a preset switch's $true as a positional value, so such a target runs as a child
    # `pwsh -File` whose own parser binds every flag by name.
    $named = @{}
    $positional = @()
    $tokens = @($Extra | Where-Object { $null -ne $_ })
    $parameters = $null
    try { $parameters = (Get-Command -Name $Path -ErrorAction Stop).Parameters }
    catch { Write-Verbose "a.ps1: cannot read parameters of $Path, forwarding positionally: $_" }
    if (-not $parameters -or $parameters.Count -eq 0) {
        return @{ Named = $named; Positional = $tokens; ParamLess = $true }
    }

    for ($i = 0; $i -lt $tokens.Count; $i++) {
        $token = "$($tokens[$i])"
        if ($token -notmatch '^-([A-Za-z_][\w-]*)(?::(.*))?$') { $positional += $tokens[$i]; continue }
        $parameter = Resolve-TargetParameterName -Parameters $parameters -Token $Matches[1]
        if (-not $parameter) { $positional += $tokens[$i]; continue }
        $inlineValue = $Matches[2]
        if ($parameter.SwitchParameter) {
            if ($null -eq $inlineValue -and $i + 1 -lt $tokens.Count -and $tokens[$i + 1] -is [bool]) {
                $i++
                $named[$parameter.Name] = $tokens[$i]
            }
            else {
                $named[$parameter.Name] = if ($null -eq $inlineValue) { $true } else { $inlineValue -notin @('$false', 'false', '0') }
            }
        }
        elseif ($null -ne $inlineValue) { $named[$parameter.Name] = $inlineValue }
        elseif ($i + 1 -lt $tokens.Count) { $i++; $named[$parameter.Name] = $tokens[$i] }
        else { $positional += $tokens[$i] }
    }
    return @{ Named = $named; Positional = $positional }
}

function Invoke-LauncherTarget {
    param([string]$Path, $PresetArgs, $ExtraArgs, [string]$WorkingDirectory)

    if (-not (Test-StdoutIsolationWanted -Path $Path)) {
        $split = Split-ExtraArgsByName -Path $Path -Extra $ExtraArgs
        $hasPreset = ($PresetArgs -is [hashtable] -and $PresetArgs.Count -gt 0) -or
            (-not ($PresetArgs -is [hashtable]) -and @($PresetArgs).Count -gt 0)
        if ($split.ParamLess -and ($hasPreset -or @($split.Positional).Count -gt 0)) {
            $childArgs = ConvertTo-ChildArgumentList -Preset $PresetArgs -Extra $ExtraArgs
            & pwsh -NoProfile -File $Path @childArgs
            return
        }
        $extraPositional = @($split.Positional)
        if ($PresetArgs -is [hashtable]) {
            # A caller's explicit `-Mode X` overrides the preset rather than binding the name twice.
            $named = $PresetArgs.Clone()
            foreach ($key in $split.Named.Keys) { $named[$key] = $split.Named[$key] }
            & $Path @named @extraPositional
        }
        else {
            $extraNamed = $split.Named
            & $Path @PresetArgs @extraNamed @extraPositional
        }
        return
    }
    $isolator = Join-Path $PSScriptRoot 'scripts\utils\invoke-isolated-stdout.ps1'
    $childArgs = ConvertTo-ChildArgumentList -Preset $PresetArgs -Extra $ExtraArgs
    if ($WorkingDirectory) {
        & $isolator -ScriptPath $Path -Arguments $childArgs -WorkingDirectory $WorkingDirectory
    }
    else {
        & $isolator -ScriptPath $Path -Arguments $childArgs
    }
}

# Script mapping.
#
# Args MUST be a hashtable, not a string array. Reason: `& $script @arrayArgs` splats
# positionally - strings starting with `-` are treated as values, not flags, and
# leak into the first positional [string] parameter. With `& $script @hashtableArgs`
# PowerShell always binds by name, no matter how the keys order. Empty hashtable
# is fine and means "no args".
#
# Each value is `$true` for a switch, or a string/int for a typed param.
$scripts = @{
    'r'         = @{ Path = 'scripts\builders\build-aab-release.ps1'; Args = @{} }
    'vr'        = @{ Path = 'scripts\builders\build-vr-release.ps1'; Args = @{} }
    'cc'        = @{ Path = 'scripts\utils\commit-push.ps1'; Args = @{ NoPush = $true } }
    'id'        = @{ Path = 'scripts\builders\install-standard-debug-to-device.ps1'; Args = @{} }
    'ind'       = @{ Path = 'scripts\builders\install-nolegal-debug-to-device.ps1'; Args = @{} }
    'ivn'       = @{ Path = 'scripts\builders\install-nolegal-debug-to-device.ps1'; Args = @{} }
    'dc'        = @{ Path = 'scripts\builders\build-debug-clean.PS1'; Args = @{} }
    'd'         = @{ Path = 'scripts\builders\build-debug.PS1'; Args = @{} }
    'db'        = @{ Path = 'scripts\builders\build-debug.PS1'; Args = @{ SkipZip = $true } }
    'dav'       = @{ Path = 'scripts\builders\build-debug.PS1'; Args = @{ AutoVersion = $true } }
    'bd'        = @{ Path = 'scripts\builders\build-debug.PS1'; Args = @{ SkipZip = $true } }  # typo-tolerant alias for 'db'
    'dq'        = @{ Path = 'scripts\builders\build-debug.PS1'; Args = @{ SkipZip = $true; Quiet = $true } }  # quiet debug: filters known noise
    'cd'        = @{ Path = 'scripts\builders\build-debug-clean.PS1'; Args = @{} }
    'cdb'       = @{ Path = 'scripts\builders\build-debug-clean.PS1'; Args = @{ SkipZip = $true } }
    'fk'        = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'Code' } }
    'fkn'       = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'Code'; Flavor = 'NoLegal' } }  # S0826: fast noLegal Kotlin compile
    'fr'        = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'Resources' } }
    'fc'        = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'CodeAndResources' } }
    'fu'        = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'Unit' } }
    'fa'        = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'AndroidTest' } }  # S1844: compile the instrumented set - no other target does
    # S2306: RUN the Room migration tests on a connected device. `fa` proves they compile; only this
    # executes runMigrationsAndValidate, which is the same schema comparison a user's phone performs on
    # the first launch after an update - and the comparison that reset the owner's database on
    # 2026-09-01. Needs a device; long, so background it (CLAUDE.md section 6).
    'fam'       = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'ConnectedAndroidTest'; Tests = 'com.sza.fastmediasorter.data.local.db' } }
    # S3741: the device self-test - provisioning, the default and the Hilt instrumented passes, one verdict.
    'fst'       = @{ Path = 'scripts\devtest\run-device-selftest.ps1'; Args = @{} }
    'fw'       = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'Code'; Module = 'wear' } }  # S1496: fast Kotlin compile for the wear module
    'fwn'       = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'Code'; Module = 'wear'; Flavor = 'NoLegal' } }  # S2486: fw resolves to the module's first flavor, standard - this is the other one
    'fwr'       = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'Resources'; Module = 'wear' } }  # S1807: fast resources/manifest check for the wear module
    'fwrn'      = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'Resources'; Module = 'wear'; Flavor = 'NoLegal' } }  # S2458: fwr resolves to standard, and since wear/src/noLegal/AndroidManifest.xml exists the two flavors merge different manifests - fwr cannot see the one that carries a permission
    'fwu'       = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'Unit'; Module = 'wear' } }  # S1807: fast unit-test suite for the wear module
    'fwun'      = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'Unit'; Module = 'wear'; Flavor = 'NoLegal' } }  # S3178: fwu resolves to standard, and since this ticket the two flavors carry different test sets - wear/src/testStandard and wear/src/testNoLegal assert opposite halves of the store boundary, so fwu alone never runs the sideload half at all
    # S2355: compile the WATCH instrumented set. `fa` compiles app_v2 only, so quoting it under a
    # wear change records a verdict about the other module - the miss S1807 measured five times.
    # The flavor is named rather than defaulted: S2090 gave the watch a standard/noLegal dimension.
    'faw'       = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'AndroidTest'; Module = 'wear'; Flavor = 'Standard' } }
    # S2355: RUN the watch Room migration tests on a connected device. `fam` runs the phone package only.
    # The flavor is named rather than defaulted: S2090 gave the watch a standard/noLegal dimension.
    'fwm'       = @{ Path = 'scripts\builders\check-standard-fast.ps1'; Args = @{ Mode = 'ConnectedAndroidTest'; Module = 'wear'; Flavor = 'Standard'; Tests = 'com.sza.fastmediasorter.wear.data.db' } }
    'flr'       = @{ Path = 'scripts\builders\check-lint-rules.ps1'; Args = @{} }  # S1195: custom lint detectors' own test suite
    # S3155: lint itself, per module. Until this ticket no target ran it at all, so CI was the only
    # place it executed and hundreds of errors accumulated unseen. Both run long - background them.
    'fl'        = @{ Path = 'scripts\builders\check-lint.ps1'; Args = @{ Module = 'app_v2' } }
    'flw'       = @{ Path = 'scripts\builders\check-lint.ps1'; Args = @{ Module = 'wear' } }
    # S3897: NewApi is judged against each flavor's minSdk, so only the legacy run (23) sees an API 24-25 call.
    'fll'       = @{ Path = 'scripts\builders\check-lint.ps1'; Args = @{ Module = 'app_v2'; Flavor = 'Legacy' } }
    # S4488: the fast tier of one changed set. A thin wrapper over post-change.ps1 -Tier Fast -GatesOnly.
    'ff'        = @{ Path = 'scripts\quality\run-fast-tier.ps1'; Args = @{} }
    'fg'        = @{ Path = 'scripts\quality\assert-fast-gates.ps1'; Args = @{} }  # S0826: batch fast static gates in one process
    # S2122: the repository's *.tests/Run-Tests.ps1 suites, by hand. Bare = the full sweep (measured
    # over 120 s, so background it); `-ChangedFiles "<paths>"` runs only the suites guarding those
    # files; `-ListOnly` shows the selection and which subject each suite claims, running nothing.
    'fs'        = @{ Path = 'scripts\quality\run-script-suites.ps1'; Args = @{} }
    'mb'        = @{ Path = 'scripts\builders\run-standard-macrobenchmark.ps1'; Args = @{} }
    'gbp'       = @{ Path = 'scripts\builders\generate-standard-baseline-profile.ps1'; Args = @{} }
    'cls'       = @{ Path = 'scripts\builders\clean-gradle-caches.ps1'; Args = @{} }
    'c'         = @{ Path = 'scripts\utils\commit-push.ps1'; Args = @{} }
    'ch'        = @{ Path = 'scripts\utils\check-typo-lint.ps1'; Args = @{} }
    's'         = @{ Path = 'scripts\utils\setup_test_media.ps1'; Args = @{} }
    'b'         = @{ Path = 'scripts\builders\build-and-push-all.ps1'; Args = @{} }
    'bp'        = @{ Path = 'scripts\builders\build-and-push-all.ps1'; Args = @{} }
    'ss'        = @{ Path = 'scripts\spec_catalog\sca-specs.ps1'; Args = @{} }
    'sca-specs' = @{ Path = 'scripts\spec_catalog\sca-specs.ps1'; Args = @{} }
    'bf'        = @{ Path = 'scripts\builders\get-last-build-failure.ps1'; Args = @{} }
    'sbom'      = @{ Path = 'scripts\builders\build-sbom.ps1'; Args = @{} }  # S3371: CycloneDX SBOM for one module (-Module app_v2|wear)
    'bfd'       = @{ Path = 'scripts\builders\build-failure-digest.ps1'; Args = @{} }
    'nl'        = @{ Path = 'scripts\builders\build-nolegal-release.ps1'; Args = @{} }
    'nd'        = @{ Path = 'scripts\builders\build-nolegal-debug.ps1'; Args = @{} }
    'wd'        = @{ Path = 'scripts\builders\build-wear-debug.PS1'; Args = @{} }
    'iw'        = @{ Path = 'scripts\builders\build-wear-debug.PS1'; Args = @{ Flavor = 'noLegal'; Install = $true } }
    'wfr'       = @{ Path = 'scripts\builders\build-watchface-release.ps1'; Args = @{} }  # S4009: signed watch face bundle, verified against the pinned fingerprint
    'wfd'       = @{ Path = 'scripts\builders\build-watchface-debug.ps1'; Args = @{} }    # S4134: debug watch face APK, verified against XML substitution and packaged ID
    # Unattended queue runners. Each ticket gets its own claude process, so the context resets
    # between tickets instead of growing all session. r1, r2 and r3 are the parallel instances -
    # r2 and r3 stagger their first ranking, each by a wider window than the last, so no pair
    # ranks on the same instant and races for the same ticket. Long-running by design: start them
    # in their own windows.
    # S4541: r0 is a pq worker for this repository, so its passes carry a lease and reach the portfolio
    # ledger; it takes no part in the lease cleanup or the concurrency bound below, which are r1-r3's.
    'r0'        = @{ Path = 'scripts\utils\run-pq-queue.ps1'; Args = @{} }
    # Quiet keeps each child's stdout and stderr in temp/spec-queue/<id>.log: without it a child that
    # dies at launch leaves a journal row with exit 1 and no cause (S4191).
    'r1'        = @{ Path = 'scripts\utils\run-spec-queue.ps1'; Args = @{ Instance = 'a'; Quiet = $true } }
    'r2'        = @{ Path = 'scripts\utils\run-spec-queue.ps1'; Args = @{ Instance = 'b'; StartDelaySeconds = 20; Quiet = $true } }
    'r3'        = @{ Path = 'scripts\utils\run-spec-queue.ps1'; Args = @{ Instance = 'c'; StartDelaySeconds = 40; Quiet = $true } }
    'rs'        = @{ Path = 'scripts\utils\run-spec-queue.ps1'; Args = @{ Stop = $true } }
    'rm'        = @{ Path = 'scripts\utils\monitor-spec-queue.ps1'; Args = @{} }
    # S2406: the monitor page - a detached writer keeps temp/monitor/index.html current every 3 s
    # from the same snapshot `rm` prints; `-Stop` ends it, `-Status` asks.
    'rmw'       = @{ Path = 'scripts\utils\dev-monitor-writer.ps1'; Args = @{} }
    # S2917: the Play vitals watch - read, judge against Google's bands, record, file a Draft on red.
    'pv'        = @{ Path = 'scripts\release\watch-play-vitals.ps1'; Args = @{} }
    # S2372: the descriptive layer beside the locks - read at a refusal, written by the scripts.
    'chat'      = @{ Path = 'scripts\utils\agent-chat.ps1'; Args = @{} }
    # Lock releasers. Conservative by design: a lock whose owner is still alive is REFUSED and its
    # holder printed, so the shortcut cannot silently drop a sibling's turn mid-edit. `-Force` rides
    # through $Rest for the case the operator has confirmed the holder is gone.
    # S2109: the four short names keep meaning the WHOLE set of their type, so an operator who
    # learned them before the split keeps getting what they expect; the domain arrives as extra
    # targets rather than as a second vocabulary.
    'ub'        = @{ Path = 'scripts\utils\clear-agent-lock.ps1'; Args = @{ Name = 'Build' } }
    'uc'        = @{ Path = 'scripts\utils\clear-agent-lock.ps1'; Args = @{ Name = 'Code' } }
    'ubp'       = @{ Path = 'scripts\utils\clear-agent-lock.ps1'; Args = @{ Name = 'Build.Phone' } }
    'ubw'       = @{ Path = 'scripts\utils\clear-agent-lock.ps1'; Args = @{ Name = 'Build.Wear' } }
    'ucp'       = @{ Path = 'scripts\utils\clear-agent-lock.ps1'; Args = @{ Name = 'Code.Phone' } }
    'ucw'       = @{ Path = 'scripts\utils\clear-agent-lock.ps1'; Args = @{ Name = 'Code.Wear' } }
    'ucs'       = @{ Path = 'scripts\utils\clear-agent-lock.ps1'; Args = @{ Name = 'Code.Scripts' } }
    # Queue withdrawers (S2098), a different operation from the two above: ub/uc clear a LOCK, while
    # uqb/uqc drop this session's own place in a QUEUE and never touch a lock file. Reach for these
    # when a queued intent was abandoned - the eviction sweep will not, since it judges the owning
    # session, and that session is alive; it is the intent that was dropped.
    'uqb'       = @{ Path = 'scripts\utils\withdraw-lock-ticket.ps1'; Args = @{ Name = 'Build' } }
    'uqc'       = @{ Path = 'scripts\utils\withdraw-lock-ticket.ps1'; Args = @{ Name = 'Code' } }
    'uqbp'      = @{ Path = 'scripts\utils\withdraw-lock-ticket.ps1'; Args = @{ Name = 'Build.Phone' } }
    'uqbw'      = @{ Path = 'scripts\utils\withdraw-lock-ticket.ps1'; Args = @{ Name = 'Build.Wear' } }
    'uqcp'      = @{ Path = 'scripts\utils\withdraw-lock-ticket.ps1'; Args = @{ Name = 'Code.Phone' } }
    'uqcw'      = @{ Path = 'scripts\utils\withdraw-lock-ticket.ps1'; Args = @{ Name = 'Code.Wear' } }
    'uqcs'      = @{ Path = 'scripts\utils\withdraw-lock-ticket.ps1'; Args = @{ Name = 'Code.Scripts' } }
    # Ticket leases are the third thing a killed flow leaves behind, and the one the built-in sweep
    # will not touch for 45 minutes: its window is sized for a working session that writes nothing,
    # not for a dead one. Clean judges on live evidence instead - see the verb's own docs.
    # r1/r2/r3 now run this same cleanup automatically at start; reach for `ul` by hand right after
    # a `rs -Kill`, or to free a ticket for something other than a queue runner (e.g. /spec-next).
    'ul'        = @{ Path = 'scripts\spec_catalog\ticket-lease.ps1'; Args = @{ Verb = 'Clean' } }
    # adb swiss-army (scripts/devtest/adb.ps1). `adb` is the full passthrough - the verb
    # and any options ride in via $Rest, e.g. `.\a.ps1 adb log -Tail 400 -Grep S0035`.
    # The rest are fixed-verb shortcuts; extra options still forward through $Rest.
    'adb'       = @{ Path = 'scripts\devtest\adb.ps1'; Args = @{} }
    'adb-devices' = @{ Path = 'scripts\devtest\adb.ps1'; Args = @{ Verb = 'devices' } }
    'adb-shot'  = @{ Path = 'scripts\devtest\adb.ps1'; Args = @{ Verb = 'shot' } }
    'adb-log'   = @{ Path = 'scripts\devtest\adb.ps1'; Args = @{ Verb = 'log' } }
    'adb-current' = @{ Path = 'scripts\devtest\adb.ps1'; Args = @{ Verb = 'current' } }
    'adb-launch' = @{ Path = 'scripts\devtest\adb.ps1'; Args = @{ Verb = 'launch' } }
    'adb-logcat-clear' = @{ Path = 'scripts\devtest\adb.ps1'; Args = @{ Verb = 'logcat-clear' } }
    # Kept, and kept pointing at the removed verb on purpose: it now refuses and names both replacements,
    # which is the whole remedy. Repointing it at either one silently would rebuild the S1572 trap.
    'adb-clear' = @{ Path = 'scripts\devtest\adb.ps1'; Args = @{ Verb = 'clear' } }
    # Shared portfolio Android device testing tool (CANONR-0428 / FMSAND-5619).
    'android-device' = @{ Path = 'scripts\devtest\android-device.ps1'; Args = @{} }
}

# Validate command
if (-not $scripts.ContainsKey($Command)) {
    Write-Host "❌ Unknown command: $Command" -ForegroundColor Red
    Write-Host ""
    Write-Host "Available commands:" -ForegroundColor Yellow
    Write-Host "  r    - Build AAB Release" -ForegroundColor Cyan
    Write-Host "  vr   - Build VR Release APK" -ForegroundColor Cyan
    Write-Host "  cc   - Commit without push" -ForegroundColor Cyan
    Write-Host "  id   - Install Standard Debug APK on device (NO launch)" -ForegroundColor Cyan
    Write-Host "  ind  - Install noLegal Debug APK on device (NO launch)" -ForegroundColor Cyan
    Write-Host "  ivn  - Install noLegal Debug APK on device (NO launch)" -ForegroundColor Cyan
    Write-Host "  dc   - Build Debug Clean" -ForegroundColor Cyan
    Write-Host "  d    - Fast reusable debug build" -ForegroundColor Cyan
    Write-Host "  db   - Fast reusable debug build without zip" -ForegroundColor Cyan
    Write-Host "  dav  - Debug build with timestamped app version" -ForegroundColor Cyan
    Write-Host "  bd   - Build Debug without zip (typo-tolerant alias for db)" -ForegroundColor Cyan
    Write-Host "  dq   - Build Debug quiet (no zip, suppresses known-noise lines)" -ForegroundColor Cyan
    Write-Host "  cd   - Clean + Debug + zip" -ForegroundColor Cyan
    Write-Host "  cdb  - Clean + Debug without zip" -ForegroundColor Cyan
    Write-Host "  fk   - Fast Kotlin compile check (standard)" -ForegroundColor Cyan
    Write-Host "  fkn  - Fast Kotlin compile check (noLegal)" -ForegroundColor Cyan
    Write-Host "  fr   - Fast resources/manifest check" -ForegroundColor Cyan
    Write-Host "  fc   - Fast code + resources check" -ForegroundColor Cyan
    Write-Host "         fk/fr/fc take -Flavor Standard|NoLegal|Lite|Photos|Legacy|Vr|Xr|Foss," -ForegroundColor DarkCyan
    Write-Host "         e.g. '.\a.ps1 fc -Flavor Lite' - proves any single flavor." -ForegroundColor DarkCyan
    Write-Host "  fu   - Fast full unit-test suite (app_v2)" -ForegroundColor Cyan
    Write-Host "  fa   - Fast instrumented-test COMPILE check (app_v2 androidTest)" -ForegroundColor Cyan
    Write-Host "  fam  - RUN the Room migration tests on a connected device (database-upgrade proof)" -ForegroundColor Cyan
    Write-Host "         fam/fwm take -DeviceId <serial>; several devices attached = refusal, not a fan-out" -ForegroundColor Cyan
    Write-Host "  fst  - Device self-test: provision + whole instrumented suite (two passes) + verdict; -DeviceId required" -ForegroundColor Cyan
    Write-Host "  fw   - Fast Kotlin compile check, wear module (standard flavor)" -ForegroundColor Cyan
    Write-Host "  fwn  - Fast Kotlin compile check, wear module (noLegal flavor)" -ForegroundColor Cyan
    Write-Host "  fwr  - Fast resources/manifest check, wear module (standard flavor)" -ForegroundColor Cyan
    Write-Host "  fwrn - Fast resources/manifest check, wear module (noLegal flavor)" -ForegroundColor Cyan
    Write-Host "  fwu  - Fast unit-test suite, wear module" -ForegroundColor Cyan
    Write-Host "         fk/fkn/fr/fc/fu all check app_v2 - a wear/ change needs fw/fwr/fwu." -ForegroundColor DarkCyan
    Write-Host "         a wear/src/<flavor> change needs fwn too - fw only sees standard (S2486)." -ForegroundColor DarkCyan
    Write-Host "  flr  - Fast lint-rules detector test suite (:lint-rules:test)" -ForegroundColor Cyan
    Write-Host "  fl   - Android lint, app_v2 - runs long, background it" -ForegroundColor Cyan
    Write-Host "  fll  - Android lint, app_v2 legacy (minSdk 24 NewApi) - runs long, background it" -ForegroundColor Cyan
    Write-Host "  flw  - Android lint, wear - runs long, background it" -ForegroundColor Cyan
    Write-Host "  fg   - Fast static gates batch (neuroslop+pm+listener+flavor+ticket-log)" -ForegroundColor Cyan
    Write-Host "  fs   - Script regression suites (-ChangedFiles / -ListOnly; bare = full sweep)" -ForegroundColor Cyan
    Write-Host "  mb   - Run standard macrobenchmark suite" -ForegroundColor Cyan
    Write-Host "  gbp  - Generate standard baseline profile" -ForegroundColor Cyan
    Write-Host "  cls  - Clean Gradle caches" -ForegroundColor Cyan
    Write-Host "  c    - Commit & Push" -ForegroundColor Cyan
    Write-Host "  ch   - Check Typo/Lint" -ForegroundColor Cyan
    Write-Host "  s    - Setup Test Media" -ForegroundColor Cyan
    Write-Host "  b    - Build and Push All (same as bp)" -ForegroundColor Cyan
    Write-Host "  bp   - Build and Push All" -ForegroundColor Cyan
    Write-Host "  ss   - Show unresolved specs (alias: sca-specs)" -ForegroundColor Cyan
    Write-Host "  bf   - Show last build failure block" -ForegroundColor Cyan
    Write-Host "  bfd  - Build failure digest (structured JSON + verdict)" -ForegroundColor Cyan
    Write-Host "  nl   - Build noLegal Release" -ForegroundColor Cyan
    Write-Host "  nd   - Build noLegal Debug" -ForegroundColor Cyan
    Write-Host "  wd   - Build Wear OS Debug and distribute APK" -ForegroundColor Cyan
    Write-Host "  iw   - Build + install noLegal Wear OS Debug (-DeviceId <watch> when multiple devices)" -ForegroundColor Cyan
    Write-Host "  wfr  - Signed release bundle of the watch face for the Play upload" -ForegroundColor Cyan
    Write-Host "  wfd  - Build and verify watch face debug APK (:watchface), optionally install (-Install)" -ForegroundColor Cyan
    Write-Host "  r0   - pq worker for this repository: pq start -Repo <key> (leased passes, portfolio rows)" -ForegroundColor Cyan
    Write-Host "  r1   - Run the release queue unattended, instance A (fresh process per ticket)" -ForegroundColor Cyan
    Write-Host "  r2   - Same, instance B - the second parallel stream" -ForegroundColor Cyan
    Write-Host "  r3   - Same, instance C - the third parallel stream" -ForegroundColor Cyan
    Write-Host "  rs   - Stop the runners after the ticket each is on (-Kill to terminate now)" -ForegroundColor Cyan
    Write-Host "  rm   - Monitor the runners (-Watch to refresh, -Json for the snapshot)" -ForegroundColor Cyan
    Write-Host "  rmw  - Monitor page: detached writer + browser, temp/monitor/index.html (-Stop, -Status)" -ForegroundColor Cyan
    Write-Host "  pv   - Play vitals watch: read vitals, rewrite measured blocks, Draft on red (-Check, -NoFile)" -ForegroundColor Cyan
    Write-Host "  ub   - Unlock build: every build domain, stale/dead only (-Force to override)" -ForegroundColor Cyan
    Write-Host "         ubp/ubw - one domain: Build.Phone / Build.Wear" -ForegroundColor Cyan
    Write-Host "  uc   - Unlock code: every code domain, stale/dead only (-Force to override)" -ForegroundColor Cyan
    Write-Host "         ucp/ucw/ucs - one domain: Code.Phone / Code.Wear / Code.Scripts" -ForegroundColor Cyan
    Write-Host "  uqb  - Withdraw this session's place in every BUILD domain queue (locks untouched)" -ForegroundColor Cyan
    Write-Host "         uqbp/uqbw - one domain" -ForegroundColor Cyan
    Write-Host "  uqc  - Withdraw this session's place in every CODE domain queue (locks untouched)" -ForegroundColor Cyan
    Write-Host "         uqcp/uqcw/uqcs - one domain" -ForegroundColor Cyan
    Write-Host "  ul   - Unlock leases: drop ticket leases a killed flow left behind (-Force = all)" -ForegroundColor Cyan
    Write-Host "  adb  - adb swiss-army passthrough, e.g. 'adb log -Tail 400 -Grep S0035'" -ForegroundColor Cyan
    Write-Host "  adb-devices / adb-shot / adb-log / adb-current / adb-launch / adb-logcat-clear" -ForegroundColor Cyan
    Write-Host "  android-device - shared portfolio Android testing tool (step-instead-of-pause, state restore)" -ForegroundColor Cyan
    Write-Host ""
    Write-Host "Usage: .\a.ps1 <command>" -ForegroundColor Gray
    Write-Host "Example: .\a.ps1 d" -ForegroundColor Gray
    exit 1
}

# S4488: between releases an agent runs only checks of 5 s or less (canon TESTING_AND_QA section 2). A
# build, the unit suite, lint, a compile check or any target gate-tiers.json records over the line is a
# release-tier target: in an agent shell (CLAUDECODE=1) it is refused unless the run says it is a release
# run or one the owner named - FMS_TIER=Release in the environment. The owner's own shell and CI resolve to
# Release on their own and are never refused. A target with no row passes: only a recorded release row blocks.
. (Join-Path $PSScriptRoot 'scripts\quality\lib\gate-tier.ps1')
if ((Resolve-ActiveTier) -eq 'Fast') {
    $tierRow = Get-GateTierRow -Kind targets -Name $Command
    if ($null -ne $tierRow -and [string]$tierRow.tier -eq 'release') {
        $measured = if ($null -ne $tierRow.medianSec) { "measured $($tierRow.medianSec) s" } else { 'no recorded time' }
        Write-Host "a.ps1: '$Command' is a release-tier target ($measured; the line is 5 s) and does not run between releases." -ForegroundColor Yellow
        Write-Host "  Fast check for what you changed:  .\a.ps1 ff -Files '<changed paths>'" -ForegroundColor Yellow
        Write-Host "  A release run, or one the owner named:  FMS_TIER=Release pwsh -NoProfile -File ./a.ps1 $Command ..." -ForegroundColor Yellow
        Write-Host "  Report it as: not built, not tested until the release." -ForegroundColor Yellow
        exit 6
    }
}

# Get script path
$scriptEntry = $scripts[$Command]
$scriptPath = Join-Path $ProjectRoot $scriptEntry.Path
$scriptArgs = $scriptEntry.Args

# S2702: the runner takes its model policy only as -ModelPolicy, and agent-watchdog.ps1 was the one
# caller reading runner.instances.<x>.modelPolicy - so `r3` started by hand ran 'tiered' while the
# profile said 'shape', silently mixing the two rules in the journal being measured. An explicit
# -ModelPolicy in the extra arguments wins; passing it twice would fail the parameter binding.
if ($scriptArgs -is [hashtable] -and $scriptArgs.ContainsKey('Instance') -and
    ($scriptEntry.Path -eq 'scripts\utils\run-spec-queue.ps1') -and
    -not (@($Rest) -match '^-ModelPolicy$')) {
    $profilePath = Join-Path $ProjectRoot '.sza-profile.json'
    try {
        $record = (Get-FmsFileDoContent -LiteralPath $profilePath -Raw | ConvertFrom-Json).runner.instances.($scriptArgs.Instance)
        $policy = if ($null -ne $record) { [string]$record.modelPolicy } else { '' }
    }
    catch {
        Write-Host "Warning: .sza-profile.json unreadable, instance $($scriptArgs.Instance) keeps the runner default policy." -ForegroundColor Yellow
        $policy = ''
    }
    if (-not [string]::IsNullOrWhiteSpace($policy)) {
        $scriptArgs = $scriptArgs.Clone()
        $scriptArgs['ModelPolicy'] = $policy
    }
}

# S3514: an extra argument naming a parameter the preset already binds made PowerShell refuse the
# call ("specified more than once") without saying which target was meant, so `fu -Mode Unit` spent
# a run to learn nothing. A repeat of the preset value is dropped; a different value is refused here,
# naming the targets that already preset it.
function Resolve-PresetRepeats {
    param([hashtable]$Preset, $Extra, [string]$TargetPath, [hashtable]$Catalog)

    $kept = New-Object System.Collections.Generic.List[object]
    $tokens = @($Extra)
    for ($i = 0; $i -lt $tokens.Count; $i++) {
        $token = $tokens[$i]
        $key = $null
        $inline = $null
        if ($token -is [string] -and $token -match '^-([A-Za-z][A-Za-z0-9]*)(?::(.*))?$') {
            $key = @($Preset.Keys | Where-Object { $_ -ieq $Matches[1] }) | Select-Object -First 1
            if ($Matches.ContainsKey(2)) { $inline = $Matches[2] }
        }
        if (-not $key) {
            $kept.Add($token)
            continue
        }
        # PowerShell hands `-SkipZip:$false` over as two elements - '-SkipZip:' in-process, a bare
        # '-SkipZip' through `pwsh -File` - followed by a [bool].
        $boolFollows = (($i + 1) -lt $tokens.Count) -and ($tokens[$i + 1] -is [bool])
        if (($inline -eq '' -or ($null -eq $inline -and $boolFollows)) -and ($i + 1) -lt $tokens.Count) {
            $i++
            $inline = $tokens[$i]
        }
        $presetValue = $Preset[$key]
        if ($presetValue -is [bool]) {
            $asked = if ($null -eq $inline) { $true } elseif ($inline -is [bool]) { $inline } else { "$inline" -in @('$true', 'true') }
            $same = ($asked -eq $presetValue)
        }
        else {
            if ($null -eq $inline -and ($i + 1) -lt $tokens.Count) {
                $i++
                $inline = $tokens[$i]
            }
            $asked = "$inline"
            $same = ($asked -ieq "$presetValue")
        }
        if ($same) {
            Write-Host "Note: -$key $asked is already this target's preset - dropped the repeat." -ForegroundColor DarkGray
            continue
        }
        $matching = @($Catalog.GetEnumerator() | Where-Object {
                $other = $_.Value.Args
                # An absent switch is the same as the switch set to false.
                $otherValue = if ($other -is [hashtable] -and $other.ContainsKey($key)) { $other[$key] } elseif ($asked -is [bool]) { $false } else { $null }
                $_.Value.Path -eq $TargetPath -and $null -ne $otherValue -and "$otherValue" -ieq "$asked"
            } | ForEach-Object { $_.Key } | Sort-Object)
        $hint = if ($matching.Count -gt 0) { "use .\a.ps1 $($matching -join ' / ') instead" } else { "call $TargetPath directly with -$key $asked" }
        Write-Host "a.ps1: '$Command' presets -$key $presetValue, and -$key $asked contradicts it - $hint." -ForegroundColor Red
        exit 2
    }
    return , $kept.ToArray()
}

if ($scriptArgs -is [hashtable] -and $scriptArgs.Count -gt 0 -and @($Rest).Count -gt 0) {
    $Rest = Resolve-PresetRepeats -Preset $scriptArgs -Extra $Rest -TargetPath $scriptEntry.Path -Catalog $scripts
}

# Verify script exists
if (-not (Test-FmsFileDoPath $scriptPath)) {
    Write-Host "❌ Script not found: $scriptPath" -ForegroundColor Red
    exit 1
}

# Release commands are always built from the release worktree (main branch).
# The worktree lives at ../FastMediaSorter_release - created via:
#   git worktree add ../FastMediaSorter_release main
$releaseCommands = @('r', 'nl', 'vr')
if ($releaseCommands -contains $Command) {
    $worktreePath = Get-SiblingPath -Name "FastMediaSorter_release"
    if (Test-FmsFileDoPath $worktreePath) {
        Write-Host "Release build - delegating to release worktree [main]" -ForegroundColor Cyan
        Write-Host "  $worktreePath" -ForegroundColor DarkGray

        # Pull latest main into worktree
        Write-Host "Pulling latest main..." -ForegroundColor Yellow
        Push-Location $worktreePath
        git pull --ff-only
        $pullExit = $LASTEXITCODE
        Pop-Location
        if ($pullExit -ne 0) {
            Write-Host "Warning: git pull --ff-only failed (exit $pullExit)." -ForegroundColor Yellow
            Write-Host "Worktree may have uncommitted changes or a diverged history." -ForegroundColor Yellow
            Write-Host "Resolve manually in $worktreePath, then re-run." -ForegroundColor Yellow
            exit 1
        }

        # Sync gitignored-but-required files from dev directory to release worktree.
        # Source of truth is always the dev directory; worktree copies are transient.
        $syncManifest = Join-Path $ProjectRoot "scripts\release-worktree-sync.txt"
        if (Test-FmsFileDoPath $syncManifest) {
            Write-Host "Syncing local files to release worktree..." -ForegroundColor Yellow
            $syncLines = Get-FmsFileDoContent $syncManifest | Where-Object { $_ -notmatch '^\s*#' -and $_.Trim() -ne '' }
            foreach ($relPath in $syncLines) {
                $relPath = $relPath.Trim()
                $srcFile = Join-Path $ProjectRoot $relPath
                $dstFile = Join-Path $worktreePath $relPath
                if (Test-FmsFileDoPath $srcFile) {
                    $dstDir = Split-Path $dstFile -Parent
                    if (-not (Test-FmsFileDoPath $dstDir)) {
                        New-FmsFileDoItem -ItemType Directory -Path $dstDir -Force | Out-Null
                    }
                    Copy-FmsFileDoItem -Source $srcFile -Destination $dstFile -Replace -Permanent
                    Write-Host "  synced: $relPath" -ForegroundColor DarkGray
                }
                else {
                    Write-Host "  skipped (not found): $relPath" -ForegroundColor DarkYellow
                }
            }
        }

        # Run the script from inside the worktree so $PSScriptRoot resolves there
        $worktreeScript = Join-Path $worktreePath $scriptEntry.Path
        if (-not (Test-FmsFileDoPath $worktreeScript)) {
            Write-Host "Error: script not found in release worktree: $worktreeScript" -ForegroundColor Red
            exit 1
        }
        $argsDisplay = if ($scriptArgs -is [hashtable]) {
            ($scriptArgs.GetEnumerator() | ForEach-Object {
                if ($_.Value -is [bool]) { "-$($_.Key)" } else { "-$($_.Key) $($_.Value)" }
            }) -join ' '
        } else { $scriptArgs -join ' ' }
        Write-Host "Executing (worktree): $($scriptEntry.Path) $argsDisplay $($Rest -join ' ')" -ForegroundColor Green
        Write-Host ""
        # CRITICAL: change CWD to worktree before invoking the build script.
        # Gradle resolves the project directory from CWD (not from gradlew.bat location),
        # so without this Push-Location Gradle would build the DEV project even though
        # the script writes versionCode/Name into the worktree's build.gradle.kts -
        # producing artifacts with stale versions and silently mirroring dev outputs.
        Push-Location $worktreePath
        try {
            # The working directory is passed explicitly rather than inherited: under S2412's
            # isolation the build runs in a CHILD process, and a child does not inherit Push-Location.
            Invoke-LauncherTarget -Path $worktreeScript -PresetArgs $scriptArgs -ExtraArgs $Rest `
                -WorkingDirectory $worktreePath
            $buildExit = $LASTEXITCODE
        }
        finally {
            Pop-Location
        }

        # Mirror DOWNLOADS from worktree to local dev directory
        if ($buildExit -eq 0) {
            $worktreeDownloads = Join-Path $worktreePath "DOWNLOADS"
            $localDownloads = Join-Path $ProjectRoot  "DOWNLOADS"
            if (Test-FmsFileDoPath $worktreeDownloads) {
                if (-not (Test-FmsFileDoPath $localDownloads)) {
                    New-FmsFileDoItem -ItemType Directory -Path $localDownloads | Out-Null
                }
                # Copy all build artifacts (overwrite) - skip the journal so we append below
                Get-FmsFileDoChildItem -Path $worktreeDownloads -File |
                Where-Object { $_.Name -ne "builds_versions.lst" } |
                ForEach-Object {
                    Copy-FmsFileDoItem -Source $_.FullName -Destination (Join-Path $localDownloads $_.Name) -Replace -Permanent
                }
                # Append only the last journal line (most recent build entry) to local journal
                $worktreeJournal = Join-Path $worktreeDownloads "builds_versions.lst"
                $localJournal = Join-Path $localDownloads    "builds_versions.lst"
                if (Test-FmsFileDoPath $worktreeJournal) {
                    $lastEntry = Get-FmsFileDoContent $worktreeJournal | Select-Object -Last 1
                    if ($lastEntry) {
                        Add-FmsFileDoText -Path $localJournal -Value $lastEntry
                    }
                }
                Write-Host ""
                Write-Host "DOWNLOADS synced to: $localDownloads" -ForegroundColor Cyan
            }
        }

        exit $buildExit
    }
    else {
        Write-Host "Warning: release worktree not found at $worktreePath" -ForegroundColor Yellow
        Write-Host "Set it up once with:" -ForegroundColor Gray
        Write-Host "  git worktree add ../FastMediaSorter_release main" -ForegroundColor Gray
        Write-Host "Falling back to current directory ($(git branch --show-current 2>$null))." -ForegroundColor Yellow
        Write-Host ""
    }
}

$queueRunnerStartCommands = @('r1', 'r2', 'r3')

# S3308. How much runs at once was set by two unconnected hands - lanes started deliberately here,
# and sessions opened beside them - so neither hand could see the total. The bound is declared once
# in .sza-profile.json and read here, and it counts every active agent rather than only the lanes,
# because the larger half of the load was never the lanes. r0 is exempt: it starts a pq worker, and
# pq bounds its own workers per repository (maxWorkers in the portfolio registry).
#
# Active is the owner's definition of 2026-09-19: an agent that talked, wrote a file or ran a script
# inside the profile's window. A hung, interrupted, limit-stopped, finished or owner-declared-dead
# agent is not load and does not count, which is why an open process is not what gets counted here.
if ($queueRunnerStartCommands -contains $Command) {
    $concurrency = $null
    $profilePath = Join-Path $ProjectRoot '.sza-profile.json'
    if (Test-FmsFileDoPath $profilePath) {
        try { $concurrency = (Get-FmsFileDoContent -LiteralPath $profilePath -Raw | ConvertFrom-Json).concurrency } catch { $concurrency = $null }
    }

    if ($concurrency) {
        $crossed = @()

        $windowMinutes = if ($concurrency.activeAgentWindowMinutes) { [double]$concurrency.activeAgentWindowMinutes } else { 2 }
        $cutoff = (Get-Date).AddMinutes(-$windowMinutes)
        $lastSeen = @{}
        foreach ($record in @(Get-FmsFileDoChildItem -Path (Join-Path $ProjectRoot 'temp\AGENT-CHAT') -Filter '*.json' -File -Recurse -ErrorAction SilentlyContinue)) {
            if ($record.LastWriteTime -lt $cutoff) { continue }
            try { $parsed = Get-FmsFileDoContent -LiteralPath $record.FullName -Raw | ConvertFrom-Json } catch { continue }
            $agentId = [string]$parsed.agent.id
            if (-not $agentId) { continue }
            $lastSeen[$agentId] = $true
        }
        $activeAgents = $lastSeen.Count
        if ($concurrency.maxSessions -and $activeAgents -ge [int]$concurrency.maxSessions) {
            $crossed += "active agents $activeAgents at or past the declared maximum $($concurrency.maxSessions)"
        }

        # The window is deliberately short and declared. The question here is whether the machine is
        # loaded NOW, and the summary's own default is 24 hours, which keeps reporting load long after
        # the machine went quiet. A window holding fewer than loadMinSamples checks is not evidence of
        # a quiet machine or a busy one, so it refuses nothing rather than guessing from one run.
        # The price of another lane is read as the wait in the build queue, never as the duration of a
        # check: a duration grows with the size of the edit on an otherwise idle machine.
        $summaryScript = Join-Path $ProjectRoot 'scripts\utils\measure-process-throughput.ps1'
        if (Test-FmsFileDoPath $summaryScript) {
            $loadWindow = if ($concurrency.loadWindowMinutes) { [double]$concurrency.loadWindowMinutes } else { 60 }
            $minSamples = if ($concurrency.loadMinSamples) { [int]$concurrency.loadMinSamples } else { 3 }
            $since = (Get-Date).AddMinutes(-$loadWindow).ToString('yyyy-MM-ddTHH:mm:ss')
            try { $summary = & pwsh -NoProfile -File $summaryScript -Since $since -Json | ConvertFrom-Json } catch { $summary = $null }
            # Both signals price CONCURRENCY, so a window written by at most one runner instance is no
            # evidence of it. The active-agent count above still bounds sessions.
            $windowInstances = @($summary.policies | ForEach-Object { [string]$_.Instance } |
                Where-Object { $_ -and $_ -ne '-' } | Select-Object -Unique).Count
            if ($summary -and $windowInstances -lt 2) {
                Write-Host "  load signals skipped - $windowInstances runner instance(s) in the last $loadWindow min, no concurrency to price" -ForegroundColor DarkGray
            }
            elseif ($summary) {
                if ($null -ne $summary.idleRunShare -and $concurrency.idleRunSharePercentMax -and
                    $summary.runCount -ge $minSamples -and
                    $summary.idleRunShare -gt [double]$concurrency.idleRunSharePercentMax) {
                    $crossed += "idle run share $($summary.idleRunShare) % past the declared $($concurrency.idleRunSharePercentMax) % over the last $loadWindow min"
                }
                if ($null -ne $summary.queueWaitP90 -and $concurrency.queueWaitP90SecondsMax -and
                    $summary.queueRuns -ge $minSamples -and
                    $summary.queueWaitP90 -gt [double]$concurrency.queueWaitP90SecondsMax) {
                    $crossed += "build queue wait p90 $($summary.queueWaitP90) s past the declared $($concurrency.queueWaitP90SecondsMax) s over the last $loadWindow min ($($summary.queueRuns) short check(s) on Build.Phone)"
                }
            }
        }

        if ($crossed.Count -gt 0) {
            Write-Host "Refusing to start another lane - the concurrency bound is crossed:" -ForegroundColor Red
            foreach ($reason in $crossed) { Write-Host "  $reason" -ForegroundColor Red }
            Write-Host "Read the window with: pwsh -NoProfile -File scripts/utils/measure-process-throughput.ps1" -ForegroundColor DarkGray
            Write-Host "The bound is declared in .sza-profile.json under 'concurrency'." -ForegroundColor DarkGray
            exit 4
        }
    }
}

# The instance name each runner stamps on its own process tree, and the progress watcher
# started beside it. r0 is absent: its passes run as pq's own `pq<k>` instances, and a stamp set here
# would leak into their chat records; `pq tail` is its live view.
$queueRunnerInstanceNames = @{ 'r1' = 'a'; 'r2' = 'b'; 'r3' = 'c' }
$queueRunnerProgressProc = $null
if ($queueRunnerInstanceNames.ContainsKey($Command)) {
    # Stamp the instance on every descendant. agent-identity.ps1 reads FMS_QUEUE_INSTANCE and writes
    # it into each chat record as `agent.instance`, so the progress watcher - and the monitor, and
    # any later reader of the chat - can tell three parallel runners apart. Nothing else sets it, so
    # before this every record from every instance read `instance -`.
    $env:FMS_QUEUE_INSTANCE = $queueRunnerInstanceNames[$Command]

    # The console's only sign of life between tickets. A `claude -p` child prints one line when its
    # ticket ENDS and silent-mode.md forbids it anything before that, so a 30-60 minute pipeline read
    # as a hang; the phases meanwhile announce themselves to the agent chat as they happen. Started
    # -NoNewWindow so it writes into THIS console, and told this pid so it dies with the runner even
    # when the runner is killed rather than stopped. Best-effort: no progress view is worth failing a
    # runner start over.
    $progressWatcher = Join-Path $ProjectRoot 'scripts\utils\watch-agent-progress.ps1'
    if (Test-FmsFileDoPath $progressWatcher) {
        try {
            $queueRunnerProgressProc = Start-Process -FilePath 'pwsh' -NoNewWindow -PassThru -ArgumentList @(
                '-NoProfile', '-File', $progressWatcher,
                '-Instance', $env:FMS_QUEUE_INSTANCE,
                '-ParentPid', $PID
            )
        }
        catch {
            Write-Host "  progress watcher did not start, continuing without it - $($_.Exception.Message)" -ForegroundColor DarkYellow
        }
    }
}

# A freeze that ended by expiry or with its holder, rather than by an explicit Release, used to leave
# its queue stand-down behind. release-freeze.ps1 lifts that flag when it clears such a marker, but
# only a READER of the freeze learns it is over, and a lane start is the one moment where nothing else
# reads it: run-spec-queue.ps1 sees the flag alone and, with any headless child alive, refuses to start
# (exit 3) having run nothing. The status read is read-only against a live freeze and costs one line.
# r0 is read too (S4541): pq skips a repository while the shared stop file exists, so a flag left by an
# expired freeze would hold its worker idle exactly as it held the lanes.
if ($queueRunnerInstanceNames.ContainsKey($Command) -or $Command -eq 'r0') {
    $freezeStatusScript = Join-Path $ProjectRoot 'scripts\utils\release-freeze.ps1'
    if (Test-FmsFileDoPath $freezeStatusScript) {
        try { & $freezeStatusScript -Verb Status }
        catch {
            Write-Host "  freeze status unavailable, continuing - $($_.Exception.Message)" -ForegroundColor DarkYellow
        }
    }
}

# A queue-runner instance starting up cleans stale ticket leases first (same effect as `ul`).
#
# The lease a killed r1/r2/r3 child leaves behind is not swept by ordinary liveness: that check
# reads a QUIET session, not a dead one, so a lease from a process that no longer exists still
# looks live for SessionStaleMinutes (45 min - see the 'ul' entry above). Without this, restarting
# the instance that was just killed - or starting a sibling - ranks the ticket as still held and
# skips it, which is indistinguishable from "marked done" to whoever is waiting on it. Clean tells
# the two apart (a running child, a held lock still vouch for a lease; nothing else does), so
# running it here is free when every lease is genuinely live and frees a real one immediately when
# it is not. Best-effort: a failed cleanup must not block the runner from starting - the lease
# would still be swept by its own staleness window eventually.
if ($queueRunnerStartCommands -contains $Command) {
    $leaseCleanScript = Join-Path $ProjectRoot 'scripts\spec_catalog\ticket-lease.ps1'
    if (Test-FmsFileDoPath $leaseCleanScript) {
        Write-Host "Cleaning stale ticket leases before starting instance.." -ForegroundColor DarkGray
        try {
            & $leaseCleanScript -Verb Clean
        }
        catch {
            Write-Host "  lease cleanup failed, continuing anyway - $($_.Exception.Message)" -ForegroundColor DarkYellow
        }
        Write-Host ""
    }
}

# Execute script (non-release commands, or release fallback when no worktree)
$argsDisplay = if ($scriptArgs -is [hashtable]) {
    ($scriptArgs.GetEnumerator() | ForEach-Object {
        if ($_.Value -is [bool]) { "-$($_.Key)" } else { "-$($_.Key) $($_.Value)" }
    }) -join ' '
} else { $scriptArgs -join ' ' }
Write-Host "Executing: $($scriptEntry.Path) $argsDisplay $($Rest -join ' ')" -ForegroundColor Green
Write-Host ""

try {
    Invoke-LauncherTarget -Path $scriptPath -PresetArgs $scriptArgs -ExtraArgs $Rest
}
finally {
    # The watcher exits on its own once this pid is gone, but only at its next poll - stopping it here
    # keeps a normal runner exit from leaving a stray pwsh writing into a console the operator has
    # moved on from.
    if ($queueRunnerProgressProc -and -not $queueRunnerProgressProc.HasExited) {
        try { $queueRunnerProgressProc.Kill() } catch { }
    }
}

# Return exit code from executed script
exit $LASTEXITCODE
