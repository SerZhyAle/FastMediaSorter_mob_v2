#requires -Version 7.0
<#
.SYNOPSIS
    Forwarder to the generator of the ISO 639-2 table, which lives in stream-bank/.

.DESCRIPTION
    Takes exactly the parameters of the target script, named below, and ends with its exit code. The help of the
    parameters is in the target script.

    Manual tool: the maintainer of the stream catalog runs it by hand after changing the bank's source data.

.NOTES
    Exit codes:
      0  up to date or written.
      1  inconsistent, or different under -Check.
      2  could not verify.
#>
[CmdletBinding()]
param()

dynamicparam {
    $target = Join-Path $PSScriptRoot '../../stream-bank/tools/update-iso6392-table.ps1'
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
    & (Join-Path $PSScriptRoot '../../stream-bank/tools/update-iso6392-table.ps1') @PSBoundParameters
    exit $LASTEXITCODE
}
