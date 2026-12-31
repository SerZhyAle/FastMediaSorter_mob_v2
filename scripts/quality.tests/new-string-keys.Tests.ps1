# Subject: scripts/quality/assert-new-string-keys.ps1
# Tier: release
#
# Seven gate processes over a scratch repo: about 8 s measured on 2026-12-17, above the 5 s fast line.
#
# FMSAND-5704: contract for the per-ticket new-string-key gate. Hermetic: builds a throwaway git repo under
# temp/FMSAND-5704/ that carries a copy of the gate and its libraries, so no tracked file is read or touched.
# Exit 0 = all cases pass, 1 = at least one failed.

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$realRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..')).Path
$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") { "$env:ProgramFiles\PowerShell\7\pwsh.exe" } else { 'pwsh' }
$script:pass = 0
$script:fail = 0

function Assert-Equal {
    param([Parameter(Mandatory)][string]$Name, $Expected, $Actual)
    if ($Expected -eq $Actual) { Write-Host ("PASS | {0} | {1}" -f $Name, $Actual); $script:pass++ }
    else { Write-Host ("FAIL | {0} | expected: {1} | actual: {2}" -f $Name, $Expected, $Actual); $script:fail++ }
}

$repo = Join-Path $realRoot 'temp/FMSAND-5704/newkeys-repo'
if (Test-FmsFileDoPath -LiteralPath $repo) { Remove-FmsFileDoItem -Path $repo -Permanent }
foreach ($dir in 'scripts/quality/lib', 'app_v2/src/main/res/values', 'app_v2/src/main/java') {
    New-FmsFileDoItem -ItemType Directory -Force (Join-Path $repo $dir) | Out-Null
}
Copy-FmsFileDoItem -Source (Join-Path $realRoot 'scripts/quality/assert-new-string-keys.ps1') -Destination (Join-Path $repo 'scripts/quality') -Replace -Permanent
foreach ($lib in 'changed-files.ps1', 'changed-files-delta.ps1', 'check-subject.ps1') {
    Copy-FmsFileDoItem -Source (Join-Path $realRoot "scripts/quality/lib/$lib") -Destination (Join-Path $repo 'scripts/quality/lib') -Replace -Permanent
}

$stringsRel = 'app_v2/src/main/res/values/strings.xml'
$strings = Join-Path $repo $stringsRel
Set-FmsFileDoContent -LiteralPath $strings -Value "<resources>`n<string name=`"old_key`">x</string>`n</resources>"
Set-FmsFileDoContent -LiteralPath (Join-Path $repo 'app_v2/src/main/java/Ui.kt') -Value 'val a = R.string.old_key'
& git -C $repo init -q 2>&1 | Out-Null
& git -C $repo -c user.email=t@t -c user.name=t add -A 2>&1 | Out-Null
& git -C $repo -c user.email=t@t -c user.name=t commit -q -m seed 2>&1 | Out-Null

function Invoke-Gate([string[]]$Changed) {
    $out = & $pwshExe -NoProfile -File (Join-Path $repo 'scripts/quality/assert-new-string-keys.ps1') -Gate -ChangedFiles ($Changed -join ',') 2>&1 | Out-String
    return [pscustomobject]@{ Exit = $LASTEXITCODE; Out = $out }
}

# Unrelated change set: the gate must not even read the strings file.
Assert-Equal 'not applicable when strings.xml is not changed -> 0' 0 (Invoke-Gate @('app_v2/src/main/java/Ui.kt')).Exit

# A key added without any reference fails.
Set-FmsFileDoContent -LiteralPath $strings -Value "<resources>`n<string name=`"old_key`">x</string>`n<string name=`"orphan_key`">y</string>`n</resources>"
$r = Invoke-Gate @($stringsRel)
Assert-Equal 'added key with no reference -> exit 1' 1 $r.Exit
Assert-Equal 'added key with no reference is named'  $true ($r.Out -match 'orphan_key')

# The same key referenced from Kotlin (untracked file included) passes.
Set-FmsFileDoContent -LiteralPath (Join-Path $repo 'app_v2/src/main/java/New.kt') -Value 'val b = R.string.orphan_key'
Assert-Equal 'added key referenced from an untracked .kt -> 0' 0 (Invoke-Gate @($stringsRel)).Exit

# A longer name that merely starts with the key does not keep it alive.
Set-FmsFileDoContent -LiteralPath (Join-Path $repo 'app_v2/src/main/java/New.kt') -Value 'val b = R.string.orphan_key_longer'
Assert-Equal 'prefix-only reference does not count -> 1' 1 (Invoke-Gate @($stringsRel)).Exit

# An XML reference counts too.
Set-FmsFileDoContent -LiteralPath (Join-Path $repo 'app_v2/src/main/java/New.kt') -Value 'val b = 1'
New-FmsFileDoItem -ItemType Directory -Force (Join-Path $repo 'app_v2/src/main/res/layout') | Out-Null
Set-FmsFileDoContent -LiteralPath (Join-Path $repo 'app_v2/src/main/res/layout/a.xml') -Value '<TextView android:text="@string/orphan_key"/>'
Assert-Equal 'added key referenced from layout xml -> 0' 0 (Invoke-Gate @($stringsRel)).Exit

# A key already in HEAD is never judged, even though nothing references it.
Set-FmsFileDoContent -LiteralPath (Join-Path $repo 'app_v2/src/main/java/Ui.kt') -Value 'val a = 1'
Remove-FmsFileDoItem -Path (Join-Path $repo 'app_v2/src/main/res/layout/a.xml') -Permanent
Set-FmsFileDoContent -LiteralPath $strings -Value "<resources>`n<string name=`"old_key`">x</string>`n</resources>"
Assert-Equal 'pre-existing unreferenced key is not judged -> 0' 0 (Invoke-Gate @($stringsRel)).Exit

Remove-FmsFileDoItem -Path $repo -Permanent
Write-Host "new-string-keys.Tests: $(if ($script:fail -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:pass + $script:fail) skipped=0)"
if ($script:fail -eq 0) { exit 0 } else { exit 1 }
