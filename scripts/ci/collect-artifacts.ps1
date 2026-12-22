#requires -Version 7.0
<#
.SYNOPSIS
Validates a completed Gradle build and stages the CI artifact bundle.

.DESCRIPTION
Run this after a successful clean build, for example:
    ./gradlew clean build --no-build-cache --no-daemon --console=plain

It reads mod_id/mod_version from gradle.properties, checks the JUnit XML in
build/test-results/test and the JAR build/libs/<mod_id>-<mod_version>.jar, then writes:
    build/ci-artifacts/<mod_id>-<mod_version>.jar
    build/ci-artifacts/checksums.txt      (GNU sha256sum format)
    build/ci-artifacts/test-summary.txt

When GITHUB_STEP_SUMMARY / GITHUB_OUTPUT are set, a markdown summary and step outputs are appended.
This script only reads source and build results; it never modifies tracked files.
#>
[CmdletBinding()]
param()

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$LF = [string][char]10
$utf8NoBom = [System.Text.UTF8Encoding]::new($false)
$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)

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

    if ($counters['tests'] -le 0) { throw 'JUnit results contain zero tests; refusing to stage artifacts.' }
    if ($counters['failures'] -ne 0 -or $counters['errors'] -ne 0) {
        throw "JUnit results report $($counters['failures']) failure(s) and $($counters['errors']) error(s); refusing to stage artifacts."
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

$jarName = "$modId-$modVersion.jar"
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

$tests = Get-JUnitSummary -ResultsDirectory (Join-Path $repoRoot 'build/test-results/test')
$sha256 = (Get-FileHash -LiteralPath $jarPath -Algorithm SHA256).Hash.ToLowerInvariant()

$outputDirectory = Join-Path $repoRoot 'build/ci-artifacts'
if (Test-Path -LiteralPath $outputDirectory) {
    Remove-Item -LiteralPath $outputDirectory -Recurse -Force
}
[void](New-Item -ItemType Directory -Path $outputDirectory)
Copy-Item -LiteralPath $jarPath -Destination (Join-Path $outputDirectory $jarName)
[System.IO.File]::WriteAllText((Join-Path $outputDirectory 'checksums.txt'), "$sha256  $jarName$LF", $utf8NoBom)

$summaryLines = @(
    "version: $modVersion"
    "jar: $jarName"
    "bytes: $($jarInfo.Length)"
    "sha256: $sha256"
    "suites: $($tests.suites)"
    "tests: $($tests.tests)"
    "failures: $($tests.failures)"
    "errors: $($tests.errors)"
    "skipped: $($tests.skipped)"
    "junit_xml_files: $($tests.xml_files)"
)
[System.IO.File]::WriteAllText((Join-Path $outputDirectory 'test-summary.txt'), (($summaryLines -join $LF) + $LF), $utf8NoBom)

$osLabel = 'local'
if (-not [string]::IsNullOrWhiteSpace($env:RUNNER_OS)) { $osLabel = $env:RUNNER_OS }
$markdown = @(
    "### CI build artifact - $osLabel"
    ""
    "| Field | Value |"
    "|---|---|"
    "| Version | $modVersion |"
    "| JAR | $jarName ($($jarInfo.Length) bytes) |"
    "| SHA-256 | $sha256 |"
    "| Tests | $($tests.tests) tests / $($tests.suites) suites / $($tests.failures) failures / $($tests.errors) errors / $($tests.skipped) skipped |"
) -join $LF
Write-StepSummary -Markdown $markdown
Write-GitHubOutput -Values ([ordered]@{
    version  = $modVersion
    jar_name = $jarName
    sha256   = $sha256
    tests    = $tests.tests
    suites   = $tests.suites
})

Write-Output "CI artifacts staged at $outputDirectory"
Write-Output "JAR: $jarName ($($jarInfo.Length) bytes)"
Write-Output "SHA-256: $sha256"
Write-Output "Tests: $($tests.tests) tests / $($tests.suites) suites / $($tests.failures) failures / $($tests.errors) errors / $($tests.skipped) skipped"
