# Typo + Lint + Activity Checks Runner
# Usage:
#   .\scripts\utils\check-typo-lint.ps1
#   .\scripts\utils\check-typo-lint.ps1 -SkipTypo
#   .\scripts\utils\check-typo-lint.ps1 -SkipLint -FailOnActivityWarnings

param(
    [switch]$SkipTypo,
    [switch]$SkipLint,
    [switch]$SkipActivityChecks,
    [switch]$FailOnActivityWarnings,
    [ValidateSet("auto", "typos", "cspell")]
    [string]$TypoTool = "auto",
    [string]$LintTask = ":app_v2:lintStandardDebug"
)

$fmsGuard = "$PSScriptRoot/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; Set-Alias -Name Find-FmsFileDoProgram -Value Get-Command }

$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot 'filedo-cli.ps1')

$scriptPath = Split-Path -Parent $MyInvocation.MyCommand.Path
$utilsPath = $scriptPath
$scriptsPath = Split-Path -Parent $utilsPath
$projectRoot = Split-Path -Parent $scriptsPath
$tempDir = Join-Path $projectRoot "temp"
. (Join-Path $projectRoot "scripts/utils/agent-lock.ps1")
# The global scan below walks the repository root, which contains nested agent worktrees - full
# copies of this repository. Same rule, same definition as the three repo-wide quality gates.
. (Join-Path $projectRoot "scripts/quality/lib/nested-worktrees.ps1")
$nestedWorktrees = Get-NestedWorktreeRelativePath -RepoRoot $projectRoot

if (-not (Test-FmsFileDoPath $tempDir)) {
    New-FmsFileDoItem -ItemType Directory -Path $tempDir | Out-Null
}

$timestamp = Get-Date -Format "yyyyMMdd-HHmmss"
$reportPath = Join-Path $tempDir "lint-typo-activity-$timestamp.log"

function Write-Section {
    param([string]$Title)
    Write-Host ""
    Write-Host "========================================" -ForegroundColor Cyan
    Write-Host " $Title" -ForegroundColor Cyan
    Write-Host "========================================" -ForegroundColor Cyan
}

function Write-Report {
    param([string]$Line)
    Add-FmsFileDoText -Path $reportPath -Value $Line
}

function Resolve-TypoTool {
    param([string]$Requested)

    if ($Requested -eq "typos" -or $Requested -eq "cspell") {
        return $Requested
    }

    if (Find-FmsFileDoProgram typos -ErrorAction SilentlyContinue) {
        return "typos"
    }

    if (Find-FmsFileDoProgram cspell -ErrorAction SilentlyContinue) {
        return "cspell"
    }

    return "none"
}

$typoExitCode = 0
$lintExitCode = 0
$activityWarnings = 0
# S1656: "no typo tool installed" used to leave the summary saying `Typo exit code: 0`, which reads
# as a pass. A stage that did not run must not look like a stage that found nothing.
$typoStatus = "not run"

Write-Report "FastMediaSorter v2 - Typo/Lint/Activity report"
Write-Report "Generated: $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')"
Write-Report "Project root: $projectRoot"

Push-Location $projectRoot
try {
    if (-not $SkipTypo) {
        Write-Section "TYPO CHECK"
        $resolvedTool = Resolve-TypoTool -Requested $TypoTool
        Write-Report "Typo tool: $resolvedTool"

        switch ($resolvedTool) {
            "typos" {
                Write-Host "Running typos..." -ForegroundColor Yellow
                & typos app_v2 scripts docs
                $typoExitCode = $LASTEXITCODE
            }
            "cspell" {
                Write-Host "Running cspell..." -ForegroundColor Yellow
                & cspell "app_v2/src/main/**/*.{kt,kts,xml,md}" "scripts/**/*.{ps1,md}" "docs/**/*.md"
                $typoExitCode = $LASTEXITCODE
            }
            default {
                Write-Host "No typo tool found (typos/cspell) - the typo stage did NOT run." -ForegroundColor DarkYellow
                Write-Host "  Install one to make this stage mean something: cargo install typos-cli" -ForegroundColor DarkYellow
                Write-Report "Typo check SKIPPED: no typos/cspell command found"
                $typoExitCode = 0
                $typoStatus = "SKIPPED - no typos/cspell on PATH"
            }
        }

        if ($resolvedTool -ne "none") {
            if ($typoExitCode -ne 0) {
                Write-Host "Typo check failed with exit code: $typoExitCode" -ForegroundColor Red
                Write-Report "Typo check: FAILED ($typoExitCode)"
                $typoStatus = "FAILED ($typoExitCode) via $resolvedTool"
            }
            else {
                Write-Host "Typo check completed." -ForegroundColor Green
                Write-Report "Typo check: OK"
                $typoStatus = "OK via $resolvedTool"
            }
        }
    }

    if (-not $SkipLint) {
        Write-Section "GRADLE LINT"
        Write-Host "Running .\\gradlew.bat $LintTask ..." -ForegroundColor Yellow
        # S2170: derive the domain from the task the caller already named (S2109 ADR-1) rather than
        # pinning the phone. -LintTask is free-form, so a wear lint task would otherwise hold the
        # phone domain it never builds - and a task naming no module cannot be narrowed at all.
        $lintDomains = if ($LintTask -match 'wear') { @('Build.Wear') } else { @('Build.Phone') }
        Enter-BuildLockOrExit -Reason "check-typo-lint.ps1 ($LintTask)" -Domain $lintDomains
        try {
            & .\gradlew.bat $LintTask
            $lintExitCode = $LASTEXITCODE
        }
        finally {
            Exit-AgentLock -Name 'Build' -Domains $lintDomains
        }

        if ($lintExitCode -ne 0) {
            Write-Host "Gradle lint failed with exit code: $lintExitCode" -ForegroundColor Red
            Write-Report "Gradle lint: FAILED ($lintExitCode)"
        }
        else {
            Write-Host "Gradle lint completed." -ForegroundColor Green
            Write-Report "Gradle lint: OK"
        }
    }

    if (-not $SkipActivityChecks) {
        Write-Section "ACTIVITY CHECKS"

        $activityFiles = Get-FmsFileDoChildItem -Path "app_v2/src/main/java" -Recurse -Filter "*Activity.kt" -File

        if (-not $activityFiles -or $activityFiles.Count -eq 0) {
            Write-Host "No Activity files found." -ForegroundColor DarkYellow
            Write-Report "Activity checks: no files found"
        }
        else {
            Write-Host "Found $($activityFiles.Count) Activity files" -ForegroundColor Yellow
            Write-Report "Activity files count: $($activityFiles.Count)"

            foreach ($file in $activityFiles) {
                $relativePath = $file.FullName.Replace($projectRoot + "\\", "")
                $lines = Get-FmsFileDoContent -Path $file.FullName
                $lineCount = $lines.Count

                $fileWarnings = @()

                if ($lineCount -gt 2000) {
                    $fileWarnings += "File exceeds 2000 lines ($lineCount)"
                }

                $lineNumber = 0
                foreach ($line in $lines) {
                    $lineNumber++
                    if ($line -match "\bLog\.d\(") {
                        $fileWarnings += "Line ${lineNumber}: forbidden Log.d()"
                    }
                    if ($line -match "\bprintln\(") {
                        $fileWarnings += "Line ${lineNumber}: println() found"
                    }
                }

                if ($fileWarnings.Count -gt 0) {
                    $activityWarnings += $fileWarnings.Count
                    Write-Host "WARN: $relativePath" -ForegroundColor DarkYellow
                    Write-Report "WARN: $relativePath"
                    foreach ($warning in $fileWarnings) {
                        Write-Host "  - $warning" -ForegroundColor DarkYellow
                        Write-Report "  - $warning"
                    }
                }
                else {
                    Write-Report "OK: $relativePath"
                }
            }

            Write-Host "Activity checks warnings: $activityWarnings" -ForegroundColor Yellow
            Write-Report "Activity checks warnings total: $activityWarnings"
        }
    }

    if (-not $SkipActivityChecks) {
        Write-Section "GLOBAL CODE QUALITY CHECKS"
        
        $excludePaths = @("build", "temp", "V1", "v2_6", "spec_v2", "dev", ".git", ".gradle", ".idea")
        # Script scope, not local: a Where-Object scriptblock runs in a child scope, so a bare
        # $worktreeSkipped++ would increment a copy and always report zero.
        $script:worktreeSkipped = 0
        $allCodeFiles = Get-FmsFileDoChildItem -Path "." -Recurse -Include "*.kt", "*.java" -File | Where-Object {
            $path = $_.FullName.Replace($projectRoot, "")
            # Checked before $excludePaths because a nested worktree carries a full app_v2/src of
            # its own: without this every source file is counted twice and the forbidden-pattern
            # totals below silently double.
            $rel = $_.FullName.Substring($projectRoot.Length).TrimStart('\', '/')
            if (Test-InNestedWorktree -RelativePath $rel -Prefixes $nestedWorktrees) {
                $script:worktreeSkipped++
                return $false
            }
            $isExcluded = $false
            foreach ($ex in $excludePaths) {
                if ($path -match "\\$ex\\") {
                    $isExcluded = $true
                    break
                }
            }
            -not $isExcluded
        }

        $worktreeNotice = Get-NestedWorktreeSkipNotice -SkippedFileCount $script:worktreeSkipped -Prefixes $nestedWorktrees
        if ($worktreeNotice) { Write-Host "check-typo-lint: $worktreeNotice" -ForegroundColor DarkGray }

        Write-Host "Scanning $($allCodeFiles.Count) code files for forbidden patterns..." -ForegroundColor Yellow
        Write-Report "Global code scan: $($allCodeFiles.Count) files"

        $globalWarnings = 0
        foreach ($file in $allCodeFiles) {
            $relativePath = $file.FullName.Replace($projectRoot + "\\", "")
            $lines = Get-FmsFileDoContent -Path $file.FullName
            
            $fileWarnings = @()
            $lineNumber = 0
            foreach ($line in $lines) {
                $lineNumber++
                # Check for Log.d/v/i/e/w
                if ($line -match "\bLog\.(d|v|i|e|w)\(") {
                    $fileWarnings += "Line ${lineNumber}: forbidden $($matches[0]) (use Timber)"
                }
                # Check for println()
                if ($line -match "\bprintln\(") {
                    $fileWarnings += "Line ${lineNumber}: forbidden println()"
                }
            }

            if ($fileWarnings.Count -gt 0) {
                $globalWarnings += $fileWarnings.Count
                Write-Host "WARN: $relativePath" -ForegroundColor DarkYellow
                Write-Report "WARN: $relativePath"
                foreach ($warning in $fileWarnings) {
                    Write-Host "  - $warning" -ForegroundColor DarkYellow
                    Write-Report "  - $warning"
                }
            }
        }
        
        $activityWarnings += $globalWarnings
        Write-Host "Global code warnings: $globalWarnings" -ForegroundColor Yellow
        Write-Report "Global code warnings total: $globalWarnings"
    }
}
finally {
    Pop-Location
}

Write-Section "SUMMARY"
Write-Host "Report: $reportPath" -ForegroundColor DarkGray
Write-Host "Typo stage: $typoStatus" -ForegroundColor Gray
Write-Host "Lint exit code: $lintExitCode" -ForegroundColor Gray
Write-Host "Code quality warnings (Total): $activityWarnings" -ForegroundColor Gray

$exitCode = 0

if ($typoExitCode -ne 0) {
    $exitCode = $typoExitCode
}

if ($lintExitCode -ne 0) {
    $exitCode = $lintExitCode
}

if ($FailOnActivityWarnings -and $activityWarnings -gt 0) {
    Write-Host "Failing due to Code quality warnings (-FailOnActivityWarnings)." -ForegroundColor Red
    $exitCode = 2
}

if ($exitCode -eq 0) {
    Write-Host "Checks completed successfully." -ForegroundColor Green
}
else {
    Write-Host "Checks finished with errors. Exit code: $exitCode" -ForegroundColor Red
}

exit $exitCode
