# SPDX-License-Identifier: MIT
param(
  [string]$ConfigPath = (Join-Path $env:USERPROFILE ".steadtrack-executor\config.env"),
  [switch]$Once
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path -LiteralPath $ConfigPath)) {
  Write-Error "[steadtrack-agent] 配置文件不存在: $ConfigPath"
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
$nodeName = if ($cfg["STEADTRACK_EXECUTOR_NODE_NAME"]) { $cfg["STEADTRACK_EXECUTOR_NODE_NAME"] } else { $env:COMPUTERNAME }
$client = if ($cfg["STEADTRACK_CLIENT"]) { $cfg["STEADTRACK_CLIENT"] } else { "antigravity" }
$tlsVerify = if ($cfg["TLS_VERIFY"]) { $cfg["TLS_VERIFY"].ToLowerInvariant() } else { "true" }
$enableClaim = if ($cfg["ENABLE_CLAIM"]) { $cfg["ENABLE_CLAIM"].ToLowerInvariant() -eq "true" } else { $false }
$enableAutoExec = if ($cfg["ENABLE_AUTO_EXEC"]) { $cfg["ENABLE_AUTO_EXEC"].ToLowerInvariant() -eq "true" } else { $true }
$maxConcurrency = 1
$rawMaxConc = if ($cfg["STEADTRACK_EXECUTOR_MAX_CONCURRENCY"]) { $cfg["STEADTRACK_EXECUTOR_MAX_CONCURRENCY"] } else { $cfg["MAX_CONCURRENCY"] }
if ($rawMaxConc) {
  $parsedMax = 0
  if ([int]::TryParse($rawMaxConc, [ref]$parsedMax) -and $parsedMax -ge 1) {
    $maxConcurrency = [Math]::Min($parsedMax, 10)
  }
}
$keepWorktrees = if ($cfg["KEEP_WORKTREES"]) { $cfg["KEEP_WORKTREES"].ToLowerInvariant() -eq "true" } else { $false }
$agyExe = if ($cfg["AGY_EXE"]) { $cfg["AGY_EXE"] } else { "agy" }
$sshKey = if ($cfg["GIT_SSH_KEY"]) { $cfg["GIT_SSH_KEY"] } else { "" }
$repoRoot = if ($cfg["STEADTRACK_REPO_ROOT"]) { $cfg["STEADTRACK_REPO_ROOT"] } else { Join-Path (Split-Path -Parent $ConfigPath) "repo" }
$wtRoot = if ($cfg["STEADTRACK_WORKTREE_ROOT"]) { $cfg["STEADTRACK_WORKTREE_ROOT"] } else { Join-Path (Split-Path -Parent $ConfigPath) "worktrees" }
$interval = 15
if ($cfg["HEARTBEAT_INTERVAL_SECONDS"]) {
  $parsed = 0
  if ([int]::TryParse($cfg["HEARTBEAT_INTERVAL_SECONDS"], [ref]$parsed) -and $parsed -ge 2) {
    $interval = $parsed
  }
}

if (-not $baseUrl -or -not $token) {
  Write-Error "[steadtrack-agent] config.env 缺少 STEADTRACK_BASE_URL 或 STEADTRACK_EXECUTOR_TOKEN"
  exit 1
}

$baseDir = Split-Path -Parent $ConfigPath
$inboxDir = Join-Path $baseDir "inbox"
$doneDir = Join-Path $baseDir "done"
$failedDir = Join-Path $baseDir "failed"
$runsDir = Join-Path $baseDir "runs"
foreach ($d in @($inboxDir, $doneDir, $failedDir, $runsDir)) {
  if (-not (Test-Path -LiteralPath $d)) {
    New-Item -ItemType Directory -Path $d -Force | Out-Null
  }
}

$heartbeatEndpoint = "$baseUrl/api/v1/ai/executor/heartbeat"
$claimEndpoint = "$baseUrl/api/v1/ai/executor/claim"
$nodeHost = if ($env:COMPUTERNAME) { $env:COMPUTERNAME } else { [System.Net.Dns]::GetHostName() }
$arch = if ($env:PROCESSOR_ARCHITECTURE) { $env:PROCESSOR_ARCHITECTURE.ToLowerInvariant() } else { "amd64" }
$platform = "windows-$arch"
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)

# 运行期可热加载的节点配置状态
$script:maxConcurrency = $maxConcurrency
$script:interval = $interval
$script:drainMode = $false
$script:scheduleWindow = $null
$script:scheduleTimezone = "Asia/Shanghai"
$script:nightAutoAdvance = $false
$script:withinScheduleWindow = $true
$script:runtimeConfig = @{}
$script:appliedConfigVersion = $null
$script:appliedConfigEtag = $null
$script:cancelJobIds = @()

$headers = @{
  "Authorization" = "Bearer $token"
  "Content-Type"  = "application/json; charset=utf-8"
}

function Parse-IntOpt($Value) {
  if ($null -eq $Value -or $Value -is [bool]) { return $null }
  if ($Value -is [int] -or $Value -is [long]) { return [int]$Value }
  $text = ([string]$Value).Trim()
  if (-not $text) { return $null }
  $parsed = 0
  if ([int]::TryParse($text, [ref]$parsed)) {
    return $parsed
  }
  return $null
}

function Get-ReasoningEffortLevel {
  # auto/未配置/非法值不传 --effort，使用 agy 自身默认推理强度
  if ($script:runtimeConfig.ContainsKey("reasoningEffort")) {
    $effort = ([string]$script:runtimeConfig["reasoningEffort"]).Trim().ToLowerInvariant()
    if ($effort -in @("low", "medium", "high", "xhigh")) {
      return $effort
    }
  }
  return ""
}

function ConvertTo-PlainHashtable($Obj) {
  if ($null -eq $Obj) { return @{} }
  if ($Obj -is [hashtable]) { return $Obj }
  $map = @{}
  if ($Obj -is [System.Management.Automation.PSObject]) {
    foreach ($prop in $Obj.PSObject.Properties) {
      $val = $prop.Value
      if ($val -is [System.Management.Automation.PSCustomObject]) {
        $map[$prop.Name] = ConvertTo-PlainHashtable $val
      } elseif ($val -is [System.Collections.IEnumerable] -and -not ($val -is [string])) {
        $list = @()
        foreach ($item in $val) {
          if ($item -is [System.Management.Automation.PSCustomObject]) {
            $list += ,(ConvertTo-PlainHashtable $item)
          } else {
            $list += ,$item
          }
        }
        $map[$prop.Name] = $list
      } else {
        $map[$prop.Name] = $val
      }
    }
  }
  return $map
}

function Get-AppliedConfigSummary() {
  $summary = @{
    maxConcurrency   = $script:maxConcurrency
    scheduleWindow   = $script:scheduleWindow
    scheduleTimezone = $script:scheduleTimezone
    nightAutoAdvance = $script:nightAutoAdvance
    drainMode        = $script:drainMode
  }
  if ($script:runtimeConfig -and $script:runtimeConfig.Count -gt 0) {
    foreach ($key in @(
      "executionMode", "cliEngine", "defaultModel", "reasoningEffort",
      "jobTimeoutMinutes", "allowedStages", "projectTags", "qualityGates", "deliveryStrategy"
    )) {
      if ($script:runtimeConfig.ContainsKey($key)) {
        $summary[$key] = $script:runtimeConfig[$key]
      }
    }
  }
  return $summary
}

function Build-HeartbeatBody() {
  $stages = @("CODING", "TESTING", "ACCEPTANCE", "RELEASE")
  if ($script:runtimeConfig.ContainsKey("allowedStages") -and $script:runtimeConfig["allowedStages"]) {
    $customStages = @($script:runtimeConfig["allowedStages"] | Where-Object { $_ })
    if ($customStages.Count -gt 0) {
      $stages = $customStages
    }
  }
  $body = @{
    capabilities = @{
      hostname          = $nodeHost
      platform          = $platform
      client            = $client
      version           = "2.2.0"
      daemon            = "agy-auto-executor-ps1"
      mode              = "auto-exec"
      maxConcurrency    = $script:maxConcurrency
      supportsClaim     = $enableClaim
      supportsAuto      = $enableAutoExec
      supportsCancel    = $true
      supportsHotConfig = $true
      stages            = $stages
    }
  }
  if ($null -ne $script:appliedConfigVersion) {
    $body["appliedConfigVersion"] = $script:appliedConfigVersion
    $body["appliedConfig"] = Get-AppliedConfigSummary
  }
  return ($body | ConvertTo-Json -Depth 8 -Compress)
}

function Apply-RemoteConfig($Resp) {
  if ($null -eq $Resp) { return $false }
  $hbData = if ($null -ne $Resp.PSObject.Properties["data"] -and $null -ne $Resp.data) { $Resp.data } else { $Resp }
  if ($null -eq $hbData) { return $false }

  # 解析服务端下发的取消任务列表
  if ($null -ne $hbData.PSObject.Properties["cancelJobIds"] -and $null -ne $hbData.cancelJobIds) {
    $script:cancelJobIds = @($hbData.cancelJobIds | ForEach-Object { [string]$_ })
  } else {
    $script:cancelJobIds = @()
  }

  # 热更新心跳周期
  if ($null -ne $hbData.PSObject.Properties["heartbeatIntervalSeconds"]) {
    $hbInterval = Parse-IntOpt $hbData.heartbeatIntervalSeconds
    if ($null -ne $hbInterval -and $hbInterval -ge 2) {
      $script:interval = $hbInterval
    }
  }

  # 兼容顶层 withinScheduleWindow 字段
  if ($null -ne $hbData.PSObject.Properties["withinScheduleWindow"] -and $null -ne $hbData.withinScheduleWindow) {
    $script:withinScheduleWindow = [bool]$hbData.withinScheduleWindow
  }

  $desiredProp = $hbData.PSObject.Properties["desiredConfig"]
  if ($null -eq $desiredProp -or $null -eq $desiredProp.Value) {
    return $false
  }
  $desired = $desiredProp.Value
  $prevVersion = $script:appliedConfigVersion

  if ($null -ne $desired.PSObject.Properties["maxConcurrency"]) {
    $mc = Parse-IntOpt $desired.maxConcurrency
    if ($null -ne $mc) {
      $script:maxConcurrency = [Math]::Max(1, [Math]::Min(10, $mc))
    }
  }
  if ($null -ne $desired.PSObject.Properties["drainMode"] -and $null -ne $desired.drainMode) {
    $script:drainMode = [bool]$desired.drainMode
  }
  if ($null -ne $desired.PSObject.Properties["scheduleWindow"]) {
    $win = [string]$desired.scheduleWindow
    $script:scheduleWindow = if ($win.Trim()) { $win.Trim() } else { $null }
  }
  if ($null -ne $desired.PSObject.Properties["scheduleTimezone"]) {
    $tz = [string]$desired.scheduleTimezone
    if ($tz.Trim()) { $script:scheduleTimezone = $tz.Trim() }
  }
  if ($null -ne $desired.PSObject.Properties["nightAutoAdvance"] -and $null -ne $desired.nightAutoAdvance) {
    $script:nightAutoAdvance = [bool]$desired.nightAutoAdvance
  }
  if ($null -ne $desired.PSObject.Properties["withinScheduleWindow"] -and $null -ne $desired.withinScheduleWindow) {
    $script:withinScheduleWindow = [bool]$desired.withinScheduleWindow
  }
  if ($null -ne $desired.PSObject.Properties["runtimeConfig"] -and $null -ne $desired.runtimeConfig) {
    $script:runtimeConfig = ConvertTo-PlainHashtable $desired.runtimeConfig
  }

  if ($null -ne $hbData.PSObject.Properties["configVersion"]) {
    $ver = Parse-IntOpt $hbData.configVersion
    if ($null -ne $ver -and $ver -ge 1) {
      $script:appliedConfigVersion = $ver
    }
  }
  if ($null -ne $hbData.PSObject.Properties["configEtag"]) {
    $etag = [string]$hbData.configEtag
    if ($etag.Trim()) { $script:appliedConfigEtag = $etag.Trim() }
  }

  $changed = ($script:appliedConfigVersion -ne $prevVersion)
  if ($changed) {
    $winLabel = if ($script:scheduleWindow) { $script:scheduleWindow } else { "全天" }
    Write-Output "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [hot-config] 热加载节点配置成功 version=$($script:appliedConfigVersion) maxConcurrency=$($script:maxConcurrency) drain=$($script:drainMode) withinWindow=$($script:withinScheduleWindow) window=$winLabel"
  }
  return $changed
}

function Test-CanClaim() {
  if ($script:drainMode -or -not $script:withinScheduleWindow) {
    return $false
  }
  $execMode = ""
  if ($script:runtimeConfig.ContainsKey("executionMode") -and $script:runtimeConfig["executionMode"]) {
    $execMode = ([string]$script:runtimeConfig["executionMode"]).Trim().ToLowerInvariant()
  }
  if ($execMode -eq "inbox-queue") {
    return $false
  }
  return $true
}

function Invoke-SteadTrackPost([string]$Url, [string]$BodyJson) {
  $bytes = [System.Text.Encoding]::UTF8.GetBytes($BodyJson)
  if ($tlsVerify -eq "false") {
    if ($PSVersionTable.PSVersion.Major -ge 7) {
      return Invoke-RestMethod -Uri $Url -Method Post -Headers $headers -Body $bytes -TimeoutSec 20 -SkipCertificateCheck
    } else {
      [System.Net.ServicePointManager]::ServerCertificateValidationCallback = { $true }
      return Invoke-RestMethod -Uri $Url -Method Post -Headers $headers -Body $bytes -TimeoutSec 20
    }
  }
  return Invoke-RestMethod -Uri $Url -Method Post -Headers $headers -Body $bytes -TimeoutSec 20
}

function Send-Heartbeat() {
  $bodyJson = Build-HeartbeatBody
  $resp = Invoke-SteadTrackPost -Url $heartbeatEndpoint -BodyJson $bodyJson
  $null = Apply-RemoteConfig -Resp $resp
  return $resp
}

function Get-GitRepoMutexName([string]$RepoPath) {
  $normalized = [System.IO.Path]::GetFullPath($RepoPath).TrimEnd('\', '/').ToLowerInvariant()
  $sha = [System.Security.Cryptography.SHA256]::Create()
  try {
    $hashBytes = $sha.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($normalized))
    $hashHex = ([System.BitConverter]::ToString($hashBytes) -replace '-', '').Substring(0, 16)
    return "Local\SteadTrackGitRepoLock-$hashHex"
  } finally {
    $sha.Dispose()
  }
}

function Invoke-WithGitRepoLock([string]$RepoPath, [scriptblock]$Action, [int]$TimeoutSeconds = 300) {
  $lockName = Get-GitRepoMutexName -RepoPath $RepoPath
  $mutex = New-Object System.Threading.Mutex($false, $lockName)
  $acquired = $false
  try {
    try {
      $acquired = $mutex.WaitOne([TimeSpan]::FromSeconds($TimeoutSeconds))
    } catch [System.Threading.AbandonedMutexException] {
      $acquired = $true
    }
    if (-not $acquired) {
      throw "等待共享仓库互斥锁超时 (${TimeoutSeconds}s, lock=$lockName, repo=$RepoPath)"
    }
    return (& $Action)
  } finally {
    if ($acquired) {
      try { $mutex.ReleaseMutex() } catch {}
    }
    $mutex.Dispose()
  }
}

function Remove-TaskWorktree([string]$RepoPath, [string]$WtPath) {
  if (-not $WtPath) { return }
  Invoke-WithGitRepoLock -RepoPath $RepoPath -Action {
    # 先移除 node_modules Junction 链接点本身，严禁递归触及主仓库 node_modules
    $wtNm = Join-Path $WtPath "frontend\node_modules"
    if (Test-Path -LiteralPath $wtNm) {
      try {
        $item = Get-Item -LiteralPath $wtNm -Force -ErrorAction SilentlyContinue
        if ($item -and ($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint)) {
          [System.IO.Directory]::Delete($wtNm)
        }
      } catch {
        Write-Warning "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [worktree] 移除 Junction 失败 path=${wtNm}: $($_.Exception.Message)"
      }
    }

    if (Test-Path -LiteralPath $RepoPath) {
      for ($attempt = 1; $attempt -le 3; $attempt++) {
        & git -C $RepoPath worktree remove --force $WtPath 2>$null
        if ($LASTEXITCODE -eq 0 -or -not (Test-Path -LiteralPath $WtPath)) { break }
        Start-Sleep -Milliseconds (200 * $attempt)
      }
    }

    if (Test-Path -LiteralPath $WtPath) {
      for ($attempt = 1; $attempt -le 3; $attempt++) {
        try {
          Remove-Item -LiteralPath $WtPath -Recurse -Force -ErrorAction Stop
          break
        } catch {
          if ($attempt -eq 3) {
            Write-Warning "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [worktree] 清理工作树目录失败 path=${WtPath}: $($_.Exception.Message)"
          } else {
            Start-Sleep -Milliseconds (250 * $attempt)
          }
        }
      }
    }

    if (Test-Path -LiteralPath $RepoPath) {
      & git -C $RepoPath worktree prune 2>$null
    }
  } | Out-Null
}

function Ensure-SharedNodeModules([string]$RepoPath, [string]$WtPath) {
  $wtFrontend = Join-Path $WtPath "frontend"
  $wtNm = Join-Path $wtFrontend "node_modules"
  $mainNm = Join-Path $RepoPath "frontend\node_modules"
  if (-not (Test-Path -LiteralPath $wtFrontend) -or -not (Test-Path -LiteralPath $mainNm)) {
    return
  }
  Invoke-WithGitRepoLock -RepoPath $RepoPath -Action {
    if (-not (Test-Path -LiteralPath $wtNm)) {
      try {
        New-Item -ItemType Junction -Path $wtNm -Target $mainNm -ErrorAction Stop | Out-Null
      } catch {
        if (-not (Test-Path -LiteralPath $wtNm)) {
          throw
        }
      }
    }
  } | Out-Null
}

function Send-JobEvent([string]$JobId, [string]$EventType, [string]$Message, [hashtable]$Data = @{}) {
  $url = "$baseUrl/api/v1/ai/executor/jobs/$JobId/events"
  $body = @{
    eventType = $EventType
    message   = $Message
    data      = $Data
  } | ConvertTo-Json -Depth 6 -Compress
  try {
    $resp = Invoke-SteadTrackPost -Url $url -BodyJson $body
    return $resp.data
  } catch {
    Write-Warning "[event-failed] job=$JobId err=$($_.Exception.Message)"
    return $null
  }
}

function Complete-Job([string]$JobId, [string]$Summary, [hashtable]$Output = @{}) {
  $url = "$baseUrl/api/v1/ai/executor/jobs/$JobId/complete"
  $body = @{
    summary = $Summary
    result  = $Output
  } | ConvertTo-Json -Depth 6 -Compress
  return Invoke-SteadTrackPost -Url $url -BodyJson $body
}

function Fail-Job([string]$JobId, [string]$ErrorCode, [string]$ErrorMessage) {
  $url = "$baseUrl/api/v1/ai/executor/jobs/$JobId/fail"
  $trimmedMsg = if ($ErrorMessage.Length -gt 3500) { $ErrorMessage.Substring($ErrorMessage.Length - 3500) } else { $ErrorMessage }
  $body = @{
    errorCode    = $ErrorCode
    errorMessage = $trimmedMsg
    retryable    = $false
  } | ConvertTo-Json -Depth 5 -Compress
  return Invoke-SteadTrackPost -Url $url -BodyJson $body
}

function Move-JobFiles([string]$JsonPath, [string]$TargetDir) {
  $baseName = [System.IO.Path]::GetFileNameWithoutExtension($JsonPath)
  $parent = Split-Path -Parent $JsonPath
  foreach ($ext in @(".json", ".md")) {
    $src = Join-Path $parent ($baseName + $ext)
    if (Test-Path -LiteralPath $src) {
      Move-Item -LiteralPath $src -Destination (Join-Path $TargetDir ($baseName + $ext)) -Force
    }
  }
}

$mutexName = "Local\SteadTrackExecutorDaemon-$nodeName"
$createdNew = $false
$script:instanceMutex = New-Object System.Threading.Mutex($true, $mutexName, [ref]$createdNew)
if (-not $createdNew) {
  Write-Output "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [steadtrack-agent] 检测到已有实例在运行 (mutex=$mutexName)，本次启动直接退出。"
  exit 0
}

function Get-GitLabConfig() {
  $glCfg = @{}
  foreach ($k in @("GITLAB_BASE_URL", "GITLAB_PROJECT_ID", "GITLAB_DEV_TOKEN", "GITLAB_APPROVER_TOKEN")) {
    if ($cfg.ContainsKey($k) -and $cfg[$k]) {
      $glCfg[$k] = [string]$cfg[$k]
    }
  }
  $fallbackPath = Join-Path $env:USERPROFILE ".steadtrack\runner\config.env"
  if ((-not $glCfg["GITLAB_BASE_URL"] -or -not $glCfg["GITLAB_DEV_TOKEN"]) -and (Test-Path -LiteralPath $fallbackPath)) {
    foreach ($rawLine in Get-Content -LiteralPath $fallbackPath -Encoding UTF8) {
      $line = $rawLine.Trim()
      if (-not $line -or $line.StartsWith("#")) { continue }
      $eq = $line.IndexOf("=")
      if ($eq -le 0) { continue }
      $k = $line.Substring(0, $eq).Trim()
      if ($k -in @("GITLAB_BASE_URL", "GITLAB_PROJECT_ID", "GITLAB_DEV_TOKEN", "GITLAB_APPROVER_TOKEN")) {
        $v = $line.Substring($eq + 1).Trim().Trim('"').Trim("'")
        if ($v -and -not $glCfg[$k]) {
          $glCfg[$k] = $v
        }
      }
    }
  }
  return $glCfg
}

function Resolve-GitLabProjectRef($job, $glCfg) {
  if ($null -ne $job.payload -and $job.payload.gitlabProjectId) {
    return [string]$job.payload.gitlabProjectId
  }
  if ($glCfg["GITLAB_PROJECT_ID"]) {
    return [string]$glCfg["GITLAB_PROJECT_ID"]
  }
  $repoUrl = ""
  if ($null -ne $job.payload -and $job.payload.repositoryUrl) {
    $repoUrl = [string]$job.payload.repositoryUrl
  }
  if ($repoUrl -match 'https?://[^/]+/(.+?)(?:\.git)?/?$') {
    return [System.Uri]::EscapeDataString($matches[1])
  }
  $projKey = if ($job.projectKey) { [string]$job.projectKey } else { "" }
  if ($projKey -eq "STEADTRACK") {
    return "6"
  }
  return ""
}

function Invoke-GitLabApi([string]$Method, [string]$Url, [string]$GlToken, [string]$BodyJson = "") {
  $glHeaders = @{
    "PRIVATE-TOKEN" = $GlToken
  }
  $params = @{
    Uri        = $Url
    Method     = $Method
    Headers    = $glHeaders
    TimeoutSec = 20
  }
  if ($BodyJson) {
    $glHeaders["Content-Type"] = "application/json; charset=utf-8"
    $params["Body"] = [System.Text.Encoding]::UTF8.GetBytes($BodyJson)
  }
  if ($tlsVerify -eq "false") {
    if ($PSVersionTable.PSVersion.Major -ge 7) {
      $params["SkipCertificateCheck"] = $true
    } else {
      [System.Net.ServicePointManager]::ServerCertificateValidationCallback = { $true }
    }
  }
  return Invoke-RestMethod @params
}

function Ensure-GitLabMr([string]$GlBase, [string]$ProjectRef, [string]$DevToken, [string]$SourceBranch, [string]$TargetBranch, [string]$ItemKey, [string]$ItemTitle) {
  $srcEnc = [System.Uri]::EscapeDataString($SourceBranch)
  $tgtEnc = [System.Uri]::EscapeDataString($TargetBranch)
  $listUrl = "$GlBase/api/v4/projects/$ProjectRef/merge_requests?state=opened&source_branch=$srcEnc&target_branch=$tgtEnc&per_page=10"
  $existing = Invoke-GitLabApi -Method "Get" -Url $listUrl -GlToken $DevToken
  if ($existing -and @($existing).Count -gt 0) {
    return @($existing)[0]
  }
  $mrTitle = if ($ItemTitle) { "${ItemKey}: $ItemTitle" } else { $ItemKey }
  $body = @{
    source_branch        = $SourceBranch
    target_branch        = $TargetBranch
    title                = $mrTitle
    description          = "由 SteadTrack AI 自动化（$nodeName）创建，关联工作项 ``$ItemKey``。"
    remove_source_branch = $false
  } | ConvertTo-Json -Compress
  $createUrl = "$GlBase/api/v4/projects/$ProjectRef/merge_requests"
  return Invoke-GitLabApi -Method "Post" -Url $createUrl -GlToken $DevToken -BodyJson $body
}

function Invoke-ReleaseJob($job, [string]$JsonPath) {
  $jobId = [string]$job.id
  $itemKey = if ($job.itemKey) { [string]$job.itemKey } else { "unknown" }
  $itemTitle = if ($job.itemTitle) { [string]$job.itemTitle } else { "" }
  $branch = if ($null -ne $job.payload -and $job.payload.branch) { [string]$job.payload.branch } else { "agent/$itemKey" }
  $baseBranch = if ($null -ne $job.payload -and $job.payload.baseBranch) { [string]$job.payload.baseBranch } else { "main" }
  $wtPath = Join-Path $wtRoot ("{0}-job{1}" -f $itemKey, $jobId)
  if (-not (Test-Path -LiteralPath $wtPath)) {
    $legacyWt = Join-Path $wtRoot $itemKey
    if (Test-Path -LiteralPath $legacyWt) {
      $wtPath = $legacyWt
    }
  }
  $runLog = Join-Path $runsDir ("job-{0}-{1}.log" -f $jobId, $itemKey)
  $ts = (Get-Date).ToString("yyyy-MM-dd HH:mm:ss")
  $mergeApproved = $false
  if ($null -ne $job.payload -and $null -ne $job.payload.mergeApproved) {
    $mergeApproved = [bool]$job.payload.mergeApproved
  } elseif ($null -ne $job.mergeApproved) {
    $mergeApproved = [bool]$job.mergeApproved
  }

  $env:GIT_SSH_COMMAND = "ssh -i $sshKey -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new"
  Write-Information -MessageData "[$ts] [release] 处理 RELEASE 阶段 jobId=$jobId itemKey=$itemKey branch=$branch -> $baseBranch mergeApproved=$mergeApproved" -InformationAction Continue

  try {
    if (-not (Test-Path -LiteralPath $repoRoot)) {
      throw "未找到项目仓库路径: $repoRoot"
    }
    Invoke-WithGitRepoLock -RepoPath $repoRoot -Action {
      & git -C $repoRoot fetch origin $baseBranch --prune 2>&1 | Out-File -FilePath $runLog -Encoding utf8
      if ($LASTEXITCODE -ne 0) {
        throw "git fetch origin $baseBranch 失败 (exit=$LASTEXITCODE)"
      }
    } | Out-Null

    $commitSha = ""
    if (Test-Path -LiteralPath $wtPath) {
      $commitSha = ((& git -C $wtPath rev-parse HEAD) -join "").Trim()
    } else {
      $commitSha = Invoke-WithGitRepoLock -RepoPath $repoRoot -Action {
        & git -C $repoRoot fetch origin $branch --prune 2>&1 | Out-File -FilePath $runLog -Append -Encoding utf8
        return ((& git -C $repoRoot rev-parse "origin/$branch" 2>$null) -join "").Trim()
      }
    }
    if (-not $commitSha) {
      throw "未找到分支 $branch 的提交记录，无法完成 RELEASE 阶段"
    }

    $repoWebUrl = "https://gitlab.example.com/example-group/steadtrack"
    if ($null -ne $job.payload -and $job.payload.repositoryUrl) {
      $repoWebUrl = ([string]$job.payload.repositoryUrl) -replace '\.git$', ''
      $repoWebUrl = $repoWebUrl.TrimEnd("/")
    }
    $mrUrl = "$repoWebUrl/-/merge_requests/new?merge_request%5Bsource_branch%5D=$([System.Uri]::EscapeDataString($branch))"

    $glCfg = Get-GitLabConfig
    $glBase = if ($glCfg["GITLAB_BASE_URL"]) { ([string]$glCfg["GITLAB_BASE_URL"]).TrimEnd("/") } else { "" }
    $glDevToken = [string]$glCfg["GITLAB_DEV_TOKEN"]
    $glApproverToken = if ($glCfg["GITLAB_APPROVER_TOKEN"]) { [string]$glCfg["GITLAB_APPROVER_TOKEN"] } else { $glDevToken }
    $glProjectRef = Resolve-GitLabProjectRef -job $job -glCfg $glCfg
    $mr = $null

    if (-not $mergeApproved) {
      Send-JobEvent -JobId $jobId -EventType "EXECUTOR_LOG" -Message "RELEASE 阶段无需重复编码，正在确认分支 $branch ($commitSha) 已推送并自动创建/获取 GitLab MR…" -Data @{ branch = $branch; commit = $commitSha; stage = "RELEASE" } | Out-Null
      if (Test-Path -LiteralPath $wtPath) {
        & git -C $wtPath push -u origin "HEAD:refs/heads/$branch" 2>&1 | Out-File -FilePath $runLog -Append -Encoding utf8
        if ($LASTEXITCODE -ne 0) {
          throw "git push origin $branch 失败 (exit=$LASTEXITCODE)"
        }
      }
      if ($glBase -and $glDevToken -and $glProjectRef) {
        try {
          $mr = Ensure-GitLabMr -GlBase $glBase -ProjectRef $glProjectRef -DevToken $glDevToken -SourceBranch $branch -TargetBranch $baseBranch -ItemKey $itemKey -ItemTitle $itemTitle
          if ($mr -and $mr.web_url) {
            $mrUrl = [string]$mr.web_url
          }
        } catch {
          Write-Warning "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [release] 自动创建/查询 MR 失败，降级为新建链接: $($_.Exception.Message)"
        }
      }
      $summary = "$nodeName 已就绪发布分支 $branch（commit: $commitSha），等待人工确认合并：$mrUrl"
      $null = Complete-Job -JobId $jobId -Summary $summary -Output @{
        branch    = $branch
        commitSha = $commitSha
        mrUrl     = $mrUrl
        nodeName  = $nodeName
        stage     = "RELEASE"
      }
      Move-JobFiles -JsonPath $JsonPath -TargetDir $doneDir
      Write-Information -MessageData "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [release] 已提交等待合并审批 jobId=$jobId itemKey=$itemKey commit=$commitSha mr=$mrUrl" -InformationAction Continue
      return
    }

    # 已人工批准合并：先检查分支提交是否已在 origin/$baseBranch 中
    $alreadyMerged = Invoke-WithGitRepoLock -RepoPath $repoRoot -Action {
      & git -C $repoRoot merge-base --is-ancestor $commitSha "origin/$baseBranch" 2>$null
      return ($LASTEXITCODE -eq 0)
    }
    if ($alreadyMerged) {
      $mainSha = Invoke-WithGitRepoLock -RepoPath $repoRoot -Action {
        return ((& git -C $repoRoot rev-parse "origin/$baseBranch") -join "").Trim()
      }
      $summary = "$nodeName 已核实分支 $branch（$commitSha）已合并至 origin/$baseBranch（$mainSha），发布阶段完成。"
      $null = Complete-Job -JobId $jobId -Summary $summary -Output @{
        branch      = $branch
        commitSha   = $commitSha
        mrUrl       = $mrUrl
        merged      = $true
        mergeCommit = $mainSha
        nodeName    = $nodeName
        stage       = "RELEASE"
      }
      Move-JobFiles -JsonPath $JsonPath -TargetDir $doneDir
      Write-Information -MessageData "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [release] 已核实合并完成 jobId=$jobId itemKey=$itemKey mergeCommit=$mainSha" -InformationAction Continue
      return
    }

    # 尚未合并：尝试通过 GitLab API 自动创建/获取 MR 并合并
    if ($glBase -and $glApproverToken -and $glProjectRef) {
      if (Test-Path -LiteralPath $wtPath) {
        & git -C $wtPath push -u origin "HEAD:refs/heads/$branch" 2>&1 | Out-File -FilePath $runLog -Append -Encoding utf8
      }
      $devTokForMr = if ($glDevToken) { $glDevToken } else { $glApproverToken }
      $mr = Ensure-GitLabMr -GlBase $glBase -ProjectRef $glProjectRef -DevToken $devTokForMr -SourceBranch $branch -TargetBranch $baseBranch -ItemKey $itemKey -ItemTitle $itemTitle
      if ($mr -and $mr.web_url) {
        $mrUrl = [string]$mr.web_url
      }
      $mrIid = [string]$mr.iid
      for ($try = 0; $try -lt 4; $try++) {
        $freshMr = Invoke-GitLabApi -Method "Get" -Url "$glBase/api/v4/projects/$glProjectRef/merge_requests/$mrIid" -GlToken $glApproverToken
        if ($freshMr) { $mr = $freshMr }
        $ms = [string]$mr.merge_status
        if ($ms -notin @("checking", "unchecked")) { break }
        Start-Sleep -Seconds 2
      }
      if ($mr.state -eq "merged") {
        $mainSha = Invoke-WithGitRepoLock -RepoPath $repoRoot -Action {
          & git -C $repoRoot fetch origin $baseBranch --prune 2>&1 | Out-File -FilePath $runLog -Append -Encoding utf8
          return ((& git -C $repoRoot rev-parse "origin/$baseBranch") -join "").Trim()
        }
        $summary = "$nodeName 已确认 MR !$mrIid 已合并至 origin/$baseBranch（$mainSha）：$mrUrl"
        $null = Complete-Job -JobId $jobId -Summary $summary -Output @{
          branch      = $branch
          commitSha   = $commitSha
          mrUrl       = $mrUrl
          merged      = $true
          mergeCommit = $mainSha
          nodeName    = $nodeName
          stage       = "RELEASE"
        }
        Move-JobFiles -JsonPath $JsonPath -TargetDir $doneDir
        Write-Information -MessageData "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [release] MR !$mrIid 已合并完成 jobId=$jobId itemKey=$itemKey" -InformationAction Continue
        return
      }
      if ($mr.has_conflicts -eq $true -or [string]$mr.merge_status -eq "cannot_be_merged") {
        $msg = "已收到合并审批，但 MR !$mrIid 存在合并冲突，无法自动合并至 $baseBranch。请解决冲突后重试发布：$mrUrl"
        Write-Warning "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [release-conflict] jobId=$jobId itemKey=$itemKey $msg"
        $null = Fail-Job -JobId $jobId -ErrorCode "AI_RELEASE_CONFLICT" -ErrorMessage $msg
        Move-JobFiles -JsonPath $JsonPath -TargetDir $failedDir
        return
      }
      try {
        Send-JobEvent -JobId $jobId -EventType "EXECUTOR_LOG" -Message "正在通过 GitLab API 自动合并 MR !$mrIid（$branch -> $baseBranch）：$mrUrl" -Data @{ branch = $branch; mrUrl = $mrUrl; mrIid = $mrIid; stage = "RELEASE" } | Out-Null
        $mergeBody = @{ should_remove_source_branch = $false } | ConvertTo-Json -Compress
        $mergedMr = Invoke-GitLabApi -Method "Put" -Url "$glBase/api/v4/projects/$glProjectRef/merge_requests/$mrIid/merge" -GlToken $glApproverToken -BodyJson $mergeBody
        $mainSha = Invoke-WithGitRepoLock -RepoPath $repoRoot -Action {
          & git -C $repoRoot fetch origin $baseBranch --prune 2>&1 | Out-File -FilePath $runLog -Append -Encoding utf8
          return ((& git -C $repoRoot rev-parse "origin/$baseBranch") -join "").Trim()
        }
        $mergeCommit = if ($mergedMr -and $mergedMr.merge_commit_sha) { [string]$mergedMr.merge_commit_sha } else { $mainSha }
        $summary = "$nodeName 已自动合并 MR !$mrIid（$branch -> $baseBranch，commit: $mergeCommit）：$mrUrl"
        $null = Complete-Job -JobId $jobId -Summary $summary -Output @{
          branch      = $branch
          commitSha   = $commitSha
          mrUrl       = $mrUrl
          merged      = $true
          mergeCommit = $mergeCommit
          nodeName    = $nodeName
          stage       = "RELEASE"
        }
        Move-JobFiles -JsonPath $JsonPath -TargetDir $doneDir
        Write-Information -MessageData "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [release] 已自动合并 MR !$mrIid jobId=$jobId itemKey=$itemKey mergeCommit=$mergeCommit" -InformationAction Continue
        return
      } catch {
        $mergeErr = if ($_.ErrorDetails -and $_.ErrorDetails.Message) { $_.ErrorDetails.Message } else { $_.Exception.Message }
        $msg = "已收到合并审批，尝试自动合并 MR !$mrIid 失败：$mergeErr（MR 链接：$mrUrl）"
        Write-Warning "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [release-merge-blocked] jobId=$jobId itemKey=$itemKey $msg"
        $null = Fail-Job -JobId $jobId -ErrorCode "AI_RELEASE_MERGE_BLOCKED" -ErrorMessage $msg
        Move-JobFiles -JsonPath $JsonPath -TargetDir $failedDir
        return
      }
    }

    $msg = "已收到合并审批，但分支 $branch（$commitSha）尚未合并到 origin/$baseBranch，且当前执行器未配置 GitLab API 令牌。请先在 GitLab 完成 MR 合并后再重试发布任务：$mrUrl"
    Write-Warning "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [release-not-merged] jobId=$jobId itemKey=$itemKey $msg"
    $null = Fail-Job -JobId $jobId -ErrorCode "AI_RELEASE_NOT_MERGED" -ErrorMessage $msg
    Move-JobFiles -JsonPath $JsonPath -TargetDir $failedDir
  } catch {
    $errMsg = $_.Exception.Message
    Write-Warning "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [release-failed] jobId=$jobId itemKey=$itemKey err=$errMsg"
    try { $null = Fail-Job -JobId $jobId -ErrorCode "AI_PIPELINE_FAILED" -ErrorMessage $errMsg } catch {}
    Move-JobFiles -JsonPath $JsonPath -TargetDir $failedDir
  }
}

function Start-AgyJob($job, [string]$JsonPath) {
  $jobId = [string]$job.id
  $itemKey = if ($job.itemKey) { [string]$job.itemKey } else { "unknown" }
  $itemTitle = if ($job.itemTitle) { [string]$job.itemTitle } else { "" }
  $itemDesc = if ($job.itemDescription) { [string]$job.itemDescription } else { "" }
  $projectKey = if ($job.projectKey) { [string]$job.projectKey } else { "STEADTRACK" }
  $stage = if ($job.stage) { [string]$job.stage } else { "CODING" }
  if ($stage -eq "RELEASE") {
    Invoke-ReleaseJob -job $job -JsonPath $JsonPath
    return $null
  }
  $branch = if ($null -ne $job.payload -and $job.payload.branch) { [string]$job.payload.branch } else { "agent/$itemKey" }
  $baseBranch = if ($null -ne $job.payload -and $job.payload.baseBranch) { [string]$job.payload.baseBranch } else { "main" }
  # 按 itemKey-job<jobId> 隔离工作树目录，杜绝并发与重试复写脏目录
  $wtPath = Join-Path $wtRoot ("{0}-job{1}" -f $itemKey, $jobId)
  $runLog = Join-Path $runsDir ("job-{0}-{1}.log" -f $jobId, $itemKey)
  $ts = (Get-Date).ToString("yyyy-MM-dd HH:mm:ss")

  Write-Information -MessageData "[$ts] [exec] 开始无人值守执行 jobId=$jobId itemKey=$itemKey stage=$stage" -InformationAction Continue

  if (-not (Test-Path -LiteralPath $agyExe)) {
    $msg = "未找到 agy.exe: $agyExe"
    Write-Warning "[$ts] [exec] $msg"
    $null = Fail-Job -JobId $jobId -ErrorCode "AI_EXECUTOR_MISSING_CLI" -ErrorMessage $msg
    Move-JobFiles -JsonPath $JsonPath -TargetDir $failedDir
    return $null
  }

  $env:GIT_SSH_COMMAND = "ssh -i $sshKey -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new"

  try {
    Send-JobEvent -JobId $jobId -EventType "EXECUTOR_LOG" -Message "$nodeName 启动无人值守执行（agy.exe，并发上限=$($script:maxConcurrency)）：正在准备独立工作树 $wtPath" -Data @{ branch = $branch; worktree = $wtPath; nodeName = $nodeName; maxConcurrency = $script:maxConcurrency } | Out-Null

    if (-not (Test-Path -LiteralPath $repoRoot)) {
      throw "未找到项目仓库路径: $repoRoot（当前仅支持 STEADTRACK 主仓库映射）"
    }

    if (Test-Path -LiteralPath $wtPath) {
      Remove-TaskWorktree -RepoPath $repoRoot -WtPath $wtPath
    }

    $startSha = Invoke-WithGitRepoLock -RepoPath $repoRoot -Action {
      if (-not (Test-Path -LiteralPath $wtRoot)) {
        New-Item -ItemType Directory -Path $wtRoot -Force | Out-Null
      }
      & git -C $repoRoot fetch origin $baseBranch --prune 2>&1 | Out-File -FilePath $runLog -Encoding utf8
      if ($LASTEXITCODE -ne 0) {
        throw "git fetch origin $baseBranch 失败 (exit=$LASTEXITCODE)"
      }
      & git -C $repoRoot fetch origin $branch --prune 2>&1 | Out-File -FilePath $runLog -Append -Encoding utf8
      $remoteBranchSha = ((& git -C $repoRoot rev-parse --verify "refs/remotes/origin/$branch^{commit}" 2>$null) -join "").Trim()
      $startRef = if ($remoteBranchSha) { $remoteBranchSha } else { "origin/$baseBranch" }
      # 使用 --detach --force 创建隔离工作树，避免同分支并发或残留 worktree 触发分支占用锁冲突
      & git -C $repoRoot worktree add --detach --force $wtPath $startRef 2>&1 | Out-File -FilePath $runLog -Append -Encoding utf8
      if ($LASTEXITCODE -ne 0) {
        throw "git worktree add 失败 (exit=$LASTEXITCODE)"
      }
      return ((& git -C $wtPath rev-parse HEAD) -join "").Trim()
    }

    Ensure-SharedNodeModules -RepoPath $repoRoot -WtPath $wtPath

    $timeoutArg = "25m"
    if ($script:runtimeConfig.ContainsKey("jobTimeoutMinutes")) {
      $timeoutMin = Parse-IntOpt $script:runtimeConfig["jobTimeoutMinutes"]
      if ($null -ne $timeoutMin -and $timeoutMin -ge 1 -and $timeoutMin -le 1440) {
        $timeoutArg = "${timeoutMin}m"
      }
    }

    $prompt = @"
你正在无人值守执行 SteadTrack 自动化任务，请严格在当前工作目录（$wtPath，目标分支 $branch）完成开发、验证并提交代码（不要推送、不要合并 $baseBranch、不要修改生产环境，推送与回传由外层执行器完成）。

## 任务信息
- 工作项：$itemKey（Job #$jobId）
- 项目：$projectKey
- 阶段：$stage
- 标题：$itemTitle

## 任务描述
$itemDesc

## 执行要求
1. 严格遵循仓库现有代码规范与 TypeScript/Java 强类型约定（Vue 3 <script setup lang="ts">，严禁 any；Java 遵循现有风格并补充中文 Javadoc）。
2. 如改动前端代码，使用 npm run typecheck、相关 vitest 单测与 npm run build 验证通过（如需 JDK 21，请使用环境中的 JAVA_HOME）。
3. 如改动后端代码，使用 Temurin 21 运行相关 mvn test 验证通过。
4. 完成后在当前工作区执行 git status 确认无无关文件，并 git add -A && git commit 提交改动，最后简洁输出改动清单与验证结果。
"@

    $promptSuffix = [guid]::NewGuid().ToString("N").Substring(0, 8)
    $promptFile = Join-Path $runsDir ("prompt-{0}-{1}-{2}-{3}.txt" -f $jobId, $itemKey, $PID, $promptSuffix)
    [System.IO.File]::WriteAllText($promptFile, $prompt, $utf8NoBom)

    Send-JobEvent -JobId $jobId -EventType "EXECUTOR_LOG" -Message "已就绪工作树 $wtPath，正在调用 agy.exe 自动编码与测试…" -Data @{ worktree = $wtPath; log = $runLog } | Out-Null

    $stdoutLog = Join-Path $runsDir ("agy-out-{0}-{1}.log" -f $jobId, $itemKey)
    $stderrLog = Join-Path $runsDir ("agy-err-{0}-{1}.log" -f $jobId, $itemKey)

    $agyArgs = @("--mode", "accept-edits", "--dangerously-skip-permissions", "--add-dir", $wtPath, "--output-format", "text", "--print-timeout", $timeoutArg)
    $effortLevel = Get-ReasoningEffortLevel
    if ($effortLevel) {
      $agyArgs += @("--effort", $effortLevel)
    }
    $proc = Start-Process -FilePath $agyExe `
      -ArgumentList $agyArgs `
      -WorkingDirectory $wtPath `
      -NoNewWindow `
      -PassThru `
      -RedirectStandardInput $promptFile `
      -RedirectStandardOutput $stdoutLog `
      -RedirectStandardError $stderrLog

    return @{
      JobId        = $jobId
      ItemKey      = $itemKey
      ItemTitle    = $itemTitle
      Branch       = $branch
      BaseBranch   = $baseBranch
      StartSha     = $startSha
      WorktreePath = $wtPath
      JsonPath     = $JsonPath
      RunLog       = $runLog
      StdoutLog    = $stdoutLog
      StderrLog    = $stderrLog
      Process      = $proc
      StartedAt    = Get-Date
      LastReportAt = Get-Date
    }
  } catch {
    $errMsg = $_.Exception.Message
    Write-Warning "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [exec-start-failed] jobId=$jobId itemKey=$itemKey err=$errMsg"
    try { $null = Fail-Job -JobId $jobId -ErrorCode "AI_PIPELINE_FAILED" -ErrorMessage $errMsg } catch {}
    Move-JobFiles -JsonPath $JsonPath -TargetDir $failedDir
    return $null
  }
}

function Complete-Or-FailTask([hashtable]$task) {
  $jobId = $task.JobId
  $itemKey = $task.ItemKey
  $itemTitle = $task.ItemTitle
  $branch = $task.Branch
  $wtPath = $task.WorktreePath
  $jsonPath = $task.JsonPath
  $runLog = $task.RunLog
  $stdoutLog = $task.StdoutLog
  $stderrLog = $task.StderrLog
  $exitCode = $task.Process.ExitCode

  Write-Output "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [exec] agy.exe 退出 exitCode=$exitCode itemKey=$itemKey"

  $env:GIT_SSH_COMMAND = "ssh -i $sshKey -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new"

  try {
    if ($exitCode -ne 0) {
      $errTail = ""
      if (Test-Path -LiteralPath $stderrLog) {
        $errTail = (Get-Content -LiteralPath $stderrLog -Tail 30 -ErrorAction SilentlyContinue) -join "`n"
      }
      throw "agy.exe 执行失败 (exit=$exitCode): $errTail"
    }

    $dirty = (& git -C $wtPath status --porcelain)
    if ($dirty) {
      & git -C $wtPath add -A 2>&1 | Out-File -FilePath $runLog -Append -Encoding utf8
      & git -C $wtPath commit -m "feat(ai): $itemTitle ($itemKey)" 2>&1 | Out-File -FilePath $runLog -Append -Encoding utf8
    }

    $commitSha = ((& git -C $wtPath rev-parse HEAD) -join "").Trim()
    $baseSha = if ($task.StartSha) { [string]$task.StartSha } else { ((& git -C $wtPath rev-parse "origin/$($task.BaseBranch)") -join "").Trim() }
    if ($commitSha -eq $baseSha) {
      throw "agy.exe 未产生新的代码提交（HEAD 与起始提交相同：$commitSha）"
    }

    Send-JobEvent -JobId $jobId -EventType "EXECUTOR_LOG" -Message "代码已提交 ($commitSha)，正在推送分支 $branch 至 GitLab…" -Data @{ commit = $commitSha; branch = $branch } | Out-Null

    & git -C $wtPath push -u origin "HEAD:refs/heads/$branch" 2>&1 | Out-File -FilePath $runLog -Append -Encoding utf8
    if ($LASTEXITCODE -ne 0) {
      throw "git push origin $branch 失败 (exit=$LASTEXITCODE)"
    }

    $mrUrl = "https://gitlab.example.com/example-group/steadtrack/-/merge_requests/new?merge_request%5Bsource_branch%5D=$([System.Uri]::EscapeDataString($branch))"
    $summary = "$nodeName 已通过 agy.exe 自动完成 $itemKey 并推送分支 $branch（commit: $commitSha）"
    $null = Complete-Job -JobId $jobId -Summary $summary -Output @{
      branch    = $branch
      commitSha = $commitSha
      mrUrl     = $mrUrl
      nodeName  = $nodeName
      logFile   = $stdoutLog
    }
    Move-JobFiles -JsonPath $jsonPath -TargetDir $doneDir
    Write-Output "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [exec] 完成 jobId=$jobId itemKey=$itemKey commit=$commitSha mr=$mrUrl"
  } catch {
    $errMsg = $_.Exception.Message
    Write-Warning "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [exec-failed] jobId=$jobId itemKey=$itemKey err=$errMsg"
    try { $null = Fail-Job -JobId $jobId -ErrorCode "AI_PIPELINE_FAILED" -ErrorMessage $errMsg } catch {}
    Move-JobFiles -JsonPath $jsonPath -TargetDir $failedDir
  } finally {
    if (-not $keepWorktrees -and $wtPath -and (Test-Path -LiteralPath $wtPath)) {
      try {
        Remove-TaskWorktree -RepoPath $repoRoot -WtPath $wtPath
      } catch {
        Write-Warning "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] [worktree] 任务结束后清理失败 path=${wtPath}: $($_.Exception.Message)"
      }
    }
  }
}

[System.Collections.ArrayList]$activeTasks = New-Object System.Collections.ArrayList

Write-Output "[steadtrack-agent] 已启动: node=$nodeName baseUrl=$baseUrl interval=$($script:interval)s maxConcurrency=$($script:maxConcurrency) enableClaim=$enableClaim enableAutoExec=$enableAutoExec agyExe=$agyExe"

try {
while ($true) {
  $ts = (Get-Date).ToString("yyyy-MM-dd HH:mm:ss")
  try {
    $null = Send-Heartbeat
    Write-Output "[$ts] heartbeat ok (active=$($activeTasks.Count)/$($script:maxConcurrency) drain=$($script:drainMode) withinWindow=$($script:withinScheduleWindow) cfgVer=$($script:appliedConfigVersion))"
  } catch {
    Write-Warning "[$ts] heartbeat failed: $($_.Exception.Message)"
  }

  # 1) 检查并回收已退出的任务 / 上报运行中进度与取消检测
  [System.Collections.ArrayList]$remaining = New-Object System.Collections.ArrayList
  foreach ($task in $activeTasks) {
    if ($task.Process.HasExited) {
      Complete-Or-FailTask -task $task
      continue
    }
    if ($script:cancelJobIds -contains [string]$task.JobId) {
      Write-Warning "[$ts] 心跳收到取消请求，终止 agy.exe (jobId=$($task.JobId) pid=$($task.Process.Id))"
      Stop-Process -Id $task.Process.Id -Force -ErrorAction SilentlyContinue
      try { $null = Fail-Job -JobId $task.JobId -ErrorCode "AI_CANCELLED" -ErrorMessage "任务已收到取消请求" } catch {}
      Move-JobFiles -JsonPath $task.JsonPath -TargetDir $failedDir
      if (-not $keepWorktrees -and $task.WorktreePath) {
        try { Remove-TaskWorktree -RepoPath $repoRoot -WtPath $task.WorktreePath } catch {}
      }
      continue
    }
    $now = Get-Date
    if (($now - $task.LastReportAt).TotalSeconds -ge 45) {
      $elapsedMin = [math]::Round(($now - $task.StartedAt).TotalMinutes, 1)
      $ev = Send-JobEvent -JobId $task.JobId -EventType "EXECUTOR_LOG" -Message "agy.exe 正在自动处理 $($task.ItemKey)（已运行 ${elapsedMin} 分钟，并发槽位 $($activeTasks.Count)/$($script:maxConcurrency)）…" -Data @{ elapsedMinutes = $elapsedMin; activeCount = $activeTasks.Count; maxConcurrency = $script:maxConcurrency }
      if ($ev -and $ev.cancelRequested -eq $true) {
        Write-Warning "[$ts] 收到取消请求，终止 agy.exe (jobId=$($task.JobId) pid=$($task.Process.Id))"
        Stop-Process -Id $task.Process.Id -Force -ErrorAction SilentlyContinue
        try { $null = Fail-Job -JobId $task.JobId -ErrorCode "AI_CANCELLED" -ErrorMessage "任务已收到取消请求" } catch {}
        Move-JobFiles -JsonPath $task.JsonPath -TargetDir $failedDir
        if (-not $keepWorktrees -and $task.WorktreePath) {
          try { Remove-TaskWorktree -RepoPath $repoRoot -WtPath $task.WorktreePath } catch {}
        }
        continue
      }
      $task.LastReportAt = $now
    }
    [void]$remaining.Add($task)
  }
  $activeTasks = $remaining

  $canClaimNow = Test-CanClaim

  # 2) 在并发上限内优先拉起 inbox 中未运行的任务
  if ($enableAutoExec -and $canClaimNow -and $activeTasks.Count -lt $script:maxConcurrency) {
    $activeIds = @{}
    foreach ($t in $activeTasks) { $activeIds[[string]$t.JobId] = $true }
    $pendingFiles = Get-ChildItem -LiteralPath $inboxDir -Filter "job-*.json" -ErrorAction SilentlyContinue | Sort-Object Name
    foreach ($file in $pendingFiles) {
      if ($activeTasks.Count -ge $script:maxConcurrency) { break }
      try {
        $jobObj = Get-Content -LiteralPath $file.FullName -Encoding UTF8 -Raw | ConvertFrom-Json
        $jid = [string]$jobObj.id
        if ($activeIds.ContainsKey($jid)) { continue }
        $started = Start-AgyJob -job $jobObj -JsonPath $file.FullName
        if ($started -is [hashtable]) {
          [void]$activeTasks.Add($started)
          $activeIds[$jid] = $true
        } elseif ($null -ne $started) {
          Write-Warning "[$ts] inbox start returned unexpected type for jobId=$jid : $($started.GetType().FullName)"
        }
      } catch {
        Write-Warning "[$ts] inbox parse/start error: $($_.Exception.Message)"
      }
    }
  }

  # 3) 若仍有空闲并发槽位，轮询领取定向给本节点的新任务
  if ($enableClaim -and $canClaimNow -and $activeTasks.Count -lt $script:maxConcurrency) {
    while ($activeTasks.Count -lt $script:maxConcurrency) {
      try {
        $claimResp = Invoke-SteadTrackPost -Url $claimEndpoint -BodyJson "{}"
        $job = $claimResp.data
        if ($null -eq $job -or -not $job.id) { break }

        $jobId = [string]$job.id
        $itemKey = if ($job.itemKey) { [string]$job.itemKey } else { "unknown" }
        $stage = if ($job.stage) { [string]$job.stage } else { "UNKNOWN" }
        $jsonPath = Join-Path $inboxDir ("job-{0}-{1}.json" -f $jobId, $itemKey)
        $mdPath = Join-Path $inboxDir ("job-{0}-{1}.md" -f $jobId, $itemKey)

        [System.IO.File]::WriteAllText($jsonPath, ($job | ConvertTo-Json -Depth 12), $utf8NoBom)
        $mdContent = @"
# SteadTrack AI 定向任务：${itemKey}（Job #${jobId}）

- **项目**：$($job.projectKey)
- **阶段**：${stage}（第 $($job.attempt) 次）
- **指定节点**：$($job.targetNode)
- **标题**：$($job.itemTitle)
- **领取时间**：${ts}
- **原始 JSON**：${jsonPath}

## 任务描述
$($job.itemDescription)
"@
        [System.IO.File]::WriteAllText($mdPath, $mdContent, $utf8NoBom)
        Write-Output "[$ts] claimed jobId=$jobId itemKey=$itemKey stage=$stage (slot $($activeTasks.Count + 1)/$($script:maxConcurrency)) -> $jsonPath"
        Send-JobEvent -JobId $jobId -EventType "EXECUTOR_LOG" -Message "$nodeName 已领取任务并写入执行队列（并发槽位 $($activeTasks.Count + 1)/$($script:maxConcurrency)）：$mdPath" -Data @{ nodeName = $nodeName; mode = "auto-exec"; maxConcurrency = $script:maxConcurrency; filePath = $mdPath } | Out-Null

        if ($enableAutoExec) {
          $started = Start-AgyJob -job $job -JsonPath $jsonPath
          if ($started -is [hashtable]) {
            [void]$activeTasks.Add($started)
          } elseif ($null -ne $started) {
            Write-Warning "[$ts] claim start returned unexpected type for jobId=$jobId : $($started.GetType().FullName)"
          }
        } else {
          break
        }
      } catch {
        Write-Warning "[$ts] claim failed: $($_.Exception.Message)"
        break
      }
    }
  }

  if ($Once) {
    break
  }
  Start-Sleep -Seconds $script:interval
}
} finally {
  if ($null -ne $script:instanceMutex) {
    try { $script:instanceMutex.ReleaseMutex() } catch {}
    $script:instanceMutex.Dispose()
  }
}
