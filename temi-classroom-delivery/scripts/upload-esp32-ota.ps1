<#
.SYNOPSIS
  Builds the basket firmware and installs it on the ESP32 over Wi-Fi (no USB).

.DESCRIPTION
  1. Finds the basket ESP32 on the PC's Wi-Fi network (or uses -Ip): a host that
     answers /api/v1/basket/status with the device token from arduino_secrets.h.
  2. Compiles arduino-basket-controller with arduino-cli.
  3. Sends the firmware with espota (ArduinoOTA, UDP 3232). The ESP32 locks the
     basket, writes the update and restarts on its own.

  Needs firmware 0.4.0 or later on the ESP32 (the first install of 0.4.0 is by USB).
  The token and passwords are read from arduino_secrets.h and never printed.

    .\scripts\upload-esp32-ota.ps1
    .\scripts\upload-esp32-ota.ps1 -Ip 192.168.103.95
#>
param(
    [string]$Ip,
    [switch]$DebugSonar
)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$sketchDir = Join-Path $root 'arduino-basket-controller'
$secretsFile = Join-Path $sketchDir 'arduino_secrets.h'
if (-not (Test-Path $secretsFile)) { throw "arduino_secrets.h가 없습니다: $secretsFile" }

$secrets = Get-Content $secretsFile -Raw
function Get-Secret([string]$name) {
    $match = [regex]::Match($secrets, "#define\s+$name\s+`"([^`"]*)`"")
    if ($match.Success) { $match.Groups[1].Value } else { $null }
}
$token = Get-Secret 'TEMI_DEVICE_TOKEN'
$deviceId = Get-Secret 'TEMI_DEVICE_ID'
$otaPassword = Get-Secret 'TEMI_OTA_PASSWORD'
if (-not $otaPassword) { $otaPassword = $token }
if (-not $token) { throw 'arduino_secrets.h에 TEMI_DEVICE_TOKEN이 없습니다.' }

$cli = (Get-Command arduino-cli -ErrorAction SilentlyContinue).Source
if (-not $cli) { $cli = 'C:\Program Files\Arduino IDE\resources\app\lib\backend\resources\arduino-cli.exe' }
$espota = Get-ChildItem (Join-Path $env:LOCALAPPDATA 'Arduino15\packages\esp32\hardware\esp32') -Recurse -Filter 'espota.exe' -ErrorAction SilentlyContinue |
    Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
if (-not (Test-Path $cli)) { throw "arduino-cli를 찾지 못했습니다: $cli" }
if (-not $espota) { throw 'espota.exe를 찾지 못했습니다. Arduino IDE에 esp32 보드 패키지를 설치하세요.' }

function Test-Basket([string]$address) {
    try {
        $response = Invoke-RestMethod "http://$address/api/v1/basket/status" -Headers @{ Authorization = "Bearer $token" } -TimeoutSec 4
        return ($response.success -and (-not $deviceId -or $response.data.status.deviceId -eq $deviceId))
    } catch {
        return $false
    }
}

function Find-Basket {
    $local = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
        Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' -and $_.PrefixLength -ge 16 } |
        Sort-Object { $_.InterfaceAlias -notmatch 'Wi-?Fi|WLAN' } | Select-Object -First 1
    if (-not $local) { throw '이 PC의 Wi-Fi IPv4 주소를 찾지 못했습니다.' }
    $bytes = ([Net.IPAddress]$local.IPAddress).GetAddressBytes(); [Array]::Reverse($bytes)
    $prefix = [math]::Max($local.PrefixLength, 20)
    $mask = [uint32]([math]::Pow(2, 32) - [math]::Pow(2, 32 - $prefix))
    $network = [BitConverter]::ToUInt32($bytes, 0) -band $mask
    $count = [uint32][math]::Pow(2, 32 - $prefix)
    Write-Host "  $($local.IPAddress)/$prefix 대역에서 바구니 ESP32 검색 중..."
    for ($start = 1; $start -lt $count - 1; $start += 256) {
        $pending = @{}
        for ($offset = $start; $offset -le [math]::Min($start + 255, $count - 2); $offset++) {
            $value = [BitConverter]::GetBytes([uint32]($network + $offset)); [Array]::Reverse($value)
            $address = ([Net.IPAddress]$value).ToString()
            $client = New-Object Net.Sockets.TcpClient
            $pending[$address] = @($client, $client.ConnectAsync($address, 80))
        }
        Start-Sleep -Milliseconds 1500
        $open = @()
        foreach ($address in $pending.Keys) {
            $client, $task = $pending[$address]
            if ($task.Status -eq 'RanToCompletion' -and $client.Connected) { $open += $address }
            $client.Close()
        }
        foreach ($address in $open) { if (Test-Basket $address) { return $address } }
    }
    return $null
}

if ($Ip) {
    if (-not (Test-Basket $Ip)) { Write-Warning "$Ip 에서 바구니가 응답하지 않습니다. 그래도 업로드를 시도합니다." }
} else {
    $Ip = Find-Basket
    if (-not $Ip) { throw '바구니 ESP32를 찾지 못했습니다. 전원과 Wi-Fi 신호를 확인하세요.' }
}
Write-Host "ESP32: $Ip"

$build = Join-Path $env:TEMP 'temi-basket-ota'
$stage = Join-Path $build 'arduino-basket-controller'
$out = Join-Path $build 'out'
New-Item -ItemType Directory -Force $stage, $out | Out-Null
Copy-Item (Join-Path $sketchDir 'arduino-basket-controller.ino'), $secretsFile $stage -Force
try {
    $compileArgs = @('compile', '--fqbn', 'esp32:esp32:esp32', '--output-dir', $out, $stage)
    if ($DebugSonar) { $compileArgs += @('--build-property', 'compiler.cpp.extra_flags=-DSONAR_DEBUG_PRINT=1') }
    Write-Host '펌웨어 빌드 중...'
    & $cli @compileArgs | Select-String '스케치|Sketch uses' | ForEach-Object { Write-Host "  $($_.Line)" }
    if ($LASTEXITCODE -ne 0) { throw '펌웨어 빌드에 실패했습니다.' }
} finally {
    Remove-Item (Join-Path $stage 'arduino_secrets.h') -Force -ErrorAction SilentlyContinue
}

$bin = Join-Path $out 'arduino-basket-controller.ino.bin'
Write-Host 'Wi-Fi로 업로드 중... (바구니는 잠긴 채로 재시작합니다)'
# espota reports progress on stderr; Windows PowerShell would treat that as an error.
$previousPreference = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
& $espota -i $Ip -p 3232 "--auth=$otaPassword" -f $bin -r 2>&1 |
    ForEach-Object { "$_" } |
    Where-Object { ($_ -match 'Sending|Waiting|Error|Authenticat|Result|Done|failed') -and ($_ -notmatch 'Uploading: \[' -or $_ -match 'Done') } |
    Select-Object -Unique |
    ForEach-Object { Write-Host "  $_" }
$espotaExit = $LASTEXITCODE
$ErrorActionPreference = $previousPreference
if ($espotaExit -ne 0) {
    throw 'OTA 업로드에 실패했습니다. Windows 방화벽이 espota.exe를 막았는지, ESP32가 0.4.0 이상인지 확인하세요.'
}

Write-Host 'ESP32 재시작 대기...'
for ($i = 0; $i -lt 20; $i++) {
    Start-Sleep -Seconds 2
    try {
        $diag = Invoke-RestMethod "http://$Ip/api/v1/diagnostics" -Headers @{ Authorization = "Bearer $token" } -TimeoutSec 3
        Write-Host ("완료: 펌웨어 {0}, 신호 {1} dBm, 재시작 원인 {2}" -f $diag.data.firmwareVersion, $diag.data.rssiDbm, $diag.data.resetReason)
        return
    } catch { }
}
Write-Warning '업로드는 끝났지만 재시작 후 응답을 아직 받지 못했습니다. 잠시 뒤 다시 확인하세요.'
