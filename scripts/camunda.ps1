<#
  Start, stop or check Camunda 8 Run from anywhere (e.g. the project folder).
  c8run.exe must run inside its own folder, so this script switches there for you.

  Usage:
    .\scripts\camunda.ps1 status
    .\scripts\camunda.ps1 start
    .\scripts\camunda.ps1 stop

  If Camunda 8 Run lives somewhere else, pass -C8RunDir or set the C8RUN_HOME variable.
#>
param(
  [Parameter(Position = 0)]
  [ValidateSet("start", "stop", "status")]
  [string]$Command = "status",

  [string]$C8RunDir = $(if ($env:C8RUN_HOME) { $env:C8RUN_HOME } else { "$env:USERPROFILE\tools\camunda8-run-8.8.49\c8run-8.8.49" })
)

function Test-Camunda {
  try {
    $t = Invoke-RestMethod "http://localhost:8080/v2/topology" -TimeoutSec 3
    return $t.gatewayVersion
  } catch {
    return $null
  }
}

if (-not (Test-Path "$C8RunDir\c8run.exe")) {
  Write-Error "c8run.exe not found in '$C8RunDir'. Pass -C8RunDir <folder> or set C8RUN_HOME."
  exit 1
}

# c8run needs Java 21; use the installed Temurin JDK if JAVA_HOME isn't set
if (-not $env:JAVA_HOME) {
  $jdk = Get-ChildItem "C:\Program Files\Eclipse Adoptium" -Directory -Filter "jdk-21*" -ErrorAction SilentlyContinue | Select-Object -First 1
  if ($jdk) { $env:JAVA_HOME = $jdk.FullName }
}

switch ($Command) {
  "status" {
    $v = Test-Camunda
    if ($v) {
      Write-Host "Camunda $v is RUNNING"
      Write-Host "  Operate:  http://localhost:8080/operate   (demo / demo)"
      Write-Host "  Tasklist: http://localhost:8080/tasklist"
    } else {
      Write-Host "Camunda is NOT running. Start it with: .\scripts\camunda.ps1 start"
    }
  }
  "start" {
    $v = Test-Camunda
    if ($v) { Write-Host "Camunda $v is already running."; break }
    Push-Location $C8RunDir
    try { .\c8run.exe start } finally { Pop-Location }

    Write-Host "Waiting for Camunda to be ready..."
    for ($i = 0; $i -lt 90; $i++) {
      $v = Test-Camunda
      if ($v) { Write-Host "Camunda $v is ready: http://localhost:8080/operate"; break }
      Start-Sleep -Seconds 2
    }
    if (-not $v) { Write-Warning "Camunda did not answer within 3 minutes. Check the logs in $C8RunDir\log" }
  }
  "stop" {
    Push-Location $C8RunDir
    try { .\c8run.exe stop } finally { Pop-Location }
  }
}
