# install-windows-service.ps1
# Run as administrator to install the kiosk for every account on this PC.
# Without administrator rights it is installed for the current account only.

$ErrorActionPreference = "Stop"

$name = "LabControlStudentAgent"
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole(
    [Security.Principal.WindowsBuiltInRole]::Administrator)

Write-Host "=========================================================" -ForegroundColor Cyan
Write-Host " Installing Lab Control Student Agent on Windows PC      " -ForegroundColor Cyan
Write-Host "=========================================================" -ForegroundColor Cyan

# 1. Find the program: next to "scripts" in the ZIP, or in dist\windows after a build
$root = Split-Path -Path $PSScriptRoot -Parent
$sourceDir = @((Join-Path $root $name), (Join-Path $root "dist\windows\$name")) |
    Where-Object { Test-Path (Join-Path $_ "$name.exe") } | Select-Object -First 1
if (-not $sourceDir) {
    throw "Program folder $name not found in $root or $root\dist\windows. Run scripts\build-windows-installer.ps1 first."
}

if ($isAdmin) {
    $installDir = Join-Path $env:ProgramFiles $name
    Write-Host "Target location: $installDir (all accounts)" -ForegroundColor Green
} else {
    $installDir = Join-Path $env:LOCALAPPDATA $name
    Write-Host "Target location: $installDir (this account only)" -ForegroundColor Yellow
}
$exePath = Join-Path $installDir "$name.exe"
$startup = "Microsoft\Windows\Start Menu\Programs\Startup"
if (-not $isAdmin -and (Test-Path (Join-Path $env:ProgramFiles "$name\$name.exe"))) {
    throw "The kiosk is already installed for all accounts on this PC. Run this as administrator to update it."
}

# 2. Copy the new files next to the old ones first, so a failed copy changes nothing
Write-Host "[1/4] Copying program files..." -ForegroundColor Yellow
$newDir = Join-Path $installDir "update-new"
$oldDir = Join-Path $installDir "update-old"
New-Item -ItemType Directory -Force -Path $installDir | Out-Null
foreach ($dir in $newDir, $oldDir) {
    if (Test-Path $dir) { Remove-Item -Recurse -Force $dir }
}
Copy-Item -Path $sourceDir -Destination $newDir -Recurse -Force
New-Item -ItemType Directory -Force -Path $oldDir | Out-Null

# 3. Stop a running kiosk, then swap the files. Other files, such as policy.json, stay.
Write-Host "[2/4] Stopping a running kiosk and replacing its files..." -ForegroundColor Yellow
Get-Process -Name $name -ErrorAction SilentlyContinue | Where-Object { $isAdmin -or $_.Path -eq $exePath } | ForEach-Object {
    Stop-Process -InputObject $_ -Force -ErrorAction SilentlyContinue
    if (-not $_.WaitForExit(10000)) { throw "The running kiosk (process $($_.Id)) could not be stopped. Nothing was changed." }
}
# Directory.Move renames files and folders in one go, or changes nothing.
$moved = @()
$added = @()
try {
    foreach ($item in Get-ChildItem -Force $newDir) {
        $target = Join-Path $installDir $item.Name
        if (Test-Path $target) {
            [IO.Directory]::Move($target, (Join-Path $oldDir $item.Name))
            $moved += $item.Name
        }
        [IO.Directory]::Move($item.FullName, $target)
        $added += $item.Name
    }
} catch {
    $reason = $_
    foreach ($item in $added) { Remove-Item -Recurse -Force (Join-Path $installDir $item) }
    foreach ($item in $moved) { [IO.Directory]::Move((Join-Path $oldDir $item), (Join-Path $installDir $item)) }
    if ($isAdmin) { Start-ScheduledTask -TaskName $name -ErrorAction SilentlyContinue }
    elseif (Test-Path $exePath) { Start-Process -FilePath $exePath -WorkingDirectory $installDir -WindowStyle Hidden }
    throw "The program files could not be replaced, the old ones were put back. $reason"
}
foreach ($dir in $newDir, $oldDir) { Remove-Item -Recurse -Force $dir -ErrorAction SilentlyContinue }

# 4. Create a policy.json that blocks nothing, unless there is one already
$policyFile = Join-Path $installDir "policy.json"
if (-not (Test-Path $policyFile)) {
    Write-Host "[3/4] Writing the default policy (no apps blocked)..." -ForegroundColor Yellow
    $defaultPolicy = @{
        mode = "LOCKED"
        blockedApps = @()
        blockedSites = @()
    } | ConvertTo-Json -Depth 3
    Set-Content -Path $policyFile -Value $defaultPolicy -Encoding UTF8
} else {
    Write-Host "[3/4] Keeping the existing policy.json" -ForegroundColor Yellow
}

# 5. Start the kiosk at every sign-in, and now
Write-Host "[4/4] Configuring the start at sign-in..." -ForegroundColor Yellow
if ($isAdmin) {
    # The group "Users" makes the task run in the account that signs in, not in the installer's.
    $action = New-ScheduledTaskAction -Execute $exePath -WorkingDirectory $installDir
    $trigger = New-ScheduledTaskTrigger -AtLogOn
    $principal = New-ScheduledTaskPrincipal -GroupId "S-1-5-32-545" -RunLevel Highest
    $settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries `
        -ExecutionTimeLimit ([TimeSpan]::Zero) -MultipleInstances Parallel
    Register-ScheduledTask -TaskName $name -Action $action -Trigger $trigger -Principal $principal `
        -Settings $settings -Force | Out-Null
    # An older installation for one account would start a second kiosk there.
    Get-ChildItem -Path (Join-Path (Split-Path $env:PUBLIC) "*\AppData\Roaming\$startup\$name.vbs") -Force -ErrorAction SilentlyContinue |
        Remove-Item -Force
    Start-ScheduledTask -TaskName $name
} else {
    $startupFolder = Join-Path $env:APPDATA $startup
    New-Item -ItemType Directory -Force -Path $startupFolder | Out-Null
    $vbsPath = Join-Path $startupFolder "$name.vbs"
    Set-Content -Path $vbsPath -Encoding Unicode -Value @"
Set WshShell = CreateObject("WScript.Shell")
WshShell.CurrentDirectory = "$installDir"
WshShell.Run """$exePath""", 0, False
"@
    Start-Process -FilePath "$env:WINDIR\System32\wscript.exe" -ArgumentList "`"$vbsPath`""
}

# 6. Report success only if the kiosk really runs
$running = $null
for ($i = 0; $i -lt 30 -and -not $running; $i++) {
    Start-Sleep -Milliseconds 500
    $running = Get-Process -Name $name -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $exePath }
}
if (-not $running) {
    throw "The files are installed in $installDir, but the kiosk did not start. Check the task $name in Task Scheduler."
}

try {
    $blocked = (Get-Content -Raw $policyFile | ConvertFrom-Json).blockedApps -join ', '
    if (-not $blocked) { $blocked = "nothing" }
}
catch { $blocked = "policy.json cannot be read, please check it" }
Write-Host "=========================================================" -ForegroundColor Cyan
Write-Host " Installation Completed Successfully!                     " -ForegroundColor Cyan
Write-Host " Student Agent is now running in the background.         " -ForegroundColor Cyan
Write-Host " Blocked by policy.json: $blocked" -ForegroundColor Cyan
if ($isAdmin) { Write-Host " Other people who are signed in: sign out and in again." -ForegroundColor Cyan }
Write-Host "=========================================================" -ForegroundColor Cyan
