# Run-Tests.ps1 (S1363) - regression suite proving the swallowed-cancellation gate actually fires.
#
# The predicate is multi-step (chain walk + coroutine-context walk + helper recognition), so it
# has three independent places it can lie, and a gate that has only ever been seen green proves
# nothing (S1244/S1070/S1347 lesson). Both cures are load-bearing: the first draft of this rule
# knew only the `catch (e: CancellationException)` arm and reported 24 false positives against
# files that cure the same defect with core/util/CoroutineExt.kt's helper instead.
#
# Unit level only: Measure-SwallowedCancellationText is called directly on synthetic strings.
# Hermetic, no file I/O, no CODE.LOCK needed. Plus a live regression asserting the real
# app_v2/src/main tree stays at or under the committed baseline.
#
# Usage:  pwsh -NoProfile -File scripts/quality/assert-swallowed-cancellation.tests/Run-Tests.ps1
#
# Exit codes:
#   0   all cases pass.
#   1   at least one case failed.
#   2   could not verify - the baseline file is missing.

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..' '..')).Path
. (Join-Path $repoRoot 'scripts/quality/lib/source-matchers.ps1')

$script:pass = 0
$script:fail = 0

function Assert-That([string]$name, [bool]$ok, [string]$detail) {
    if ($ok) {
        Write-Host "  PASS  $name" -ForegroundColor Green
        $script:pass++
    } else {
        Write-Host "  FAIL  $name -> $detail" -ForegroundColor Red
        $script:fail++
    }
}

Write-Host 'Unit level: Measure-SwallowedCancellationText branch coverage' -ForegroundColor Yellow

$suspendBroad = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: Exception) {
            Timber.e(e, "failed")
        }
    }
}
'@
Assert-That 'U1 broad catch in a suspend fun -> 1' `
    ((Measure-SwallowedCancellationText $suspendBroad) -eq 1) "expected 1, got $(Measure-SwallowedCancellationText $suspendBroad)"

$blockingBroad = @'
class Foo {
    fun parse() {
        try {
            decode()
        } catch (e: Exception) {
            Timber.e(e, "failed")
        }
    }
}
'@
Assert-That 'U2 broad catch in a blocking fun -> 0' `
    ((Measure-SwallowedCancellationText $blockingBroad) -eq 0) "expected 0, got $(Measure-SwallowedCancellationText $blockingBroad)"

$curedByArm = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "failed")
        }
    }
}
'@
Assert-That 'U3 chain with a CancellationException arm -> 0' `
    ((Measure-SwallowedCancellationText $curedByArm) -eq 0) "expected 0, got $(Measure-SwallowedCancellationText $curedByArm)"

$curedByHelper = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "failed")
        }
    }
}
'@
Assert-That 'U4 block opening with rethrowIfCancellation() -> 0' `
    ((Measure-SwallowedCancellationText $curedByHelper) -eq 0) "expected 0, got $(Measure-SwallowedCancellationText $curedByHelper)"

# The helper's KDoc requires it to be the FIRST statement. Anything before it has already run
# error-path work (a log line, a toast, a failure result) on what was only a cancellation.
$helperTooLate = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: Exception) {
            Timber.e(e, "failed")
            e.rethrowIfCancellation()
        }
    }
}
'@
Assert-That 'U5 helper called after a statement -> 1' `
    ((Measure-SwallowedCancellationText $helperTooLate) -eq 1) "expected 1, got $(Measure-SwallowedCancellationText $helperTooLate)"

$builderLambda = @'
class Foo {
    fun start() {
        scope.launch {
            try {
                fetch()
            } catch (e: Exception) {
                Timber.e(e, "failed")
            }
        }
    }
}
'@
Assert-That 'U6 broad catch inside launch {} of a non-suspend fun -> 1' `
    ((Measure-SwallowedCancellationText $builderLambda) -eq 1) "expected 1, got $(Measure-SwallowedCancellationText $builderLambda)"

$withContextBody = @'
class Foo {
    override suspend fun listFiles(): Result {
        return withContext(Dispatchers.IO) {
            try {
                request()
            } catch (e: Exception) {
                Result.Error(e)
            }
        }
    }
}
'@
Assert-That 'U7 broad catch inside withContext {} -> 1' `
    ((Measure-SwallowedCancellationText $withContextBody) -eq 1) "expected 1, got $(Measure-SwallowedCancellationText $withContextBody)"

# One cure at the head of the chain covers every broad arm below it, so a chain that also
# catches Throwable must still count as a single fixed site, not two outstanding ones.
$throwableTail = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "failed")
        } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) {
            Timber.e(t, "escaped")
        }
    }
}
'@
Assert-That 'U8 Exception + Throwable arms under one cure -> 0' `
    ((Measure-SwallowedCancellationText $throwableTail) -eq 0) "expected 0, got $(Measure-SwallowedCancellationText $throwableTail)"

$uncuredThrowable = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: Exception) {
            Timber.e(e, "failed")
        } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) {
            Timber.e(t, "escaped")
        }
    }
}
'@
Assert-That 'U9 uncured Exception + Throwable arms -> 2' `
    ((Measure-SwallowedCancellationText $uncuredThrowable) -eq 2) "expected 2, got $(Measure-SwallowedCancellationText $uncuredThrowable)"

$singleLine = @'
class Foo {
    suspend fun load() {
        try { fetch() }
        catch (e: Exception) { Timber.e(e, "failed") }
    }
}
'@
Assert-That 'U10 single-line try/catch in a suspend fun -> 1' `
    ((Measure-SwallowedCancellationText $singleLine) -eq 1) "expected 1, got $(Measure-SwallowedCancellationText $singleLine)"

$narrowCatch = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: IOException) {
            Timber.e(e, "failed")
        }
    }
}
'@
Assert-That 'U11 narrow catch -> 0' `
    ((Measure-SwallowedCancellationText $narrowCatch) -eq 0) "expected 0, got $(Measure-SwallowedCancellationText $narrowCatch)"

Assert-That 'U12 empty text -> 0' ((Measure-SwallowedCancellationText '') -eq 0) 'expected 0'

# S1889: kotlinx.coroutines.CancellationException is a typealias for java.util.concurrent's, which
# extends IllegalStateException. An arm naming a supertype swallows cancellation without ever naming
# it, and the shipped defect was U14's shape - a live guard rendered unreachable by the arm above it.
# This rule read that file as clean for as long as both existed, so these cases exist to prove the
# widened predicate fires rather than merely staying green.
$supertypeAlone = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: IllegalStateException) {
            Timber.e(e, "failed")
        }
    }
}
'@
Assert-That 'U13 lone IllegalStateException arm in a suspend fun -> 1' `
    ((Measure-SwallowedCancellationText $supertypeAlone) -eq 1) "expected 1, got $(Measure-SwallowedCancellationText $supertypeAlone)"

$guardBehindSupertype = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: IllegalStateException) {
            Timber.e(e, "failed")
            emptyList()
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "failed")
            emptyList()
        }
    }
}
'@
Assert-That 'U14 cured broad arm behind an uncured supertype arm -> 1' `
    ((Measure-SwallowedCancellationText $guardBehindSupertype) -eq 1) "expected 1, got $(Measure-SwallowedCancellationText $guardBehindSupertype)"

$supertypeCuredAtHead = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            Timber.e(e, "failed")
        } catch (e: Exception) {
            Timber.e(e, "failed")
        }
    }
}
'@
Assert-That 'U15 supertype and broad arms under one head cure -> 0' `
    ((Measure-SwallowedCancellationText $supertypeCuredAtHead) -eq 0) "expected 0, got $(Measure-SwallowedCancellationText $supertypeCuredAtHead)"

$supertypeBlocking = @'
class Foo {
    fun parse() {
        try {
            decode()
        } catch (e: IllegalStateException) {
            Timber.e(e, "failed")
        }
    }
}
'@
Assert-That 'U16 supertype arm in a blocking fun -> 0' `
    ((Measure-SwallowedCancellationText $supertypeBlocking) -eq 0) "expected 0, got $(Measure-SwallowedCancellationText $supertypeBlocking)"

$runtimeInCoroutine = @'
class Foo {
    suspend fun load() = withContext(Dispatchers.IO) {
        try {
            fetch()
        } catch (exception: RuntimeException) {
            Timber.e(exception, "failed")
        }
    }
}
'@
Assert-That 'U17 RuntimeException arm inside withContext {} -> 1' `
    ((Measure-SwallowedCancellationText $runtimeInCoroutine) -eq 1) "expected 1, got $(Measure-SwallowedCancellationText $runtimeInCoroutine)"

$supertypeCuredByHelper = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: IllegalStateException) {
            e.rethrowIfCancellation()
            Timber.e(e, "failed")
        }
    }
}
'@
Assert-That 'U18 supertype arm opening with rethrowIfCancellation() -> 0' `
    ((Measure-SwallowedCancellationText $supertypeCuredByHelper) -eq 0) "expected 0, got $(Measure-SwallowedCancellationText $supertypeCuredByHelper)"

# S2104: the cure is a FAMILY, not one name. `<verb>UnlessCancellation` members re-throw and then log
# at their own level, so the matcher recognises them by name shape - U19 fails the moment someone
# narrows the pattern back to a literal enumeration, which is what left two cured sites counted.
$curedByWarnHelper = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: Exception) {
            e.warnUnlessCancellation("failed")
        }
    }
}
'@
Assert-That 'U19 block opening with warnUnlessCancellation() -> 0' `
    ((Measure-SwallowedCancellationText $curedByWarnHelper) -eq 0) "expected 0, got $(Measure-SwallowedCancellationText $curedByWarnHelper)"

# Widening the pattern must not widen the position rule with it: a family member reached only after
# a log line has already run error-path work on a cancellation, which is the defect, not the cure.
$warnHelperTooLate = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: Exception) {
            Timber.w(e, "failed")
            e.warnUnlessCancellation("failed")
        }
    }
}
'@
Assert-That 'U20 family member called after a statement -> 1' `
    ((Measure-SwallowedCancellationText $warnHelperTooLate) -eq 1) "expected 1, got $(Measure-SwallowedCancellationText $warnHelperTooLate)"

# S2104: a one-line block keeps its first statement on the catch line, and the first-statement scan
# used to start at the NEXT line - so it read the closing brace and called a cured site a violation.
# Fitting the guard on one line is the reason the helper family exists, so this is the common shape,
# not an exotic one: U21 is the case that survived a whole subsystem drain uncounted.
$curedOnOneLine = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: Exception) { e.warnUnlessCancellation("failed") }
    }
}
'@
Assert-That 'U21 one-line block cured on the catch line -> 0' `
    ((Measure-SwallowedCancellationText $curedOnOneLine) -eq 0) "expected 0, got $(Measure-SwallowedCancellationText $curedOnOneLine)"

# The inline seed must not swallow the uncured one-liner with it: U10 already pins the plain-log
# shape, and this pins the annotated arm, whose own parentheses are why the brace is found by
# paren-depth rather than by the first `{` on the line.
$annotatedOneLine = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) { t.rethrowIfCancellation() }
    }
}
'@
Assert-That 'U22 annotated one-line arm cured on the catch line -> 0' `
    ((Measure-SwallowedCancellationText $annotatedOneLine) -eq 0) "expected 0, got $(Measure-SwallowedCancellationText $annotatedOneLine)"

# An empty one-line block is still a violation - the inline seed reads `}`, which is no cure.
$emptyOneLine = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: Exception) { }
    }
}
'@
Assert-That 'U23 empty one-line block -> 1' `
    ((Measure-SwallowedCancellationText $emptyOneLine) -eq 1) "expected 1, got $(Measure-SwallowedCancellationText $emptyOneLine)"

# S3915: the try sits on the declaration line of an expression-body function, so the enclosing
# `fun` shares the try's indent and the indent walk alone never reaches it.
$exprBodyMultiLine = @'
class Foo {
    private suspend fun open(
        url: String,
        retries: Int,
    ): Result = try {
        fetch(url)
    } catch (error: Throwable) {
        map(error)
    }
}
'@
Assert-That 'U24 expression-body suspend fun, multi-line signature -> 1' `
    ((Measure-SwallowedCancellationText $exprBodyMultiLine) -eq 1) "expected 1, got $(Measure-SwallowedCancellationText $exprBodyMultiLine)"

$exprBodyOneLine = @'
class Foo {
    suspend fun open(url: String): Result = try {
        fetch(url)
    } catch (e: Exception) {
        map(e)
    }
}
'@
Assert-That 'U25 expression-body suspend fun, one-line signature -> 1' `
    ((Measure-SwallowedCancellationText $exprBodyOneLine) -eq 1) "expected 1, got $(Measure-SwallowedCancellationText $exprBodyOneLine)"

$exprBodyBlocking = @'
class Foo {
    private fun parse(
        raw: String,
    ): Result = try {
        decode(raw)
    } catch (e: Exception) {
        map(e)
    }
}
'@
Assert-That 'U26 expression-body blocking fun, multi-line signature -> 0' `
    ((Measure-SwallowedCancellationText $exprBodyBlocking) -eq 0) "expected 0, got $(Measure-SwallowedCancellationText $exprBodyBlocking)"

Write-Host ''
Write-Host 'Unit level: Measure-ShadowedTimeoutCatchText (S3743)' -ForegroundColor Yellow

$timeoutBelowCancel = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: CancellationException) {
            throw e
        } catch (e: TimeoutCancellationException) {
            onTimeout()
        }
    }
}
'@
Assert-That 'T1 timeout arm below a CancellationException arm -> 1' `
    ((Measure-ShadowedTimeoutCatchText $timeoutBelowCancel) -eq 1) "expected 1, got $(Measure-ShadowedTimeoutCatchText $timeoutBelowCancel)"

$qualifiedBelowBroad = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: kotlin.Exception) {
            Timber.e(e)
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            onTimeout()
        }
    }
}
'@
Assert-That 'T2 qualified timeout arm below a broad arm -> 1' `
    ((Measure-ShadowedTimeoutCatchText $qualifiedBelowBroad) -eq 1) "expected 1, got $(Measure-ShadowedTimeoutCatchText $qualifiedBelowBroad)"

$belowSupertype = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: IllegalStateException) {
            Timber.e(e)
        } catch (e: TimeoutCancellationException) {
            onTimeout()
        }
    }
}
'@
Assert-That 'T3 timeout arm below an IllegalStateException arm -> 1' `
    ((Measure-ShadowedTimeoutCatchText $belowSupertype) -eq 1) "expected 1, got $(Measure-ShadowedTimeoutCatchText $belowSupertype)"

$timeoutFirst = @'
class Foo {
    suspend fun load() {
        try {
            fetch()
        } catch (e: TimeoutCancellationException) {
            onTimeout()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e)
        }
    }
}
'@
Assert-That 'T4 timeout arm first in the chain -> 0' `
    ((Measure-ShadowedTimeoutCatchText $timeoutFirst) -eq 0) "expected 0, got $(Measure-ShadowedTimeoutCatchText $timeoutFirst)"

# The broad arm belongs to an inner try at a deeper indent, so it does not precede the outer timeout arm.
$nestedInner = @'
class Foo {
    suspend fun load() {
        try {
            try {
                fetch()
            } catch (e: Exception) {
                Timber.e(e)
            }
        } catch (e: TimeoutCancellationException) {
            onTimeout()
        }
    }
}
'@
Assert-That 'T5 broad arm of a nested inner try -> 0' `
    ((Measure-ShadowedTimeoutCatchText $nestedInner) -eq 0) "expected 0, got $(Measure-ShadowedTimeoutCatchText $nestedInner)"

# A previous chain at the same indent ends at this chain's own `try {`, so its arms never count.
$previousChain = @'
class Foo {
    suspend fun load() {
        try {
            first()
        } catch (e: Exception) {
            Timber.e(e)
        }
        try {
            second()
        } catch (e: TimeoutCancellationException) {
            onTimeout()
        }
    }
}
'@
Assert-That 'T6 broad arm of an earlier chain at the same indent -> 0' `
    ((Measure-ShadowedTimeoutCatchText $previousChain) -eq 0) "expected 0, got $(Measure-ShadowedTimeoutCatchText $previousChain)"

Write-Host ''
Write-Host 'Unit level: Measure-RunCatchingOverSuspendText (S3756)' -ForegroundColor Yellow

function Assert-RunCatchingCount([string]$name, [string]$text, [int]$expected) {
    $actual = Measure-RunCatchingOverSuspendText $text
    Assert-That $name ($actual -eq $expected) "expected $expected, got $actual"
}

Assert-RunCatchingCount 'R1 runCatching around .await() in a suspend fun -> 1' @'
class Foo {
    suspend fun token(): Result<String> {
        return runCatching {
            client.authorize(request).await().token
        }
    }
}
'@ 1

Assert-RunCatchingCount 'R2 runCatching around a same-file suspend call inside withContext -> 1' @'
class Foo {
    fun start() = scope.launch {
        withContext(io) {
            runCatching { performSignIn(context) }
                .onFailure { Timber.w(it, "sign-in failed") }
        }
    }
    private suspend fun performSignIn(context: Context) = Unit
}
'@ 1

Assert-RunCatchingCount 'R3 blocking body in a suspend fun -> 0' @'
class Foo {
    suspend fun parse(raw: String): Int? = runCatching { raw.toInt() }.getOrNull()
}
'@ 0

# A suspend call cannot compile outside coroutine code, so this shape exists only through a name
# collision; the context walk is what keeps a colliding name from counting.
Assert-RunCatchingCount 'R4 colliding name in a blocking fun -> 0' @'
class Foo {
    fun read() = runCatching { performSignIn(context) }.getOrNull()
    private suspend fun performSignIn(context: Context) = Unit
}
'@ 0

Assert-RunCatchingCount 'R5 onFailure opening with rethrowIfCancellation() -> 0' @'
class Foo {
    suspend fun token() = runCatching { deferred.await() }
        .onFailure { it.rethrowIfCancellation(); Timber.w(it, "failed") }
        .getOrNull()
}
'@ 0

Assert-RunCatchingCount 'R6 recover with a named parameter and a family member -> 0' @'
class Foo {
    suspend fun token() = runCatching { deferred.await() }
        .recover { e -> e.warnUnlessCancellation("failed"); null }
}
'@ 0

# recoverCatching wraps its own lambda in runCatching, so the rethrow is caught again and the
# cancellation is still a failure - accepting it would certify the defect as its cure.
Assert-RunCatchingCount 'R7 recoverCatching is not a cure -> 1' @'
class Foo {
    suspend fun token() = runCatching { deferred.await() }
        .recoverCatching { it.rethrowIfCancellation(); null }
}
'@ 1

Assert-RunCatchingCount 'R8 cure placed after another operator -> 1' @'
class Foo {
    suspend fun token() = runCatching { deferred.await() }
        .map { it.trim() }
        .onFailure { it.rethrowIfCancellation() }
}
'@ 1

Assert-RunCatchingCount 'R9 two one-line blocks in one finally -> 2' @'
class Foo {
    suspend fun close() {
        try {
            work()
        } finally {
            runCatching { channel.await() }
            runCatching { delay(10) }
        }
    }
}
'@ 2

Assert-RunCatchingCount 'R10 ambiguous platform name alone -> 0' @'
class Foo {
    suspend fun name(): String? = runCatching { raw.trim() }.getOrNull()
}
'@ 0

Assert-RunCatchingCount 'R11 no runCatching -> 0' 'class Foo { suspend fun a() = deferred.await() }' 0

# S3944: a modifier between `suspend` and `fun` once made the declaration read as blocking.
Assert-RunCatchingCount 'R12 suspend operator fun invoke expression body -> 1' @'
class Foo {
    suspend operator fun invoke(): Result<String> = runCatching {
        deferred.await()
    }
}
'@ 1

Assert-RunCatchingCount 'R13 suspend override fun, block body -> 1' @'
class Foo {
    suspend override fun load(): Result<String> {
        return runCatching { deferred.await() }
    }
}
'@ 1

Assert-RunCatchingCount 'R14 suspend operator fun invoke cured -> 0' @'
class Foo {
    suspend operator fun invoke(): Result<String> = runCatching {
        deferred.await()
    }.onFailure { it.rethrowIfCancellation() }
}
'@ 0

$operatorCatch = @'
class Foo {
    suspend operator fun invoke() {
        try {
            work()
        } catch (e: Exception) {
            Timber.e(e, "failed")
        }
    }
}
'@
Assert-That 'U27 broad catch in a suspend operator fun -> 1' `
    ((Measure-SwallowedCancellationText $operatorCatch) -eq 1) "expected 1, got $(Measure-SwallowedCancellationText $operatorCatch)"

Write-Host ''
Write-Host 'Live regression: the real tree stays at or under the committed baseline' -ForegroundColor Yellow

$baselineFile = Join-Path $repoRoot 'scripts/quality/swallowed-cancellation-baseline.txt'
if (-not (Test-FmsFileDoPath -LiteralPath $baselineFile)) {
    Write-Error "swallowed-cancellation baseline missing at $baselineFile - seed it with -UpdateBaseline." -ErrorAction Continue
    exit 2
}

$gateScript = Join-Path $repoRoot 'scripts/quality/assert-swallowed-cancellation.ps1'
$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") {
    "$env:ProgramFiles\PowerShell\7\pwsh.exe"
} else { 'pwsh' }
$liveOutput = @(& $pwshExe -NoProfile -File $gateScript -Gate 2>&1)
Assert-That 'L1 full-tree gate is green' ($LASTEXITCODE -eq 0) "gate exited $LASTEXITCODE; $($liveOutput -join ' | ')"

Write-Host ''
Write-Host "assert-swallowed-cancellation tests: $(if ($script:fail -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:pass + $script:fail) skipped=0)"
if ($script:fail -gt 0) { exit 1 }
exit 0
