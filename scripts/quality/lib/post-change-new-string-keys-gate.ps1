#requires -Version 7.0
<#
.SYNOPSIS
    FMSAND-5704: the facade's call site for assert-new-string-keys.ps1, kept out of post-change.ps1 to hold
    that file under the 2000-line ceiling (CLAUDE.md Rule 2).

.DESCRIPTION
    Dot-sourced by scripts/post-change.ps1, so Invoke-Gate, Invoke-GateChild, Skip-Step, Test-AnyChangedFile,
    $root and $changedFiles are the caller's. The names THIS change adds to a module's default strings file must
    be referenced in that module. Only the added names are judged (HEAD and the baseline are not), which keeps
    the S1939 cross-ticket noise out; the whole-module audit stays in the release-scope runner.
#>

function Invoke-NewStringKeysGate {
    $modules = @(@('app_v2', 'wear') | Where-Object { Test-AnyChangedFile "(^|/)$_/src/main/res/values/strings\.xml$" })
    if ($modules.Count -eq 0) {
        Skip-Step "new-string-keys-gate" "not applicable - no changed file is a default strings.xml under app_v2 or wear"
        return
    }
    $argvBase = @('-NoProfile', '-File', (Join-Path $root "scripts/quality/assert-new-string-keys.ps1"), '-Gate', '-ChangedFiles', ($changedFiles -join ','))
    Invoke-Gate "new-string-keys-gate" {
        $worstExit = 0
        foreach ($module in $modules) {
            $moduleArgv = $argvBase + @('-Module', $module)
            Invoke-GateChild @moduleArgv
            if ($LASTEXITCODE -gt $worstExit) { $worstExit = $LASTEXITCODE }
        }
        $global:LASTEXITCODE = $worstExit
    }
}
