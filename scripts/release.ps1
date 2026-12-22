#requires -Version 7.0
<#
.SYNOPSIS
Validates release preconditions for a tag and stages the release bundle from a clean build.

.DESCRIPTION
This script is used by .github/workflows/release.yml and can be run locally by a release manager.
It never creates, moves or pushes tags: tagging is a separate, reviewed manual step.

Preconditions checked:
  - the tag matches vMAJOR.MINOR.PATCH[-prerelease] and equals v<mod_version> from gradle.properties;
  - the tag exists, is an annotated tag, and its commit is exactly HEAD (the checkout must be at the tag);
  - the working tree is clean (tracked, untracked and non-ignored files);
  - README.md, CHANGELOG.md, LICENSE and THIRD_PARTY_NOTICES.md exist and are not empty at the tag;
  - unless -PreflightOnly is given: build/libs/<mod_id>-<mod_version>.jar and the JUnit XML
    under build/test-results/test exist, contain at least one test, and report zero failures/errors.

Output (without -PreflightOnly): release/ is recreated from scratch with:
  <mod_id>-<mod_version>.jar, checksums.txt (GNU sha256sum format), README.md, CHANGELOG.md,
  LICENSE, THIRD_PARTY_NOTICES.md, release-notes.md, release-manifest.json.

When GITHUB_STEP_SUMMARY / GITHUB_OUTPUT are set, a markdown summary and step outputs are appended.

.EXAMPLE
pwsh ./scripts/release.ps1 -Tag v1.0.0 -PreflightOnly

.EXAMPLE
pwsh ./scripts/release.ps1 -Tag v1.0.0
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$Tag,

    [switch]$PreflightOnly
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$LF = [string][char]10
$utf8NoBom = [System.Text.UTF8Encoding]::new($false)
$tick = [string][char]96
$repoRoot = Split-Path -Parent $PSScriptRoot

function Invoke-Git {
    param(
        [Parameter(Mandatory = $true)][string[]]$GitArgs,
        [switch]$AllowFailure
    )
    $previousErrorActionPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $raw = & git -C $repoRoot @GitArgs 2>&1
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousErrorActionPreference
    }
    $lines = @()
    if ($null -ne $raw) {
        $lines = @($raw | ForEach-Object { $_.ToString() })
    }
    $text = $lines -join $LF
    if ($exitCode -ne 0 -and -not $AllowFailure) {
        throw "git $($GitArgs -join ' ') failed (exit $exitCode):$LF$text"
    }
    return [pscustomobject]@{ ExitCode = $exitCode; Text = $text }
}

function Get-GitText {
    param([Parameter(Mandatory = $true)][string[]]$GitArgs, [switch]$AllowFailure)
    $result = Invoke-Git -GitArgs $GitArgs -AllowFailure:$AllowFailure
    return $result.Text.Trim()
}

function Read-GradleProperties {
    param([Parameter(Mandatory = $true)][string]$Path)
    $values = @{}
    foreach ($line in [System.IO.File]::ReadAllLines($Path)) {
        if ($line -match '^\s*([A-Za-z0-9_.-]+)\s*=\s*(.*?)\s*$') {
            $values[$Matches[1]] = $Matches[2]
        }
    }
    return $values
}

function Write-GitHubOutput {
    param([Parameter(Mandatory = $true)][System.Collections.IDictionary]$Values)
    if ([string]::IsNullOrWhiteSpace($env:GITHUB_OUTPUT)) { return }
    $lines = @()
    foreach ($key in $Values.Keys) {
        $lines += "$key=$([string]$Values[$key])"
    }
    [System.IO.File]::AppendAllText($env:GITHUB_OUTPUT, (($lines -join $LF) + $LF), $utf8NoBom)
}

function Write-StepSummary {
    param([Parameter(Mandatory = $true)][string]$Markdown)
    if ([string]::IsNullOrWhiteSpace($env:GITHUB_STEP_SUMMARY)) { return }
    [System.IO.File]::AppendAllText($env:GITHUB_STEP_SUMMARY, ($Markdown + $LF), $utf8NoBom)
}

function Get-JUnitSummary {
    param([Parameter(Mandatory = $true)][string]$ResultsDirectory)

    $files = @(Get-ChildItem -LiteralPath $ResultsDirectory -Filter 'TEST-*.xml' -File -ErrorAction SilentlyContinue | Sort-Object Name)
    if ($files.Count -eq 0) {
        throw "No JUnit XML results found under '$ResultsDirectory'. Run a clean build first: ./gradlew clean build --no-build-cache --no-daemon --console=plain"
    }

    $counters = [ordered]@{ suites = 0; tests = 0; failures = 0; errors = 0; skipped = 0; xml_files = $files.Count }
    foreach ($file in $files) {
        $document = [System.Xml.XmlDocument]::new()
        $document.Load($file.FullName)
        $root = $document.DocumentElement
        $suiteNodes = @()
        if ($root.LocalName -eq 'testsuite') {
            $suiteNodes = @($root)
        } elseif ($root.LocalName -eq 'testsuites') {
            $suiteNodes = @($root.SelectNodes('testsuite'))
        } else {
            throw "Unexpected JUnit XML root '$($root.LocalName)' in $($file.FullName)."
        }

        foreach ($suite in $suiteNodes) {
            $counters['suites'] += 1
            foreach ($attribute in @('tests', 'failures', 'errors', 'skipped')) {
                $raw = $suite.GetAttribute($attribute)
                $number = 0
                if (-not [string]::IsNullOrWhiteSpace($raw) -and -not [int]::TryParse($raw, [ref]$number)) {
                    throw "Invalid JUnit attribute $attribute='$raw' in $($file.FullName)."
                }
                $counters[$attribute] += $number
            }
        }
    }

    if ($counters['tests'] -le 0) { throw 'JUnit results contain zero tests; refusing to stage a release.' }
    if ($counters['failures'] -ne 0 -or $counters['errors'] -ne 0) {
        throw "JUnit results report $($counters['failures']) failure(s) and $($counters['errors']) error(s); refusing to stage a release."
    }
    return [pscustomobject]$counters
}

function Assert-ModJar {
    param([Parameter(Mandatory = $true)][string]$Path)
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($Path)
    try {
        $entries = @($zip.Entries | ForEach-Object { $_.FullName })
        foreach ($requiredEntry in @('META-INF/MANIFEST.MF', 'META-INF/neoforge.mods.toml')) {
            if ($entries -notcontains $requiredEntry) {
                throw "JAR '$Path' is missing $requiredEntry; refusing to stage an unexpected artifact."
            }
        }
    } finally {
        $zip.Dispose()
    }
}

if ($Tag -notmatch '^v[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z]+(?:[.-][0-9A-Za-z]+)*)?$') {
    throw "Tag '$Tag' is not a valid release tag. Expected vMAJOR.MINOR.PATCH or vMAJOR.MINOR.PATCH-prerelease (for example v1.0.0)."
}

$gradlePropertiesPath = Join-Path $repoRoot 'gradle.properties'
if (-not (Test-Path -LiteralPath $gradlePropertiesPath -PathType Leaf)) {
    throw "gradle.properties not found under '$repoRoot'."
}
$properties = Read-GradleProperties -Path $gradlePropertiesPath
foreach ($key in @('mod_id', 'mod_version')) {
    if (-not $properties.ContainsKey($key) -or [string]::IsNullOrWhiteSpace($properties[$key])) {
        throw "gradle.properties is missing $key."
    }
}
$modId = [string]$properties['mod_id']
$modVersion = [string]$properties['mod_version']
if ($modId -notmatch '^[A-Za-z0-9_.-]+$' -or $modVersion -notmatch '^[0-9A-Za-z][0-9A-Za-z.+-]*$') {
    throw "Unexpected mod_id/mod_version in gradle.properties: mod_id='$modId', mod_version='$modVersion'."
}
$expectedTag = "v$modVersion"
if ($Tag -cne $expectedTag) {
    throw "Tag '$Tag' does not match mod_version=$modVersion in gradle.properties (expected tag '$expectedTag'). Bump mod_version before tagging, or use the matching tag."
}

$jarName = "$modId-$modVersion.jar"
$isPrerelease = $modVersion.Contains('-')

$tagRef = "refs/tags/$Tag"
$tagExists = Invoke-Git -GitArgs @('show-ref', '--verify', '--quiet', $tagRef) -AllowFailure
if ($tagExists.ExitCode -ne 0) {
    throw "Tag '$Tag' does not exist locally. This script never creates tags; create the annotated tag manually only after release approval."
}
$tagObjectType = Get-GitText -GitArgs @('cat-file', '-t', $tagRef)
if ($tagObjectType -ne 'tag') {
    throw "Tag '$Tag' is not an annotated tag (object type: $tagObjectType). Use git tag -a to create an annotated tag."
}
$tagObject = Get-GitText -GitArgs @('rev-parse', $tagRef)
$tagCommit = Get-GitText -GitArgs @('rev-parse', ($tagRef + '^{commit}'))
$headCommit = Get-GitText -GitArgs @('rev-parse', 'HEAD')
if ($headCommit -ne $tagCommit) {
    throw "HEAD ($headCommit) is not the commit tagged by $Tag ($tagCommit). Check out the tag first: git switch --detach $Tag"
}

$status = Invoke-Git -GitArgs @('status', '--porcelain=v1', '--untracked-files=all')
if (-not [string]::IsNullOrWhiteSpace($status.Text)) {
    throw "Working tree is not clean; commit or remove these changes before releasing:$LF$($status.Text)$LF(If only docs/evidence/spill-*.log changed, the Phase4A acceptance tests rewrote those tracked evidence logs; restore them with: git restore --worktree -- docs/evidence)"
}

$requiredFiles = @('README.md', 'CHANGELOG.md', 'LICENSE', 'THIRD_PARTY_NOTICES.md')
$missingFiles = @()
foreach ($requiredFile in $requiredFiles) {
    $requiredPath = Join-Path $repoRoot $requiredFile
    if (-not (Test-Path -LiteralPath $requiredPath -PathType Leaf)) { $missingFiles += $requiredFile; continue }
    if ((Get-Item -LiteralPath $requiredPath).Length -le 0) { $missingFiles += "$requiredFile (empty)" }
}
if ($missingFiles.Count -gt 0) {
    throw "Release documentation is incomplete at this commit; missing or empty: $($missingFiles -join ', '). README.md, CHANGELOG.md, LICENSE and THIRD_PARTY_NOTICES.md must all exist at the tag."
}

$localMirror = Join-Path $repoRoot '.research/local-maven'
if (Test-Path -LiteralPath $localMirror) {
    Write-Warning '.research/local-maven exists in this checkout (it is gitignored). A local build may resolve from it; only the clean GitHub Actions release build is authoritative. Do not present locally staged files as official release artifacts.'
}

$commitSubject = Get-GitText -GitArgs @('log', '-1', '--format=%s', $tagCommit)
$commitDate = Get-GitText -GitArgs @('log', '-1', '--format=%cI', $tagCommit)

Write-GitHubOutput -Values ([ordered]@{
    tag         = $Tag
    version     = $modVersion
    commit      = $tagCommit
    tag_object  = $tagObject
    jar_name    = $jarName
    prerelease  = $isPrerelease.ToString().ToLowerInvariant()
})

if ($PreflightOnly) {
    Write-Output "Release preflight OK: tag=$Tag version=$modVersion commit=$tagCommit jar=$jarName"
    Write-Output 'Checked: annotated tag, tag name equals v<mod_version>, tag commit equals HEAD, clean working tree, required release documents.'
    Write-StepSummary -Markdown (@(
        "### Release preflight OK - $Tag"
        ''
        "- Commit: $tagCommit"
        "- Expected JAR after clean build: $jarName"
        "- Prerelease: $isPrerelease"
    ) -join $LF)
    return
}

$tests = Get-JUnitSummary -ResultsDirectory (Join-Path $repoRoot 'build/test-results/test')
$jarPath = Join-Path $repoRoot "build/libs/$jarName"
if (-not (Test-Path -LiteralPath $jarPath -PathType Leaf)) {
    $libsDir = Join-Path $repoRoot 'build/libs'
    $found = @(Get-ChildItem -LiteralPath $libsDir -Filter '*.jar' -File -ErrorAction SilentlyContinue | ForEach-Object { $_.Name })
    $foundText = if ($found.Count -gt 0) { " Found: $($found -join ', ')." } else { ' No JARs found.' }
    throw "Expected JAR '$jarPath' was not produced by the build.$foundText Run a clean build: ./gradlew clean build --no-build-cache --no-daemon --console=plain"
}
$jarInfo = Get-Item -LiteralPath $jarPath
if ($jarInfo.Length -le 0) { throw "JAR '$jarPath' is empty." }
Assert-ModJar -Path $jarPath
$sha256 = (Get-FileHash -LiteralPath $jarPath -Algorithm SHA256).Hash.ToLowerInvariant()

$taggedAt = Get-GitText -GitArgs @('for-each-ref', '--format=%(creatordate:iso-strict)', $tagRef)
$tagMessageRaw = Get-GitText -GitArgs @('for-each-ref', '--format=%(contents)', $tagRef)
$tagMessage = [regex]::Replace($tagMessageRaw, '(?s)\r?\n-----BEGIN PGP SIGNATURE-----.*$', '').Trim()
if ([string]::IsNullOrWhiteSpace($tagMessage)) { $tagMessage = 'No annotated tag message was provided.' }

$previousTag = $null
$previousResult = Invoke-Git -GitArgs @('describe', '--tags', '--abbrev=0', '--match', 'v*', ($tagRef + '^{commit}^')) -AllowFailure
if ($previousResult.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($previousResult.Text)) {
    $previousTag = $previousResult.Text.Trim()
}
$previousLabel = '(none)'
if ($null -ne $previousTag) { $previousLabel = $previousTag }

$range = $tagCommit
if ($null -ne $previousTag) { $range = "$previousTag..$tagCommit" }
$logResult = Invoke-Git -GitArgs @('log', '--no-merges', '--pretty=format:- %h %s', $range)
$commitLines = @()
if (-not [string]::IsNullOrWhiteSpace($logResult.Text)) {
    $commitLines = @($logResult.Text -split '\r?\n' | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
}

$releaseDir = Join-Path $repoRoot 'release'
if (Test-Path -LiteralPath $releaseDir) {
    Remove-Item -LiteralPath $releaseDir -Recurse -Force
}
[void](New-Item -ItemType Directory -Path $releaseDir)
Copy-Item -LiteralPath $jarPath -Destination (Join-Path $releaseDir $jarName)
foreach ($requiredFile in $requiredFiles) {
    Copy-Item -LiteralPath (Join-Path $repoRoot $requiredFile) -Destination (Join-Path $releaseDir $requiredFile)
}
[System.IO.File]::WriteAllText((Join-Path $releaseDir 'checksums.txt'), "$sha256  $jarName$LF", $utf8NoBom)

$stagedSha = (Get-FileHash -LiteralPath (Join-Path $releaseDir $jarName) -Algorithm SHA256).Hash.ToLowerInvariant()
if ($stagedSha -ne $sha256) { throw 'Staged JAR checksum does not match the built JAR.' }

$notesLines = @(
    "# LSF QUIC Transport $modVersion"
    ''
    "- Tag: $tick$Tag$tick"
    "- Commit: $tick$tagCommit$tick"
    "- Commit date: $commitDate"
    "- Artifact: $tick$jarName$tick ($($jarInfo.Length) bytes)"
    "- SHA-256: $tick$sha256$tick"
    "- Tests: $($tests.tests) tests / $($tests.suites) suites / $($tests.failures) failures / $($tests.errors) errors / $($tests.skipped) skipped"
    ''
    '## Release notes (annotated tag message)'
    ''
    $tagMessage
    ''
)
if ($null -ne $previousTag) {
    $notesLines += "## Changes since $previousTag"
} else {
    $notesLines += '## Commits included'
}
$notesLines += ''
if ($commitLines.Count -eq 0) {
    $notesLines += '- No non-merge commits in this range.'
} else {
    $notesLines += $commitLines
}
$notesLines += ''
$notesLines += '## Build and verification'
$notesLines += ''
$notesLines += '- Build: clean build from the tagged commit: gradlew clean build --no-build-cache --no-daemon --console=plain'
$notesLines += '- Java: 21 (Gradle Java toolchain; see build.gradle)'
$notesLines += "- JUnit: $($tests.tests) tests / $($tests.suites) suites / $($tests.failures) failures / $($tests.errors) errors / $($tests.skipped) skipped"
$notesLines += "- Checksums: checksums.txt uses GNU sha256sum format; verify with " + $tick + "sha256sum -c checksums.txt" + $tick + " in the release directory."
[System.IO.File]::WriteAllText((Join-Path $releaseDir 'release-notes.md'), (($notesLines -join $LF) + $LF), $utf8NoBom)

$generatedAt = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
$manifest = [ordered]@{
    schema         = 1
    tag            = $Tag
    version        = $modVersion
    commit         = $tagCommit
    commit_subject = $commitSubject
    commit_date    = $commitDate
    tag_object     = $tagObject
    tagged_at      = $taggedAt
    generated_at   = $generatedAt
    jar            = [ordered]@{ file = $jarName; bytes = $jarInfo.Length; sha256 = $sha256 }
    tests          = [ordered]@{ suites = $tests.suites; tests = $tests.tests; failures = $tests.failures; errors = $tests.errors; skipped = $tests.skipped; junit_xml_files = $tests.xml_files }
    build_command  = 'gradlew clean build --no-build-cache --no-daemon --console=plain'
}
if ($env:GITHUB_ACTIONS -eq 'true') {
    $manifest['github'] = [ordered]@{
        repository  = $env:GITHUB_REPOSITORY
        workflow    = $env:GITHUB_WORKFLOW
        run_id      = $env:GITHUB_RUN_ID
        run_attempt = $env:GITHUB_RUN_ATTEMPT
        ref         = $env:GITHUB_REF
        sha         = $env:GITHUB_SHA
    }
}
$manifestJson = ($manifest | ConvertTo-Json -Depth 6) + $LF
[System.IO.File]::WriteAllText((Join-Path $releaseDir 'release-manifest.json'), $manifestJson, $utf8NoBom)

Write-GitHubOutput -Values ([ordered]@{
    sha256 = $sha256
    tests  = $tests.tests
    suites = $tests.suites
})

Write-StepSummary -Markdown (@(
    "### Release bundle staged - $Tag"
    ''
    '| Field | Value |'
    '|---|---|'
    "| Commit | $tagCommit |"
    "| JAR | $jarName ($($jarInfo.Length) bytes) |"
    "| SHA-256 | $sha256 |"
    "| Tests | $($tests.tests) tests / $($tests.suites) suites / $($tests.failures) failures / $($tests.errors) errors / $($tests.skipped) skipped |"
) -join $LF)

$stagedFiles = @(Get-ChildItem -LiteralPath $releaseDir -File | Sort-Object Name | ForEach-Object { $_.Name })
Write-Output "Release bundle staged at $releaseDir"
Write-Output "Tag: $Tag (previous: $previousLabel)"
Write-Output "Commit: $tagCommit"
Write-Output "JAR: $jarName ($($jarInfo.Length) bytes)"
Write-Output "SHA-256: $sha256"
Write-Output "Tests: $($tests.tests) tests / $($tests.suites) suites / $($tests.failures) failures / $($tests.errors) errors / $($tests.skipped) skipped"
Write-Output ("Release files: " + ($stagedFiles -join ', '))
