# Run-Tests.ps1 (S2346) - regression suite for the exit-code contract of the Play AAB uploader.
#
# Subject: scripts/release/publish-play-release.py, scripts/release/publish-play-release.ps1
#
# Why this suite exists at all: the behaviour it guards cannot be provoked. A 503 arrives when Google
# decides, and this script's own operation is one-way - it publishes a release - so the fix cannot be
# rehearsed against the live API even once. Without a deterministic check the only proof available is
# the next failed release, which is exactly how the sibling publisher's copy of this defect survived
# until S2345.
#
# What is asserted, because a suite that only ever goes green proves nothing:
#   * a 5xx and a rate limit are transient; a 400 and a 403 are NOT - and the 403 case is load-bearing
#     rather than symmetric, because Play's Foreground-service-permissions gate answers 403 and the
#     release flow has to keep reading it as "the standard bundle gained a type: fix the build" (S4499),
#     not as "try again later",
#   * a socket-level failure is transient and a plain ValueError is not,
#   * an exception carrying no `resp` answers False instead of raising a second exception from inside
#     the handler that is describing the first,
#   * EVERY bare .execute() belongs to a commit, and NO retried .execute() does. Both halves are the
#     point of this ticket: the idempotent calls must ask for the library's backoff, and the one-way
#     commit must not, because a retry after a lost response arrives at an edit Play already accepted
#     and returns 4xx - a rejected release that never happened,
#   * the bundle upload asks next_chunk for the retry rather than looping by hand,
#   * the PowerShell wrapper propagates 2 rather than collapsing it into 1.
#
# The classifier cases run in-process against the real module and real googleapiclient types, so they
# test the shipped code rather than a copy of its logic. The module is loaded through importlib
# because its file name carries hyphens and cannot be imported by name.
#
# Usage:  pwsh -NoProfile -File scripts/release/publish-play-release.tests/Run-Tests.ps1
#
# Exit codes:
#   0   all cases pass.
#   1   at least one case failed.
#   2   the suite could not run (a subject is missing, or the project virtual environment is absent).

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..' '..')).Path
$pyScript = Join-Path $repoRoot 'scripts/release/publish-play-release.py'
$ps1Script = Join-Path $repoRoot 'scripts/release/publish-play-release.ps1'
$venvPython = Join-Path $repoRoot '.venv/Scripts/python.exe'

foreach ($required in @($pyScript, $ps1Script, $venvPython)) {
    if (-not (Test-FmsFileDoPath -LiteralPath $required)) {
        Write-Host "publish-play-release.tests: CANNOT RUN - not found: $required"
        exit 2
    }
}

$script:pass = 0
$script:fail = 0

function Assert-That([string]$name, [bool]$ok, [string]$detail) {
    if ($ok) {
        $script:pass++
        Write-Host ("  PASS  {0}" -f $name)
    }
    else {
        $script:fail++
        Write-Host ("  FAIL  {0}`n          {1}" -f $name, $detail)
    }
}

Write-Host "publish-play-release.tests (S2346): transient-failure exit-code contract`n"

# --- Cases 1-13: the classifier, in-process against the shipped module ---------------------------
# Each line is "<label>=<True|False>"; the expectations below are compared against that map, so a
# renamed or deleted classifier surfaces as every case failing rather than as a silent skip.
$probe = @'
import importlib.util, os, socket, ssl, sys
import httplib2
from google.auth.exceptions import TransportError
from googleapiclient.errors import HttpError

sys.path.insert(0, os.path.dirname(sys.argv[1]))
spec = importlib.util.spec_from_file_location('play_release_publisher', sys.argv[1])
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

def http(status):
    return HttpError(httplib2.Response({'status': status}), b'{"error":{"message":"x"}}', uri='https://x')

cases = [
    ('http503', http(503)),
    ('http500', http(500)),
    ('http429', http(429)),
    ('http400', http(400)),
    # The Foreground-service-permissions gate answers 403. It is a build defect, so it must
    # stay a finding rather than become "could not verify".
    ('http403', http(403)),
    ('sockettimeout', socket.timeout()),
    ('connreset', ConnectionResetError()),
    ('sslerror', ssl.SSLError()),
    # Neither of these derives from OSError, so each needs its own name in the classifier.
    ('dnsfailure', httplib2.ServerNotFoundError('unable to find the server')),
    ('authtransport', TransportError('token endpoint unreachable')),
    ('valueerror', ValueError('boom')),
    ('noresp', Exception('bare')),
]
for label, exc in cases:
    print('%s=%s' % (label, mod._is_transient(exc)))
print('numretries=%d' % mod.API_NUM_RETRIES)
'@

$probeFile = Join-Path ([IO.Path]::GetTempPath()) ("s2346-classifier-probe-{0}.py" -f $PID)
try {
    Set-FmsFileDoContent -LiteralPath $probeFile -Value $probe -Encoding utf8
    $probeOut = & $venvPython $probeFile $pyScript 2>&1 | Out-String
    $probeExit = $LASTEXITCODE
}
finally {
    Remove-FmsFileDoItem -Path $probeFile -Permanent -IgnoreErrors
}

if ($probeExit -ne 0) {
    Write-Host "publish-play-release.tests: CANNOT RUN - the classifier probe failed:`n$probeOut"
    exit 2
}

$observed = @{}
foreach ($line in ($probeOut -split "`r?`n")) {
    if ($line -match '^\s*([a-z0-9]+)=(.+?)\s*$') { $observed[$Matches[1]] = $Matches[2] }
}

# Google's or the network's fault -> "could not verify".
foreach ($transient in @('http503', 'http500', 'http429', 'sockettimeout', 'connreset', 'sslerror',
        'dnsfailure', 'authtransport')) {
    Assert-That "$transient is transient" `
        ($observed.ContainsKey($transient) -and $observed[$transient] -eq 'True') `
        "expected: True | actual: $(if ($observed.ContainsKey($transient)) { $observed[$transient] } else { '<case absent>' })"
}

# The release's fault, a build defect, or not an API failure at all -> stays a finding.
foreach ($defect in @('http400', 'http403', 'valueerror', 'noresp')) {
    Assert-That "$defect is NOT transient" `
        ($observed.ContainsKey($defect) -and $observed[$defect] -eq 'False') `
        "expected: False | actual: $(if ($observed.ContainsKey($defect)) { $observed[$defect] } else { '<case absent>' })"
}

Assert-That 'the retry count is positive' `
    ($observed.ContainsKey('numretries') -and [int]$observed['numretries'] -gt 0) `
    "expected: > 0 | actual: $(if ($observed.ContainsKey('numretries')) { $observed['numretries'] } else { '<absent>' })"

# --- Cases 14-17: which calls ask for the retry, and which must not ------------------------------
# Comments are stripped and whitespace collapsed first: every call chain in this script is written
# across several lines, and the constants' own comments name .execute() in prose.
$pyCode = (Get-FmsFileDoContent -LiteralPath $pyScript |
    Where-Object { $_ -notmatch '^\s*#' }) -join ' '
$pyCode = [regex]::Replace($pyCode, '\s+', ' ')

# A call chain runs from `service.edits()` to its `.execute(`, so the text between the two says
# which endpoint is being called. That is exact where a fixed-width window would not be.
$chains = @(foreach ($m in [regex]::Matches($pyCode, '\.execute\(')) {
    $start = $pyCode.LastIndexOf('service.edits()', $m.Index)
    [pscustomobject]@{
        IsCommit  = ($start -ge 0) -and ($pyCode.Substring($start, $m.Index - $start) -match '\.commit\(')
        IsRetried = $pyCode.Substring($m.Index) -match '^\.execute\(\s*num_retries='
        Resolved  = $start -ge 0
    }
})

$unresolved = @($chains | Where-Object { -not $_.Resolved })
Assert-That 'every .execute() call chain resolves to an edits() endpoint' `
    ($chains.Count -gt 0 -and $unresolved.Count -eq 0) `
    "expected: at least one chain, 0 unresolved | actual: $($chains.Count) chain(s), $($unresolved.Count) unresolved - a chain the suite cannot attribute is a chain it cannot judge"

$unretriedNonCommit = @($chains | Where-Object { -not $_.IsCommit -and -not $_.IsRetried })
Assert-That 'every idempotent call asks for the library retry' `
    ($unretriedNonCommit.Count -eq 0) `
    "expected: 0 | actual: $($unretriedNonCommit.Count) bare non-commit call(s) - each is one place the run still dies on the first hiccup"

Assert-That 'the uploader uses the shared guarded commit' `
    ($pyCode -match 'commit_edit\(' -and $pyCode -notmatch '\.commit\(') `
    'the shared offline transaction suite counts the requests and checks both guarded modes'

# --- Cases 18-19: the bundle upload leans on the library rather than on a hand-rolled loop --------
Assert-That 'the resumable upload asks next_chunk for the retry' `
    ($pyCode -match 'next_chunk\(\s*num_retries=') `
    'without it the upload has no retry at all once the hand-rolled loop is gone'

Assert-That 'the hand-rolled chunk loop is gone' `
    ($pyCode -notmatch 'chunk_error') `
    'it retried any exception five times with no pause, spending requests on payload Play had already rejected'

# --- Cases 20-21: the wrapper carries code 2 outward ---------------------------------------------
$ps1Code = Get-FmsFileDoContent -LiteralPath $ps1Script -Raw

Assert-That 'the wrapper has a branch that exits 2' `
    ($ps1Code -match '(?m)^\s*exit 2\s*$') `
    'without it the Python distinction dies at the process boundary and /skill-release files a transient outage as a failed publication'

Assert-That 'the wrapper never throws on the uploader exit code' `
    ($ps1Code -notmatch '(?m)^\s*throw\s+"Google Play Console publication') `
    'throw under $ErrorActionPreference = Stop exits 1, which is the collapse this ticket removed'

# --- Cases 22-27: the package argument (S4009) ---------------------------------------------------
# main() runs in-process against a fake service that records the packageName of every endpoint call,
# so "the package reaches the API" is observed on the real call chain rather than read off the text.
# The fake library already holds the bundle, which takes the attach path and needs no upload.
$packageProbe = @'
import importlib.util, json, os, sys, tempfile
from pathlib import Path

scripts = os.path.dirname(sys.argv[1])
sys.path[:0] = [scripts, os.path.join(scripts, 'play-publishing.tests')]
spec = importlib.util.spec_from_file_location('play_release_publisher', sys.argv[1])
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)
import play_publishing as play
from bundle_fixture import write_bundle

class Call:
    def __init__(self, recorder, name, kwargs, result):
        recorder.append((name, kwargs.get('packageName'), kwargs))
        self._result = result
    def execute(self, **_):
        return self._result

class Endpoint:
    def __init__(self, recorder, results):
        self._recorder = recorder
        self._results = results
    def __getattr__(self, name):
        return lambda **kwargs: Call(self._recorder, name, kwargs, self._results.get(name, {}))

class Edits(Endpoint):
    def bundles(self):
        library = [{'versionCode': code, 'sha256': play.file_sha256(path)}
                   for code, path in ((5, aab), (261222174, standard), (26122217, legacy))]
        return Endpoint(self._recorder, {'list': {'bundles': library}})
    def tracks(self):
        return Endpoint(self._recorder, {'get': {'releases': [{'versionCodes': live_codes}]}})

class Service:
    def __init__(self, recorder):
        self._recorder = recorder
    def edits(self):
        return Edits(self._recorder, {'insert': {'id': 'e1'}, 'commit': {'id': 'e1'}})

def run(argv):
    recorder = []
    mod.connect_publisher = lambda package: (Service(recorder), None)
    if '--notes-file' in argv or '--package' not in argv:
        package, *_, operations = mod.prepare_plan(mod.parse_args(argv))
        preflight.write_text(json.dumps({
            'packageName': package, 'operations': operations, 'authorization': 'offline probe',
            'acceptedArtifact': 'earlier bundle', 'manifestComparison': 'checked',
            'newForegroundServices': {},
        }), encoding='utf-8')
        go.write_text(play.go_line_template(package, operations)
                      .replace('<yyyy-MM-dd>', '2026-11-26')
                      .replace("<the owner's words>", 'offline probe'), encoding='utf-8')
    code = mod.main([*argv, '--preflight', str(preflight), '--go', str(go)])
    return code, recorder


scratch = tempfile.TemporaryDirectory()
work = scratch.name
live_codes = ['261216164']
preflight = Path(work) / 'preflight.json'
go = Path(work) / 'release.md'
play.state_root = lambda: Path(work) / 'state'
play.confirm_overview = lambda *args: None
aab = os.path.join(work, 'Probe_watchface_release.aab')
open(aab, 'wb').close()
standard = write_bundle(os.path.join(work, 'standard.aab'), 261222174, '2.61.2221.743', 26)
legacy = write_bundle(os.path.join(work, 'legacy.aab'), 26122217, '2.61.2221.743-Legacy', 24)
phone_pair = ['internal', 'completed', '--aab', standard, '--legacy-aab', legacy, '--version-code', '261222174']
notes = os.path.join(work, 'notes.txt')
with open(notes, 'w', encoding='utf-8') as f:
    f.write('<en-US>\nFirst.\n</en-US>\n<ru-RU>\nПервый.\n</ru-RU>\n')

print('defaultpackage=%s' % (mod.parse_args([])['package_name'] or mod.PACKAGE_NAME))
print('declaredpackage=%s' % mod.PACKAGE_NAME)

code, calls = run(phone_pair)
print('defaultexit=%d' % code)
print('paircodes=%s' % ','.join(str(k['body']['releases'][0]['versionCodes']) for name, _, k in calls if name == 'update'))
print('paircommits=%d' % sum(name == 'commit' for name, _, _ in calls))
print('defaultcalls=%s' % ','.join(sorted({str(p) for _, p, _ in calls})))

code, calls = run(['internal', 'completed', '--aab', aab, '--version-code', '5', '--version-name', 'offline-build',
                   '--package', 'probe.other.app', '--notes-file', notes])
print('explicitexit=%d' % code)
print('explicitcalls=%s' % ','.join(sorted({str(p) for _, p, _ in calls})))
update = [k for name, _, k in calls if name == 'update']
langs = [n['language'] for n in update[0]['body']['releases'][0].get('releaseNotes', [])] if update else []
print('explicitnotes=%s' % ','.join(langs))

code, calls = run(['internal', 'completed', '--aab', aab, '--version-code', '5', '--version-name', 'offline-build',
                   '--package', 'probe.other.app'])
print('nonotesexit=%d' % code)
print('nonotescalls=%d' % len(calls))

def one_bundle(path, code, name, reason):
    batch = Path(work) / 'batch.json'
    batch.write_text(json.dumps({'packageName': mod.PACKAGE_NAME, 'releases': [{
        'track': 'production', 'artifacts': [{'aab': path, 'versionCode': code, 'versionName': name}],
        **({'legacyLeftOut': reason} if reason else {})}]}), encoding='utf-8')
    return ['--batch', str(batch)]

live_codes[:] = ['261216164', '26121616']
code, calls = run(one_bundle(standard, 261222174, '2.61.2221.743', 'not accepted yet'))
print('withdrawexit=%d' % code)
print('withdrawupdates=%d' % sum(name in ('update', 'commit') for name, _, _ in calls))
live_codes[:] = ['261216164']
code, calls = run(one_bundle(standard, 261222174, '2.61.2221.743', 'not accepted yet'))
print('aloneexit=%d' % code)
print('alonecodes=%s' % ','.join(str(k['body']['releases'][0]['versionCodes']) for name, _, k in calls if name == 'update'))
for key, planned in (('silentalone', (standard, 261222174, '2.61.2221.743', None)),
                     ('legacyalone', (legacy, 26122217, '2.61.2221.743-Legacy', 'wrong bundle'))):
    print('%s=%d' % (key, mod.main([*one_bundle(*planned), '--dry-run'])))

nogo = []
mod.connect_publisher = lambda package: (Service(nogo), None)
code = mod.main([*phone_pair, '--preflight', str(preflight)])
print('nogoexit=%d' % code)
print('nogocalls=%d' % len(nogo))
'@

$packageProbeFile = Join-Path ([IO.Path]::GetTempPath()) ("s4009-package-probe-{0}.py" -f $PID)
try {
    Set-FmsFileDoContent -LiteralPath $packageProbeFile -Value $packageProbe -Encoding utf8
    $packageOut = & $venvPython $packageProbeFile $pyScript 2>&1 | Out-String
    $packageExit = $LASTEXITCODE
}
finally {
    Remove-FmsFileDoItem -Path $packageProbeFile -Permanent -IgnoreErrors
}
$pkg = @{}
foreach ($line in ($packageOut -split "`r?`n")) {
    if ($line -match '^\s*([a-z]+)=(.*?)\s*$') { $pkg[$Matches[1]] = $Matches[2] }
}
function Get-PackageObservation([string]$key) {
    if ($pkg.ContainsKey($key)) { return $pkg[$key] }
    return "<absent; probe exit $packageExit>"
}

Assert-That 'the default package is the declared phone package' `
    ((Get-PackageObservation 'defaultpackage') -eq (Get-PackageObservation 'declaredpackage') -and (Get-PackageObservation 'declaredpackage') -eq 'com.sza.fastmediasorter') `
    "expected: com.sza.fastmediasorter | actual: $(Get-PackageObservation 'defaultpackage') (declared $(Get-PackageObservation 'declaredpackage'))"

Assert-That 'with no --package every API call names the default package' `
    ((Get-PackageObservation 'defaultexit') -eq '0' -and (Get-PackageObservation 'defaultcalls') -eq 'com.sza.fastmediasorter') `
    "expected: exit 0, calls com.sza.fastmediasorter | actual: exit $(Get-PackageObservation 'defaultexit'), calls $(Get-PackageObservation 'defaultcalls')"

Assert-That 'one track update names both phone bundles and one commit carries them' `
    ((Get-PackageObservation 'paircodes') -eq "['261222174', '26122217']" -and (Get-PackageObservation 'paircommits') -eq '1') `
    "expected: ['261222174', '26122217'] in 1 commit | actual: $(Get-PackageObservation 'paircodes') in $(Get-PackageObservation 'paircommits')"

Assert-That 'a standard bundle alone is staged when the legacy one is left out by name' `
    ((Get-PackageObservation 'aloneexit') -eq '0' -and (Get-PackageObservation 'alonecodes') -eq "['261222174']") `
    "expected: exit 0, ['261222174'] | actual: exit $(Get-PackageObservation 'aloneexit'), $(Get-PackageObservation 'alonecodes')"

Assert-That 'it is refused when the live track serves a legacy bundle' `
    ((Get-PackageObservation 'withdrawexit') -eq '1' -and (Get-PackageObservation 'withdrawupdates') -eq '0') `
    "expected: exit 1, 0 updates or commits | actual: exit $(Get-PackageObservation 'withdrawexit'), $(Get-PackageObservation 'withdrawupdates')"

Assert-That 'one bundle without the reason, and a legacy bundle alone, are refused before any API call' `
    ((Get-PackageObservation 'silentalone') -eq '1' -and (Get-PackageObservation 'legacyalone') -eq '1') `
    "expected: 1, 1 | actual: $(Get-PackageObservation 'silentalone'), $(Get-PackageObservation 'legacyalone')"

Assert-That 'an explicit --package reaches every API call' `
    ((Get-PackageObservation 'explicitexit') -eq '0' -and (Get-PackageObservation 'explicitcalls') -eq 'probe.other.app') `
    "expected: exit 0, calls probe.other.app | actual: exit $(Get-PackageObservation 'explicitexit'), calls $(Get-PackageObservation 'explicitcalls')"

Assert-That 'the notes file reaches the track body per language' `
    ((Get-PackageObservation 'explicitnotes') -eq 'en-US,ru-RU') `
    "expected: en-US,ru-RU | actual: $(Get-PackageObservation 'explicitnotes')"

Assert-That 'another package without a notes file exits 1 before any API call' `
    ((Get-PackageObservation 'nonotesexit') -eq '1' -and (Get-PackageObservation 'nonotescalls') -eq '0') `
    "expected: exit 1, 0 calls | actual: exit $(Get-PackageObservation 'nonotesexit'), $(Get-PackageObservation 'nonotescalls') calls - a face release must never borrow the phone's text"

Assert-That 'a publication without the recorded go exits 2 before any API call' `
    ((Get-PackageObservation 'nogoexit') -eq '2' -and (Get-PackageObservation 'nogocalls') -eq '0') `
    "expected: exit 2, 0 calls | actual: exit $(Get-PackageObservation 'nogoexit'), $(Get-PackageObservation 'nogocalls') calls"

Assert-That 'the wrapper hands -Go to the uploader' `
    ($ps1Code -match [regex]::Escape("@('--go', `$Go)")) `
    'a wrapper that drops -Go refuses every publication it is asked to make'

Assert-That 'the package literal is declared once in the uploader' `
    ([regex]::Matches((Get-FmsFileDoContent -LiteralPath $pyScript -Raw), [regex]::Escape("'com.sza.fastmediasorter'")).Count -eq 1) `
    'a second copy of the literal is a second place the package can drift from the argument'

# --- Cases 28-31: the committed-bundle record and the FGS snapshot confirmation (S4499) ----------
Assert-That 'a committed edit prints the PLAY-COMMITTED record the wrapper reads' `
    ($packageOut -match '(?m)^PLAY-COMMITTED versionCode=261222174 versionName=2\.61\.2221\.743 package=com\.sza\.fastmediasorter track=internal status=completed held=0\s*$' -and
        $packageOut -match '(?m)^PLAY-COMMITTED versionCode=26122217 versionName=2\.61\.2221\.743-Legacy package=com\.sza\.fastmediasorter track=internal status=completed held=0\s*$') `
    "expected: one PLAY-COMMITTED line per phone bundle with held=0 | actual output tail: $(($packageOut -split "`r?`n" | Select-Object -Last 8) -join ' | ')"

Assert-That 'the record is printed for another package too, naming that package' `
    ($packageOut -match '(?m)^PLAY-COMMITTED versionCode=5 versionName=offline-build package=probe\.other\.app track=internal status=completed held=0\s*$') `
    'the wrapper must be able to tell a face release from the phone release by the record'

Assert-That 'the wrapper confirms a snapshot only for a completed, not held, production commit' `
    (($ps1Code -match 'confirm-fgs-snapshot\.ps1') -and ($ps1Code -match '\$snapshotArtifact -and \$commit\.Status -eq ''completed''') -and ($ps1Code -match 'if \(\$commit\.Held\)')) `
    'a snapshot confirmed on any other commit makes a bundle Play does not serve the next baseline - the defect this guard removes'

# The map itself is run, so a track or a package that stops matching is caught, not only its text.
$mapText = [regex]::Match($ps1Code, '(?s)\$snapshotArtifact = switch \(.*?\r?\n    \}').Value
$artifactOf = [scriptblock]::Create('param($commit) $phonePackage = ''com.sza.fastmediasorter''; ' + $mapText + '; "$snapshotArtifact"')
$mapped = foreach ($key in 'com.sza.fastmediasorter/production/261222174', 'com.sza.fastmediasorter/production/26122217', 'com.sza.fastmediasorter/wear:production/261222178', 'com.sza.fastmediasorter.watchface/wear:production/261222178', 'com.sza.fastmediasorter/internal/261222174', 'com.sza.fastmediasorter/wear:internal/261222178', 'probe.other.app/production/5') {
    $package, $track, $code = $key -split '/'
    "$(& $artifactOf ([pscustomobject]@{ Package = $package; Track = $track; VersionCode = [long]$code }))"
}
Assert-That 'each production commit maps to its own artifact and no other track maps at all' `
    ($mapText -and (($mapped -join ',') -eq 'phone,legacy,wear,watchface,,,')) `
    "expected: phone,legacy,wear,watchface,,, | actual: $($mapped -join ',')"

$ledgerText = [regex]::Match($ps1Code, '(?s)\$ledgerKey = switch \(.*?\r?\n    \}').Value
$ledgerOf = [scriptblock]::Create('param($commit) $phonePackage = ''com.sza.fastmediasorter''; ' + $ledgerText + '; "$ledgerKey"')
$ledgerRows = foreach ($code in 261222174, 26122217) {
    "$(& $ledgerOf ([pscustomobject]@{ Package = 'com.sza.fastmediasorter'; Track = 'production'; VersionCode = [long]$code }))"
}
Assert-That 'the two phone bundles of one release file one ledger row' `
    ($ledgerText -and (($ledgerRows -join ',') -eq 'play,')) `
    "expected: play, | actual: $($ledgerRows -join ',')"

Assert-That 'the confirmation names the committed artifact' `
    ($ps1Code -match '& \$confirmScript -VersionCode \$commit\.VersionCode -Artifact \$snapshotArtifact') `
    'a watch commit confirmed without -Artifact would promote the phone files of its versionCode'

Assert-That 'a confirmation failure never changes the publication exit code' `
    ($ps1Code -notmatch '(?s)confirm-fgs-snapshot\.ps1.{0,400}exit [12]\b') `
    'the publication succeeded; a failed confirmation is a warning with the by-hand command'

Write-Host "publish-play-release.tests: $(if ($script:fail -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:pass + $script:fail) skipped=0)"
if ($script:fail -gt 0) { exit 1 }
exit 0
