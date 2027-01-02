# SPDX-License-Identifier: MIT
param(
  [string]$ConfigPath = (Join-Path $env:USERPROFILE ".steadtrack-executor\config.env"),
  [switch]$Once
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path -LiteralPath $ConfigPath)) {
  Write-Error "[steadtrack-heartbeat] 配置文件不存在: $ConfigPath"
  exit 1
}

$cfg = @{}
foreach ($rawLine in Get-Content -LiteralPath $ConfigPath -Encoding UTF8) {
  $line = $rawLine.Trim()
  if (-not $line -or $line.StartsWith("#")) { continue }
  $eq = $line.IndexOf("=")
  if ($eq -le 0) { continue }
  $k = $line.Substring(0, $eq).Trim()
  $v = $line.Substring($eq + 1).Trim()
  $cfg[$k] = $v
}

$baseUrl = ($cfg["STEADTRACK_BASE_URL"] -as [string]).TrimEnd("/")
$token = ($cfg["STEADTRACK_EXECUTOR_TOKEN"] -as [string])
$client = if ($cfg["STEADTRACK_CLIENT"]) { $cfg["STEADTRACK_CLIENT"] } else { "heartbeat-daemon" }
$tlsVerify = if ($cfg["TLS_VERIFY"]) { $cfg["TLS_VERIFY"].ToLowerInvariant() } else { "true" }
$interval = 15
if ($cfg["HEARTBEAT_INTERVAL_SECONDS"]) {
  $parsed = 0
  if ([int]::TryParse($cfg["HEARTBEAT_INTERVAL_SECONDS"], [ref]$parsed) -and $parsed -ge 5) {
    $interval = $parsed
  }
}

if (-not $baseUrl -or -not $token) {
  Write-Error "[steadtrack-heartbeat] config.env 缺少 STEADTRACK_BASE_URL 或 STEADTRACK_EXECUTOR_TOKEN"
  exit 1
}

$endpoint = "$baseUrl/api/v1/ai/executor/heartbeat"
$nodeHost = $env:COMPUTERNAME
if (-not $nodeHost) { $nodeHost = [System.Net.Dns]::GetHostName() }
$arch = if ($env:PROCESSOR_ARCHITECTURE) { $env:PROCESSOR_ARCHITECTURE.ToLowerInvariant() } else { "amd64" }
$platform = "windows-$arch"

$appliedConfigVersion = $null
$appliedConfig = $null

$headers = @{
  "Authorization" = "Bearer $token"
  "Content-Type"  = "application/json"
}

Write-Output "[steadtrack-heartbeat] 已启动: endpoint=$endpoint interval=${interval}s host=$nodeHost platform=$platform"

while ($true) {
  $ts = (Get-Date).ToString("yyyy-MM-dd HH:mm:ss")
  try {
    $payloadObj = @{
      capabilities = @{
        hostname          = $nodeHost
        platform          = $platform
        client            = $client
        version           = "1.1.0"
        daemon            = "heartbeat-ps1"
        supportsHotConfig = $true
      }
    }
    if ($null -ne $appliedConfigVersion) {
      $payloadObj["appliedConfigVersion"] = $appliedConfigVersion
    }
    if ($null -ne $appliedConfig) {
      $payloadObj["appliedConfig"] = $appliedConfig
    }
    $body = $payloadObj | ConvertTo-Json -Depth 6 -Compress

    if ($tlsVerify -eq "false") {
      if ($PSVersionTable.PSVersion.Major -ge 7) {
        $resp = Invoke-RestMethod -Uri $endpoint -Method Post -Headers $headers -Body $body -TimeoutSec 15 -SkipCertificateCheck
      } else {
        [System.Net.ServicePointManager]::ServerCertificateValidationCallback = { $true }
        $resp = Invoke-RestMethod -Uri $endpoint -Method Post -Headers $headers -Body $body -TimeoutSec 15
      }
    } else {
      $resp = Invoke-RestMethod -Uri $endpoint -Method Post -Headers $headers -Body $body -TimeoutSec 15
    }

    $data = if ($resp -and $resp.PSObject.Properties["data"]) { $resp.data } else { $null }
    if ($data) {
      if ($data.PSObject.Properties["heartbeatIntervalSeconds"] -and [int]$data.heartbeatIntervalSeconds -ge 5) {
        $interval = [int]$data.heartbeatIntervalSeconds
      }
      if ($data.PSObject.Properties["configVersion"] -and $null -ne $data.configVersion) {
        $nextVersion = [long]0
        if ([long]::TryParse([string]$data.configVersion, [ref]$nextVersion) -and $nextVersion -ge 1) {
          if ($appliedConfigVersion -ne $nextVersion) {
            $appliedConfigVersion = $nextVersion
            if ($data.PSObject.Properties["desiredConfig"] -and $null -ne $data.desiredConfig) {
              $dc = $data.desiredConfig
              $appliedConfig = @{
                maxConcurrency   = $dc.maxConcurrency
                scheduleWindow   = $dc.scheduleWindow
                scheduleTimezone = $dc.scheduleTimezone
                nightAutoAdvance = [bool]$dc.nightAutoAdvance
                drainMode        = [bool]$dc.drainMode
              }
            }
            Write-Output "[$ts] config hot-reloaded version=$appliedConfigVersion etag=$($data.configEtag)"
          }
        }
      }
    }
    Write-Output "[$ts] heartbeat ok"
  } catch {
    Write-Warning "[$ts] heartbeat failed: $($_.Exception.Message)"
  }
  if ($Once) {
    break
  }
  Start-Sleep -Seconds $interval
}
