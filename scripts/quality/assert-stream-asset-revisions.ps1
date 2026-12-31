#requires -Version 7.0
<#
.SYNOPSIS
    Forwarder to the gate that keeps every pinned stream-catalog asset published, which lives in stream-bank/.

.DESCRIPTION
    Takes exactly the parameters of the target script, named below, and ends with its exit code. The help of the
    parameters is in the target script.

.NOTES
    Exit codes:
      0  passed, or not applicable under -AllowNoCatalog.
      1  a pinned asset would stop being published.
      2  could not verify.
#>
[CmdletBinding()]
param()

dynamicparam {
    $target = Join-Path $PSScriptRoot '../../stream-bank/gates/assert-stream-asset-revisions.ps1'
    $common = [System.Management.Automation.PSCmdlet]::CommonParameters
    $forwarded = [System.Management.Automation.RuntimeDefinedParameterDictionary]::new()
    foreach ($parameter in (Get-Command -Name $target).Parameters.Values) {
        if ($common -contains $parameter.Name) { continue }
        $forwarded[$parameter.Name] = [System.Management.Automation.RuntimeDefinedParameter]::new(
            $parameter.Name, $parameter.ParameterType, $parameter.Attributes)
    }
    $forwarded
}

end {
    $global:LASTEXITCODE = 0
    $target = Join-Path $PSScriptRoot '../../stream-bank/gates/assert-stream-asset-revisions.ps1'
    $printed = @(& $target @PSBoundParameters 6>&1 | ForEach-Object { Write-Host "$_"; "$_" })
    $code = $LASTEXITCODE
    # The target normally ends on its own verdict line; a run that ends without one still names its verdict here.
    if (-not ($printed -match '^assert-stream-asset-revisions: ')) {
        switch ($code) {
            0 { Write-Host 'assert-stream-asset-revisions: PASS' }
            1 { Write-Host 'assert-stream-asset-revisions: FAIL' }
            default { Write-Host "assert-stream-asset-revisions: COULD NOT VERIFY (the target ended with exit $code)" }
        }
    }
    exit $code
}
