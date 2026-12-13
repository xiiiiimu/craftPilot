# U4-6 local stack: infrastructure (if needed) is assumed via scripts/dev-up.ps1; this starts the Java backend
# with the agent-platform default, then the Python agent platform with prompt/tools hash pins.
# Set CRAFTPILOT_RUNTIME_DEFAULT_RESEARCH_WORKFLOW=launch-research-r3 to run Java-only (skips the platform).
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot

function Resolve-LocalSetting([string]$name, [string]$fallback = '') {
    $processValue = [Environment]::GetEnvironmentVariable($name, 'Process')
    if ($processValue) { return $processValue }
    $dotenv = Join-Path $root '.env'
    if (Test-Path -LiteralPath $dotenv) {
        foreach ($line in (Get-Content -LiteralPath $dotenv)) {
            if ($line -match ("^\s*" + [regex]::Escape($name) + "\s*=(.*)$")) {
                return $Matches[1].Trim().Trim('"').Trim("'")
            }
        }
    }
    return $fallback
}

$defaultWorkflow = Resolve-LocalSetting 'CRAFTPILOT_RUNTIME_DEFAULT_RESEARCH_WORKFLOW' 'agent-platform'
$usePlatform = $defaultWorkflow -eq 'agent-platform'

if ($usePlatform) {
    foreach ($name in @(
            'CRAFTPILOT_INTERNAL_ENABLED',
            'CRAFTPILOT_INTERNAL_WORKER_SECRET',
            'CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY',
            'CRAFTPILOT_AGENT_API_SECRET')) {
        $value = Resolve-LocalSetting $name ''
        if ([string]::IsNullOrWhiteSpace($value) -or ($name -eq 'CRAFTPILOT_INTERNAL_ENABLED' -and $value -ne 'true')) {
            throw @"
Default research workflow is agent-platform, but $name is not ready in .env.
Set the internal port secrets and CRAFTPILOT_AGENT_API_SECRET, with CRAFTPILOT_INTERNAL_ENABLED=true,
or set CRAFTPILOT_RUNTIME_DEFAULT_RESEARCH_WORKFLOW=launch-research-r3 to use the Java AgentLoop.
Refusing to start rather than falling back to Java.
"@
        }
    }
    # Force process env so backend-up inherits the U4-6 defaults even if .env was only partially exported.
    $env:CRAFTPILOT_INTERNAL_ENABLED = 'true'
    $env:CRAFTPILOT_RUNTIME_DEFAULT_RESEARCH_WORKFLOW = 'agent-platform'
}

Write-Host "Starting Java backend (default workflow: $defaultWorkflow) ..."
$backend = Start-Process -FilePath 'powershell.exe' -ArgumentList @(
    '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', (Join-Path $PSScriptRoot 'backend-up.ps1')
) -PassThru -WorkingDirectory $root

if (-not $usePlatform) {
    Write-Host 'Java-only mode; not starting the agent platform.'
    Wait-Process -Id $backend.Id
    if ($backend.ExitCode -ne 0) { throw "backend-up.ps1 exited with code $($backend.ExitCode)." }
    return
}

$health = 'http://127.0.0.1:18080/actuator/health/liveness'
$internalReady = 'http://127.0.0.1:' + (Resolve-LocalSetting 'CRAFTPILOT_INTERNAL_PORT' '18081') + '/internal/v1/agent-specs/research'
$deadline = (Get-Date).AddMinutes(3)
$workerSecret = Resolve-LocalSetting 'CRAFTPILOT_INTERNAL_WORKER_SECRET'
while ((Get-Date) -lt $deadline) {
    if ($backend.HasExited) {
        throw "Java backend exited before becoming ready (exit $($backend.ExitCode)). Not starting the platform."
    }
    try {
        $null = Invoke-RestMethod -Uri $health -TimeoutSec 2
        $null = Invoke-RestMethod -Uri $internalReady -Headers @{ Authorization = "Bearer $workerSecret" } -TimeoutSec 2
        break
    } catch {
        Start-Sleep -Seconds 2
    }
}
if ((Get-Date) -ge $deadline) {
    Stop-Process -Id $backend.Id -Force -ErrorAction SilentlyContinue
    throw 'Java backend did not become ready with the management port in time. Not starting the platform (no Java fallback).'
}

Write-Host 'Starting agent platform with prompt/tools hash pins ...'
try {
    & (Join-Path $PSScriptRoot 'agent-platform-up.ps1')
} finally {
    if (-not $backend.HasExited) {
        Stop-Process -Id $backend.Id -ErrorAction SilentlyContinue
        Wait-Process -Id $backend.Id -Timeout 30 -ErrorAction SilentlyContinue
    }
}
