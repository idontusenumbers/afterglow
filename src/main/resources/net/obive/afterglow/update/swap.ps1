# Afterglow update helper for Windows. The app starts this, then quits.
#
#   powershell -File swap.ps1 -AppPid PID -Target TARGET -New NEW -Staging STAGING
#
# Waits for the app (PID) to quit, moves the installed app folder (TARGET) aside into STAGING\previous, moves
# the unpacked update (NEW) into its place, and starts it. Moves are retried for 20 seconds, since Windows keeps
# files locked for a moment after a program quits (and virus scanners lock new files). The new version writes
# STAGING\started once its window is up; then the old copy and STAGING are deleted. If the new version does
# not start within AFTERGLOW_WAIT seconds (default 120), or a move fails, the old version is put back and
# started again, and STAGING\result says what went wrong (the app shows it).
param([int]$AppPid, [string]$Target, [string]$New, [string]$Staging)

$name = Split-Path -Leaf $Target
$previous = Join-Path $Staging 'previous'
$backup = Join-Path $previous $name
$started = Join-Path $Staging 'started'
$wait = 120
if ($env:AFTERGLOW_WAIT) { $wait = [int]$env:AFTERGLOW_WAIT }

function Log($text) { Write-Output ("{0} {1}" -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $text) }

function Finish($text) {
    Log "result: $text"
    # WriteAllText writes UTF-8 without a byte order mark (Set-Content -Encoding UTF8 adds one in PowerShell 5.1).
    [IO.File]::WriteAllText((Join-Path $Staging 'result'), $text)
}

function Launch($dir) {
    Log "starting $dir"
    Start-Process -FilePath (Join-Path $dir 'Afterglow.exe') -WorkingDirectory $dir
}

function Move-Retry($from, $to) {
    for ($i = 0; $i -lt 40; $i++) {
        try {
            Move-Item -LiteralPath $from -Destination $to -ErrorAction Stop
            return $true
        } catch {
            Start-Sleep -Milliseconds 500
        }
    }
    Log "could not move $from to ${to}: $($Error[0])"
    return $false
}

# 1. Wait up to 60 seconds for the app to quit.
$deadline = (Get-Date).AddSeconds(60)
while (Get-Process -Id $AppPid -ErrorAction SilentlyContinue) {
    if ((Get-Date) -gt $deadline) {
        Remove-Item -LiteralPath $New -Recurse -Force -ErrorAction SilentlyContinue
        Finish 'failed: Afterglow did not quit, so the update was not installed.'
        exit 1
    }
    Start-Sleep -Milliseconds 200
}
Log "app $AppPid has quit"

# 2. Swap the old version for the new one.
foreach ($p in @($previous, $started, (Join-Path $Staging 'result'))) {
    Remove-Item -LiteralPath $p -Recurse -Force -ErrorAction SilentlyContinue
}
New-Item -ItemType Directory -Path $previous -Force | Out-Null
if (-not (Move-Retry $Target $backup)) {
    Remove-Item -LiteralPath $New -Recurse -Force -ErrorAction SilentlyContinue
    Finish 'failed: the old version could not be moved aside (a file in it is in use), so the update was not installed.'
    Launch $Target
    exit 1
}
if (-not (Move-Retry $New $Target)) {
    Move-Retry $backup $Target | Out-Null
    Finish 'failed: the new version could not be moved into place, so the old version was kept.'
    Launch $Target
    exit 1
}
# Files unpacked by the app carry no Mark of the Web, but clear it in case a scanner added it.
Get-ChildItem -LiteralPath $Target -Recurse -File | Unblock-File -ErrorAction SilentlyContinue
Log 'installed the new version'
Launch $Target

# 3. Wait for the new version to say it started; otherwise put the old one back.
$deadline = (Get-Date).AddSeconds($wait)
while (-not (Test-Path -LiteralPath $started)) {
    if ((Get-Date) -gt $deadline) {
        Log 'the new version did not start; rolling back'
        Get-Process | Where-Object { $_.Path -and $_.Path.StartsWith($Target + '\', [StringComparison]::OrdinalIgnoreCase) } |
            Stop-Process -Force -ErrorAction SilentlyContinue
        Start-Sleep -Seconds 1
        $broken = Join-Path $Staging 'broken'
        New-Item -ItemType Directory -Path $broken -Force | Out-Null
        if (Move-Retry $Target (Join-Path $broken $name)) { Move-Retry $backup $Target | Out-Null }
        Remove-Item -LiteralPath $broken, $previous -Recurse -Force -ErrorAction SilentlyContinue
        Finish 'rolled-back: the new version did not start, so the previous version was put back.'
        Launch $Target
        exit 1
    }
    Start-Sleep -Milliseconds 200
}
Log 'the new version started; cleaning up'
Remove-Item -LiteralPath $Staging -Recurse -Force -ErrorAction SilentlyContinue
exit 0
