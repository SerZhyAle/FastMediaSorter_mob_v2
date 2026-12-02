<#
.SYNOPSIS
Commit every change of the working tree and push the checked-out branch.

.DESCRIPTION
Stages the whole tree, commits it and pushes the current branch to origin. The first failed git step stops the
run, so a refused commit or push is never reported as success.

.PARAMETER Message
Commit message. Defaults to a yyMMddHHmm timestamp.

.PARAMETER NoPush
Commit only, do not push.

.EXAMPLE
.\a.ps1 c

.NOTES
Exit codes:
  0 - committed (and pushed unless -NoPush), or there was nothing to commit.
  1 - a git step failed; the message names the step.
#>

param(
    [string]$Message,
    [switch]$NoPush
)

function Assert-GitStep {
    param([string]$Step, [string]$State)
    if ($LASTEXITCODE -ne 0) {
        Write-Host "git $Step failed (exit $LASTEXITCODE). $State"
        exit 1
    }
}

# Auto-generate commit message if not provided
if ([string]::IsNullOrWhiteSpace($Message)) {
    $Message = Get-Date -Format "yyMMddHHmm"
}

# Add all changes
Write-Host "Adding all changes..."
git add .
Assert-GitStep -Step "add" -State "Nothing was committed."

# Check if there are changes to commit
$status = git status --porcelain
Assert-GitStep -Step "status" -State "Nothing was committed."
if (-not $status) {
    Write-Host "No changes to commit. Exiting."
    exit 0
}

# Commit with the message
Write-Host "Committing with message: $Message"
git commit -m $Message
Assert-GitStep -Step "commit" -State "Nothing was committed or pushed."

if ($NoPush) {
    Write-Host "Commit completed without push."
    exit 0
}

# Push to the current branch
Write-Host "Pushing to remote..."
$currentBranch = git rev-parse --abbrev-ref HEAD
Assert-GitStep -Step "rev-parse" -State "The commit exists locally and was not pushed."
git push --set-upstream origin $currentBranch
Assert-GitStep -Step "push" -State "The commit exists locally and was not pushed."

Write-Host "Commit and push completed successfully."
exit 0
