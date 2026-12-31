# Settings for one call under test. Every suite loads this file first.
#
# New-TestRun starts from config.psd1 and takes over each variable of the calling test that carries the name of a
# setting, so a test states only what it changes. Whatever a function under test writes goes to a temporary folder,
# never to the bank's own state folder.
$testBankRoot = Split-Path -Parent $PSScriptRoot
$testStateDir = Join-Path ([IO.Path]::GetTempPath()) 'stream-bank-tests'
[void][IO.Directory]::CreateDirectory($testStateDir)
. (Join-Path $testBankRoot 'modules/StreamPublisher.Common.ps1')

function New-TestRun {
    $settings = New-BankSettings -Root $testBankRoot -Overrides @{ StateDir = $testStateDir; OutDir = $testStateDir }
    foreach ($name in @($settings.Keys)) {
        if ($name -in 'StateDir', 'OutDir') { continue }
        $found = Get-Variable -Name $name -ErrorAction SilentlyContinue
        if ($found) { $settings[$name] = $found.Value }
    }
    $agent = Get-Variable -Name ua -ErrorAction SilentlyContinue
    if ($agent) { $settings.UserAgent = $agent.Value }
    return $settings
}
