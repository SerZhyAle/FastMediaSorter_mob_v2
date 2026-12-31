#requires -Version 7.0
<#
.SYNOPSIS
    Forwarder to the generator of the artwork conformance vectors, which lives in stream-bank/.

.DESCRIPTION
    Takes exactly the parameters of the target script, named below, and ends with its exit code. The help of the
    parameters is in the target script.

.NOTES
    Exit codes:
      0  written.
      1  self-check failed.
      2  could not verify: an input is missing.
#>
[CmdletBinding()]
param()

dynamicparam {
    $target = Join-Path $PSScriptRoot '../../stream-bank/tools/export-artwork-vectors.ps1'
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
    & (Join-Path $PSScriptRoot '../../stream-bank/tools/export-artwork-vectors.ps1') @PSBoundParameters
    exit $LASTEXITCODE
}
