# Runs the official KUMA evaluation of EventPilot N times (default 10), one Case per run.
#
# Usage (PowerShell, from stage3/course-demo):
#   .\run-official.ps1                 # 10 Cases, up to 5 Inputs each
#   .\run-official.ps1 -Runs 1         # one Case, e.g. to retest after a fix
#
# Keys are read with Read-Host -AsSecureString, live only in this process's environment and are removed at
# the end. They are never written to a file, the image, the logs or Git.
# Each official run uses KUMA credit (Case generation + Judge) and Anthropic credit (model calls).
param(
    [int]$Runs = 10,
    [int]$MaxSteps = 5,
    [string]$Provider = 'claude',
    [string]$Model = 'claude-sonnet-5-5',
    [string]$LightModel = 'claude-haiku-5-5'
)
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

function Read-Secret([string]$prompt) {
    $secure = Read-Host $prompt -AsSecureString
    return [System.Net.NetworkCredential]::new('', $secure).Password
}

if (-not $env:KUMA_API_KEY) { $env:KUMA_API_KEY = Read-Secret 'KUMA API key' }
if ($Provider -eq 'claude' -and -not $env:ANTHROPIC_API_KEY) { $env:ANTHROPIC_API_KEY = Read-Secret 'Anthropic API key' }
$env:LLM_PROVIDER = $Provider
$env:LLM_MODEL = $Model
$env:LLM_LIGHT_MODEL = $LightModel
$env:KUMA_MAX_STEPS = "$MaxSteps"

New-Item -ItemType Directory -Force -Path results, evidence/official | Out-Null
$results = (Resolve-Path results).Path
try {
    for ($i = 1; $i -le $Runs; $i++) {
        $log = 'evidence/official/run-{0:D2}-{1}.log' -f $i, (Get-Date -Format 'yyyyMMdd-HHmmss')
        Write-Host "=== Official KUMA Case $i of $Runs -> $log"
        docker run --rm -e KUMA_API_KEY -e ANTHROPIC_API_KEY -e LLM_PROVIDER -e LLM_MODEL -e LLM_LIGHT_MODEL `
            -e KUMA_MAX_STEPS --mount "type=bind,source=$results,target=/results" java-agent-eval:course 2>&1 |
            ForEach-Object { ($_ -replace 'sk-[A-Za-z0-9_-]{8,}', 'sk-[REDACTED]') } | Tee-Object -FilePath $log
        if ($LASTEXITCODE -ne 0) {
            Write-Warning "Run $i exited with $LASTEXITCODE. Existing results are kept; check $log before retrying."
        }
    }
} finally {
    Remove-Item Env:KUMA_API_KEY, Env:ANTHROPIC_API_KEY -ErrorAction SilentlyContinue
}
python summarize_results.py
