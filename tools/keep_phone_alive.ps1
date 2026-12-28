# Keep the test phone alive while the Infinix has a 10-minute screen-time limit.
# Wakes the screen and performs a tiny touch gesture every 8 minutes.
param(
    [int]$IntervalSeconds = 480,
    [string]$Serial = "11098253C8003892"
)
$adb = Join-Path $PSScriptRoot "platform-tools\adb.exe"
$log = Join-Path $PSScriptRoot "keep_phone_alive.log"

function Log([string]$msg) {
    $line = "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $msg"
    Add-Content -Path $log -Value $line -Encoding UTF8
}

# One-time setup: keep screen on while charging and allow a long screen timeout.
& $adb -s $Serial shell "svc power stayon usb" 2>$null | Out-Null
& $adb -s $Serial shell "settings put system screen_off_timeout 1800000" 2>$null | Out-Null
Log "keepalive started, interval=${IntervalSeconds}s, serial=$Serial"

while ($true) {
    Start-Sleep -Seconds $IntervalSeconds
    try {
        $state = (& $adb -s $Serial get-state 2>$null)
        if ($state -ne "device") {
            & $adb start-server 2>$null | Out-Null
            Start-Sleep -Seconds 2
            $state = (& $adb -s $Serial get-state 2>$null)
        }
        if ($state -ne "device") { Log "phone not connected"; continue }

        $wake = (& $adb -s $Serial shell "dumpsys power | grep -m1 mWakefulness=" 2>$null)
        $wasAsleep = $wake -match "Asleep"
        & $adb -s $Serial shell "input keyevent 224" 2>$null | Out-Null
        & $adb -s $Serial shell "wm dismiss-keyguard" 2>$null | Out-Null
        # Tiny swipe = touch that resets the idle/screen-time counter without pressing any button.
        & $adb -s $Serial shell "input swipe 540 640 541 641 100" 2>$null | Out-Null
        if ($wasAsleep) {
            Start-Sleep -Milliseconds 400
            & $adb -s $Serial shell "am start -n com.oleg.assistant/.MainActivity" 2>$null | Out-Null
            Log "woke screen and opened Oleg"
        } else {
            Log "kept screen alive (touch)"
        }
    } catch {
        Log "error: $($_.Exception.Message)"
    }
}
