# Starts the Python agent platform (U4-6). Requires the Java backend already listening on the management port
# with craftpilot.internal.enabled=true. Fetches prompt/tools content hashes from Java and passes them as
# CRAFTPILOT_AGENT_EXPECTED_* so a mismatch refuses to start (no silent Java fallback).
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
. "$PSScriptRoot/compose-common.ps1"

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
    if ($fallback) { return $fallback }
    throw "Set $name in the project .env (or the process environment)."
}

function Get-JsonField([string]$url, [string]$secret, [string]$field) {
    $headers = @{ Authorization = "Bearer $secret" }
    try {
        $response = Invoke-RestMethod -Uri $url -Headers $headers -Method Get -TimeoutSec 10
    } catch {
        throw "Cannot read $url from Java (is the backend up with CRAFTPILOT_INTERNAL_ENABLED=true?): $($_.Exception.Message)"
    }
    $value = $response.$field
    if (-not $value) { throw "Java response from $url is missing '$field'." }
    return [string]$value
}

$platformDir = Join-Path $root 'agent-platform'
if (-not (Test-Path -LiteralPath (Join-Path $platformDir 'craftpilot_platform'))) {
    throw "agent-platform/ is missing under $root"
}
$venvPython = Join-Path $platformDir '.venv/Scripts/python.exe'
$python = if ($env:CRAFTPILOT_AGENT_PYTHON) { $env:CRAFTPILOT_AGENT_PYTHON }
    elseif (Test-Path -LiteralPath $venvPython) { $venvPython }
    else { 'python' }

$pgPort = Resolve-LocalSetting 'CRAFTPILOT_POSTGRES_PORT' '15432'
$pgUser = Resolve-LocalSetting 'CRAFTPILOT_POSTGRES_USER'
$pgPassword = Resolve-LocalSetting 'CRAFTPILOT_POSTGRES_PASSWORD'
$agentDb = Resolve-LocalSetting 'CRAFTPILOT_AGENT_POSTGRES_DB' 'craftpilot_agent'
$businessBase = Resolve-LocalSetting 'CRAFTPILOT_BUSINESS_BASE_URL' 'http://127.0.0.1:18081'
$apiSecret = Resolve-LocalSetting 'CRAFTPILOT_AGENT_API_SECRET'
$workerSecret = Resolve-LocalSetting 'CRAFTPILOT_INTERNAL_WORKER_SECRET'
$runTokenKey = Resolve-LocalSetting 'CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY'
$chatBase = Resolve-LocalSetting 'CRAFTPILOT_CHAT_BASE_URL' (Resolve-LocalSetting 'CRAFTPILOT_OPENAI_BASE_URL' 'https://api.openai.com')
$chatKey = Resolve-LocalSetting 'CRAFTPILOT_CHAT_API_KEY' (Resolve-LocalSetting 'CRAFTPILOT_OPENAI_API_KEY' '')
$chatModel = Resolve-LocalSetting 'CRAFTPILOT_CHAT_MODEL' 'gpt-4o-mini'
$agentHost = Resolve-LocalSetting 'CRAFTPILOT_AGENT_HOST' '127.0.0.1'
$agentPort = Resolve-LocalSetting 'CRAFTPILOT_AGENT_PORT' '18082'

if ([string]::IsNullOrWhiteSpace($chatKey)) {
    throw 'Set CRAFTPILOT_CHAT_API_KEY or CRAFTPILOT_OPENAI_API_KEY before starting the agent platform.'
}

# Ensure the Agent DB exists on the same Postgres instance (idempotent for already-initialized volumes).
$exists = (Invoke-CraftPilotCompose exec -T postgres `
    psql -U postgres -d postgres -v ON_ERROR_STOP=1 -Atqc "SELECT 1 FROM pg_database WHERE datname = '$agentDb'").Trim()
if (-not $exists) {
    Write-Host "Creating database $agentDb ..."
    Invoke-CraftPilotCompose exec -T postgres sh -lc `
        "psql -U postgres -d postgres -v ON_ERROR_STOP=1 -c `"CREATE DATABASE $agentDb OWNER $pgUser;`""
}

$agentDatabaseUrl = "postgresql://${pgUser}:${pgPassword}@127.0.0.1:${pgPort}/${agentDb}"
$promptHash = Get-JsonField "$businessBase/internal/v1/agent-specs/research" $workerSecret 'contentHash'
$toolsHash = Get-JsonField "$businessBase/internal/v1/tool-release" $workerSecret 'contentHash'
Write-Host "Pinned research prompt hash: $promptHash"
Write-Host "Pinned tools hash: $toolsHash"

Push-Location $platformDir
try {
    & $python -m alembic -x "url=$agentDatabaseUrl" upgrade head
    if ($LASTEXITCODE -ne 0) { throw "Alembic upgrade failed with exit $LASTEXITCODE." }

    $previous = @{}
    $settings = @{
        CRAFTPILOT_AGENT_DATABASE_URL = $agentDatabaseUrl
        CRAFTPILOT_AGENT_API_SECRET = $apiSecret
        CRAFTPILOT_INTERNAL_WORKER_SECRET = $workerSecret
        CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY = $runTokenKey
        CRAFTPILOT_BUSINESS_BASE_URL = $businessBase
        CRAFTPILOT_CHAT_BASE_URL = $chatBase
        CRAFTPILOT_CHAT_API_KEY = $chatKey
        CRAFTPILOT_CHAT_MODEL = $chatModel
        CRAFTPILOT_AGENT_HOST = $agentHost
        CRAFTPILOT_AGENT_PORT = $agentPort
        CRAFTPILOT_AGENT_EXPECTED_PROMPT_HASH = $promptHash
        CRAFTPILOT_AGENT_EXPECTED_TOOLS_HASH = $toolsHash
        PYTHONUNBUFFERED = '1'
    }
    try {
        foreach ($name in $settings.Keys) {
            $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
            [Environment]::SetEnvironmentVariable($name, $settings[$name], 'Process')
        }
        & $python -m craftpilot_platform
        if ($LASTEXITCODE -ne 0) {
            throw "Agent platform exited with code $LASTEXITCODE (hash mismatch or Java unreachable also fail here; Java is not used as a fallback)."
        }
    } finally {
        foreach ($name in $previous.Keys) {
            [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process')
        }
    }
} finally {
    Pop-Location
}
