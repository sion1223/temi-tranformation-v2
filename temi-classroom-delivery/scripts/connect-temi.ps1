<#
.SYNOPSIS
  Finds temi on the Wi-Fi by its MAC address and connects ADB to it.

.DESCRIPTION
  The school DHCP server hands temi a new address from a large pool, so a fixed
  "adb connect <ip>" keeps breaking. temi's Wi-Fi MAC is the factory address and
  does not change, so this script looks it up:
    1. the address that worked last time (scripts\.temi-last-ip),
    2. the PC's ARP table,
    3. a scan of the PC's Wi-Fi subnet for the ADB port, matched by MAC.
  It then runs "adb connect", checks the device really is temi, and remembers
  the address for next time. Run it from PowerShell:

    .\scripts\connect-temi.ps1

.PARAMETER Mac
  temi's Wi-Fi MAC address (from "ip addr show wlan0" on temi).
#>
param(
    [string]$Mac = '70-f7-54-88-88-f8',
    [int]$Port = 5555,
    # Skip the cache and ARP table and scan the whole subnet.
    [switch]$ForceScan
)

$ErrorActionPreference = 'Stop'
$mac = $Mac.ToLower().Replace(':', '-')
$cacheFile = Join-Path $PSScriptRoot '.temi-last-ip'

$adb = (Get-Command adb -ErrorAction SilentlyContinue).Source
if (-not $adb) { $adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe' }
if (-not (Test-Path $adb)) { throw "adb.exe를 찾지 못했습니다: $adb" }

function Get-MacOf([string]$ip) {
    $entry = Get-NetNeighbor -AddressFamily IPv4 -IPAddress $ip -ErrorAction SilentlyContinue |
        Where-Object { $_.LinkLayerAddress -and $_.LinkLayerAddress -ne '00-00-00-00-00-00' } |
        Select-Object -First 1
    if ($entry) { $entry.LinkLayerAddress.ToLower() } else { $null }
}

function Test-Port([string]$ip, [int]$timeoutMs = 800) {
    $client = New-Object Net.Sockets.TcpClient
    try {
        $task = $client.ConnectAsync($ip, $Port)
        return ($task.Wait($timeoutMs) -and $client.Connected)
    } catch {
        return $false
    } finally {
        $client.Close()
    }
}

function Test-Temi([string]$ip) {
    (Test-Port $ip) -and ((Get-MacOf $ip) -eq $mac)
}

function Find-BySubnetScan {
    $local = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
        Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' -and $_.PrefixLength -ge 16 } |
        Sort-Object { $_.InterfaceAlias -notmatch 'Wi-?Fi|WLAN' } |
        Select-Object -First 1
    if (-not $local) { throw '이 PC의 Wi-Fi IPv4 주소를 찾지 못했습니다.' }

    $bytes = ([Net.IPAddress]$local.IPAddress).GetAddressBytes()
    [Array]::Reverse($bytes)
    $ipValue = [BitConverter]::ToUInt32($bytes, 0)
    $maskValue = [uint32]([math]::Pow(2, 32) - [math]::Pow(2, 32 - $local.PrefixLength))
    $network = $ipValue -band $maskValue
    $count = [uint32][math]::Pow(2, 32 - $local.PrefixLength)
    Write-Host "  $($local.IPAddress)/$($local.PrefixLength) 대역 $($count - 2)개 주소에서 포트 $Port 검색 중..."

    for ($start = 1; $start -lt $count - 1; $start += 256) {
        $pending = @{}
        $end = [math]::Min($start + 255, $count - 2)
        for ($offset = $start; $offset -le $end; $offset++) {
            $value = [BitConverter]::GetBytes([uint32]($network + $offset))
            [Array]::Reverse($value)
            $ip = ([Net.IPAddress]$value).ToString()
            $client = New-Object Net.Sockets.TcpClient
            $pending[$ip] = @($client, $client.ConnectAsync($ip, $Port))
        }
        Start-Sleep -Milliseconds 700
        $open = @()
        foreach ($ip in $pending.Keys) {
            $client, $task = $pending[$ip]
            if ($task.Status -eq 'RanToCompletion' -and $client.Connected) { $open += $ip }
            $client.Close()
        }
        foreach ($ip in $open) {
            if ((Get-MacOf $ip) -eq $mac) { return $ip }
        }
    }
    return $null
}

Write-Host "temi(MAC $mac) 찾는 중..."
$found = $null

if (-not $ForceScan -and (Test-Path $cacheFile)) {
    $last = (Get-Content $cacheFile -Raw).Trim()
    if ($last -and (Test-Temi $last)) { $found = $last; Write-Host "  지난번 주소 그대로: $last" }
}

if (-not $found -and -not $ForceScan) {
    $arpHits = Get-NetNeighbor -AddressFamily IPv4 -ErrorAction SilentlyContinue |
        Where-Object { $_.LinkLayerAddress -and $_.LinkLayerAddress.ToLower() -eq $mac } |
        ForEach-Object { $_.IPAddress }
    foreach ($ip in $arpHits) {
        if (Test-Port $ip) { $found = $ip; Write-Host "  ARP 표에서 찾음: $ip"; break }
    }
}

if (-not $found) { $found = Find-BySubnetScan }

if (-not $found) {
    throw "temi를 찾지 못했습니다. temi가 켜져 있고 PC와 같은 Wi-Fi인지, temi에서 ADB(포트 $Port)가 켜져 있는지 확인하세요."
}

# Drop entries for temi's old addresses so "adb devices" shows one temi.
& $adb devices | Select-String "^(\S+):$Port\s" | ForEach-Object {
    $serial = $_.Matches[0].Groups[1].Value
    if ($serial -ne $found) { & $adb disconnect "${serial}:$Port" | Out-Null }
}

& $adb connect "${found}:$Port" | Write-Host
$model = (& $adb -s "${found}:$Port" shell getprop ro.product.model 2>$null | Out-String).Trim()
if ($model -notmatch 'temi') { throw "${found}:$Port 에 연결했지만 temi가 아닙니다 (model: $model)." }

Set-Content -Path $cacheFile -Value $found -Encoding ascii
Write-Host "연결됨: ${found}:$Port ($model)"
