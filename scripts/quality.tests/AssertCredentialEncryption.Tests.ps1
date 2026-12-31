#requires -Version 7.0
<#
.SYNOPSIS
    S3371: contract suite for scripts/quality/assert-credential-encryption.ps1.

.DESCRIPTION
    The gate is pointed at a fixture tree and a fixture baseline, so every case executes the real
    verdict path. The cases that matter most are the two CREDITS - a ciphertext-named column and a
    derived property - because a credit that fires too widely turns the gate green everywhere, and
    the derived-property case was already the one that mis-read its own line numbers once.

.NOTES
    Exit codes (CLAUDE.md Rule 7):
      0  every test passed.
      1  at least one test failed.
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\utils\filedo-cli.ps1')

$script:pass = 0
$script:fail = 0

function Test-Case([string]$Name, [scriptblock]$Body) {
    try {
        & $Body
        $script:pass++
        Write-Host "  PASS  $Name" -ForegroundColor Green
    }
    catch {
        $script:fail++
        Write-Host "  FAIL  $Name - $($_.Exception.Message)" -ForegroundColor Red
    }
}

function Assert-Equal($Expected, $Actual, [string]$What) {
    if ($Expected -ne $Actual) { throw "$What - expected: $Expected | actual: $Actual" }
}

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$gate = Join-Path $repoRoot 'scripts/quality/assert-credential-encryption.ps1'
$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") { "$env:ProgramFiles\PowerShell\7\pwsh.exe" } else { 'pwsh' }

$fixtureRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("credential-encryption-fixture-{0}" -f $PID)
$dbDir = Join-Path $fixtureRoot 'app_v2/src/main/java/com/sza/fastmediasorter/data/local/db'
$uiDir = Join-Path $fixtureRoot 'app_v2/src/main/java/com/sza/fastmediasorter/ui/network'
$domainDir = Join-Path $fixtureRoot 'app_v2/src/main/java/com/sza/fastmediasorter/domain/repository'
$baseline = Join-Path $fixtureRoot 'baseline.txt'

# The scoped path refuses a tree whose HEAD cannot be resolved (exit 2, CHECK-VERDICT rule 2.12), so the
# fixture is a repository holding one empty commit: every fixture file is absent from HEAD, hence wholly new.
function Initialize-FixtureRepo {
    & git -C $fixtureRoot init --quiet 2>$null | Out-Null
    & git -C $fixtureRoot -c user.name=fixture -c user.email=fixture@example.invalid -c commit.gpgsign=false commit --quiet --allow-empty -m fixture 2>$null | Out-Null
}

function Reset-Fixture {
    if (Test-FmsFileDoPath -LiteralPath $fixtureRoot) { Remove-FmsFileDoItem -Path $fixtureRoot -Permanent }
    New-FmsFileDoItem -ItemType Directory -Path $dbDir -Force | Out-Null
    New-FmsFileDoItem -ItemType Directory -Path $uiDir -Force | Out-Null
    New-FmsFileDoItem -ItemType Directory -Path $domainDir -Force | Out-Null
    Initialize-FixtureRepo
    Set-FmsFileDoContent -LiteralPath $baseline -Value '0' -Encoding UTF8
}

function Set-Entity([string]$Directory, [string[]]$Body) {
    Set-FmsFileDoContent -LiteralPath (Join-Path $Directory 'SampleEntity.kt') -Value $Body -Encoding UTF8
}

function Invoke-Gate {
    $output = & $pwshExe -NoProfile -NonInteractive -File $gate -Gate -RepoRoot $fixtureRoot -BaselinePath $baseline 2>&1 | Out-String
    return [pscustomobject]@{ ExitCode = [int]$LASTEXITCODE; Output = $output }
}

# The -ChangedFiles path is a SECOND verdict path, not a cheaper spelling of the first: it compares
# each changed file against its HEAD copy instead of counting the tree. It reached the closure
# untested once and crashed there, so it has its own cases below.
function Invoke-Scoped([string]$Changed) {
    $output = & $pwshExe -NoProfile -NonInteractive -File $gate -Gate -RepoRoot $fixtureRoot -BaselinePath $baseline -ChangedFiles $Changed 2>&1 | Out-String
    return [pscustomobject]@{ ExitCode = [int]$LASTEXITCODE; Output = $output }
}

try {
    Test-Case 'a plain String password column is a finding' {
        Reset-Fixture
        Set-Entity $dbDir @(
            '@Entity(tableName = "sample")',
            'data class SampleEntity(',
            '    @PrimaryKey val id: Long = 0,',
            '    val password: String',
            ')'
        )
        $r = Invoke-Gate
        Assert-Equal 1 $r.ExitCode "plaintext column verdict - output: $($r.Output)"
    }

    Test-Case 'a ciphertext-named column passes' {
        Reset-Fixture
        Set-Entity $dbDir @(
            '@Entity(tableName = "sample")',
            'data class SampleEntity(',
            '    @PrimaryKey val id: Long = 0,',
            '    val encryptedPassword: String',
            ')'
        )
        $r = Invoke-Gate
        Assert-Equal 0 $r.ExitCode "ciphertext column verdict - output: $($r.Output)"
    }

    Test-Case 'a derived get() property is not a stored column' {
        Reset-Fixture
        Set-Entity $dbDir @(
            '@Entity(tableName = "sample")',
            'data class SampleEntity(',
            '    @PrimaryKey val id: Long = 0,',
            '    val encryptedPassword: String',
            ') {',
            '    @get:Ignore',
            '    val password: String',
            '        get() = CryptoHelper.decrypt(encryptedPassword).orEmpty()',
            '}'
        )
        $r = Invoke-Gate
        Assert-Equal 0 $r.ExitCode "derived property verdict - output: $($r.Output)"
    }

    Test-Case 'a credential id is not a credential' {
        Reset-Fixture
        Set-Entity $dbDir @(
            '@Entity(tableName = "sample")',
            'data class SampleEntity(',
            '    @PrimaryKey val id: Long = 0,',
            '    val credentialsId: String',
            ')'
        )
        $r = Invoke-Gate
        Assert-Equal 0 $r.ExitCode "identifier verdict - output: $($r.Output)"
    }

    Test-Case 'the same field in a view model is out of scope' {
        Reset-Fixture
        Set-FmsFileDoContent -LiteralPath (Join-Path $uiDir 'NetworkFormState.kt') -Encoding UTF8 -Value @(
            'data class NetworkFormState(',
            '    val password: String = ""',
            ')'
        )
        $r = Invoke-Gate
        Assert-Equal 0 $r.ExitCode "out-of-scope verdict - output: $($r.Output)"
    }

    Test-Case 'an entity declared outside the persistence tree is still judged' {
        Reset-Fixture
        Set-FmsFileDoContent -LiteralPath (Join-Path $uiDir 'StrayEntity.kt') -Encoding UTF8 -Value @(
            '@Entity(tableName = "stray")',
            'data class StrayEntity(',
            '    val apiKey: String',
            ')'
        )
        $r = Invoke-Gate
        Assert-Equal 1 $r.ExitCode "stray entity verdict - output: $($r.Output)"
    }

    Test-Case 'a Store interface in the domain layer is judged by no file-name suffix' {
        Reset-Fixture
        Set-FmsFileDoContent -LiteralPath (Join-Path $domainDir 'SecretStore.kt') -Encoding UTF8 -Value @(
            'interface SecretStore {',
            '    data class StoredPair(val user: String, val password: String?)',
            '}'
        )
        $r = Invoke-Gate
        Assert-Equal 0 $r.ExitCode "domain store verdict - output: $($r.Output)"
    }

    Test-Case 'an entity declared in the domain layer is still judged' {
        Reset-Fixture
        Set-FmsFileDoContent -LiteralPath (Join-Path $domainDir 'DomainEntity.kt') -Encoding UTF8 -Value @(
            '@Entity(tableName = "domain_stray")',
            'data class DomainEntity(',
            '    val apiKey: String',
            ')'
        )
        $r = Invoke-Gate
        Assert-Equal 1 $r.ExitCode "domain entity verdict - output: $($r.Output)"
    }

    Test-Case 'a baseline at the current count suppresses the existing finding' {
        Reset-Fixture
        Set-FmsFileDoContent -LiteralPath $baseline -Value '1' -Encoding UTF8
        Set-Entity $dbDir @(
            '@Entity(tableName = "sample")',
            'data class SampleEntity(',
            '    val password: String',
            ')'
        )
        $r = Invoke-Gate
        Assert-Equal 0 $r.ExitCode "baselined verdict - output: $($r.Output)"
    }

    Test-Case 'one more finding than the baseline still fails' {
        Reset-Fixture
        Set-FmsFileDoContent -LiteralPath $baseline -Value '1' -Encoding UTF8
        Set-Entity $dbDir @(
            '@Entity(tableName = "sample")',
            'data class SampleEntity(',
            '    val password: String,',
            '    val refreshToken: String',
            ')'
        )
        $r = Invoke-Gate
        Assert-Equal 1 $r.ExitCode "growth verdict - output: $($r.Output)"
    }

    Test-Case 'the changed-set path counts a new occurrence' {
        Reset-Fixture
        Set-Entity $dbDir @(
            '@Entity(tableName = "sample")',
            'data class SampleEntity(val password: String)'
        )
        $r = Invoke-Scoped 'app_v2/src/main/java/com/sza/fastmediasorter/data/local/db/SampleEntity.kt'
        Assert-Equal 1 $r.ExitCode "scoped growth verdict - output: $($r.Output)"
    }

    Test-Case 'the changed-set path survives a changed file with no finding' {
        Reset-Fixture
        Set-Entity $dbDir @(
            '@Entity(tableName = "sample")',
            'data class SampleEntity(val encryptedPassword: String)'
        )
        $r = Invoke-Scoped 'app_v2/src/main/java/com/sza/fastmediasorter/data/local/db/SampleEntity.kt'
        Assert-Equal 0 $r.ExitCode "scoped clean verdict - output: $($r.Output)"
    }
}
finally {
    Remove-FmsFileDoItem -Path $fixtureRoot -Permanent -IgnoreErrors
}

Write-Host "AssertCredentialEncryption.Tests: $(if ($script:fail -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:pass + $script:fail) skipped=0)"
if ($script:fail -gt 0) { exit 1 }
exit 0
