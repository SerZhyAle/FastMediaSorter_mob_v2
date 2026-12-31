#requires -Version 7.0
<#
.SYNOPSIS
    Forwarder to the stream bank publisher, which lives in stream-bank/.

.DESCRIPTION
    Takes exactly the parameters of the target script, named below, and ends with its exit code. The help of the
    parameters is in the target script.

.NOTES
    Exit codes:
      0  done.
      1  the run failed.
      2  refused invocation; nothing was written.
#>
[CmdletBinding()]
param()

dynamicparam {
    $target = Join-Path $PSScriptRoot '../../stream-bank/stream-bank.ps1'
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
    & (Join-Path $PSScriptRoot '../../stream-bank/stream-bank.ps1') @PSBoundParameters
    exit $LASTEXITCODE
}
