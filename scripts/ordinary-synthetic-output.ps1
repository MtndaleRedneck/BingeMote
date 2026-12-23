param([Parameter(Mandatory=$true)][ValidateSet('helper-e2e','vlc-e2e','scanner-test')][string]$Suite)
$ErrorActionPreference = 'Stop'
$path = Join-Path $PSScriptRoot "$Suite.ps1"
if ($env:BINGE_DIAGNOSTIC_ONLY -ne 'true') {
    & pwsh -File $path
    exit $LASTEXITCODE
}
$log = New-TemporaryFile
try {
    & pwsh -NoProfile -File $path *> $log.FullName
    $rc = $LASTEXITCODE
    Write-Host "Ordinary Windows suite ${Suite}: exit $rc (raw output withheld)"
    exit $rc
} finally {
    Remove-Item -LiteralPath $log.FullName -Force
}
