# Talks to the Spotify app of this computer for the ts3jbridge module "Listen Together".
# Reads the current song from Windows' media controls, and the album address from the link Spotify shows
# below the song. Starts a song by opening its album and pressing the play button of its line.
# No Spotify API, no account data, no network access of its own. Ends as soon as its input is closed.
#
# In (tab separated):  play | pause | seek <ms> | start <album id> <track number> <ms> <1 plays, 0 paused> <title> <album title>
# Out (tab separated): none | state <1/0> <position ms> <length ms> <track number> <album id or empty> <title> <artist> <album title>
#                      started | failed <why>
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Runtime.WindowsRuntime, UIAutomationClient, UIAutomationTypes
Add-Type -Namespace Ts3jBridge -Name Win -MemberDefinition @'
[DllImport("user32.dll")] public static extern bool ShowWindowAsync(System.IntPtr window, int how);
[DllImport("user32.dll")] public static extern bool IsIconic(System.IntPtr window);
[DllImport("user32.dll")] public static extern System.IntPtr GetForegroundWindow();
[DllImport("user32.dll")] public static extern bool SetForegroundWindow(System.IntPtr window);
'@
$utf8 = New-Object System.Text.UTF8Encoding $false
$in = New-Object System.IO.StreamReader ([Console]::OpenStandardInput()), $utf8
$out = New-Object System.IO.StreamWriter ([Console]::OpenStandardOutput()), $utf8
$out.AutoFlush = $true

$asTask = @([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
function Wait-Result($operation, $type) {
    $task = $asTask.MakeGenericMethod($type).Invoke($null, @($operation))
    if (-not $task.Wait(3000)) { throw 'Windows did not answer' }
    $task.Result
}
$managerType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager, Windows.Media.Control, ContentType = WindowsRuntime]
$songType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties, Windows.Media.Control, ContentType = WindowsRuntime]
$manager = Wait-Result ($managerType::RequestAsync()) $managerType

$Element = [System.Windows.Automation.AutomationElement]
$Below = [System.Windows.Automation.TreeScope]::Descendants
$Link = [System.Windows.Automation.ValuePattern]::ValueProperty
function Get-Kind($name) { New-Object System.Windows.Automation.PropertyCondition ($Element::ControlTypeProperty, [System.Windows.Automation.ControlType]::$name) }
$isLink = Get-Kind Hyperlink; $isGrid = Get-Kind DataGrid; $isLine = Get-Kind DataItem; $isButton = Get-Kind Button
$wanted = New-Object System.Windows.Automation.CacheRequest
$wanted.Add($Element::NameProperty); $wanted.Add($Link)

function Get-Session { foreach ($s in $manager.GetSessions()) { if ($s.SourceAppUserModelId -match 'spotify') { return $s } } }
function Get-Window { foreach ($p in Get-Process Spotify -ErrorAction SilentlyContinue) { if ($p.MainWindowHandle -ne 0) { return $p.MainWindowHandle } }; [IntPtr]::Zero }
function Get-Clean($text) { ([string]$text) -replace '[\t\r\n]', ' ' }

function Get-State {
    $session = Get-Session
    if (-not $session) { return $null }
    $song = Wait-Result ($session.TryGetMediaPropertiesAsync()) $songType
    $time = $session.GetTimelineProperties()
    $playing = "$($session.GetPlaybackInfo().PlaybackStatus)" -eq 'Playing'
    $position = $time.Position.TotalMilliseconds
    if ($playing) { $position += [Math]::Max(0, ([DateTimeOffset]::Now - $time.LastUpdatedTime).TotalMilliseconds) }
    [pscustomobject]@{ Playing = $playing; Position = [long][Math]::Min($position, $time.EndTime.TotalMilliseconds); Length = [long]$time.EndTime.TotalMilliseconds
        Number = $song.TrackNumber; Title = Get-Clean $song.Title; Artist = Get-Clean $song.Artist; Album = Get-Clean $song.AlbumTitle }
}

# The line below the player names song and artist and links to the album.
function Get-AlbumId($state) {
    $window = Get-Window
    if ($window -eq [IntPtr]::Zero) { return '' }
    $active = $wanted.Activate()
    try { $links = $Element::FromHandle($window).FindAll($Below, $isLink) } finally { $active.Dispose() }
    $artist = ($state.Artist -split ',')[0].Trim()
    $second = ''
    foreach ($l in $links) {
        $name = $l.Cached.Name
        if (-not $name.Contains($state.Title)) { continue }
        if ("$($l.GetCachedPropertyValue($Link))" -notmatch '/album/([A-Za-z0-9]{22})') { continue }
        $id = $matches[1]
        if ($name.Length -gt $state.Title.Length -and $artist -and $name.Contains($artist)) { return $id }
        if ($name -eq $state.Title) { $second = $id }
    }
    $second
}

# The lines of an album as Spotify has them loaded: number first, length at the end.
function Get-Lines($grid) {
    foreach ($line in $grid.FindAll($Below, $isLine)) {
        $name = $line.Current.Name
        if ($name -match '^(\d+) .+ \d+:\d\d') { [pscustomobject]@{ Number = [int]($name -split ' ')[0]; Name = $name; Line = $line } }
    }
}

function Find-Song($album, $number, $title, $milliseconds, $anyGrid) {
    $clock = [Diagnostics.Stopwatch]::StartNew(); $edge = ''; $same = 0; $turn = 1
    do {
        $window = Get-Window
        if ($window -ne [IntPtr]::Zero) {
            foreach ($grid in $Element::FromHandle($window).FindAll($Below, $isGrid)) {
                if ($grid.Current.Name -ne $album -and -not ($anyGrid -and $clock.ElapsedMilliseconds -gt 4000)) { continue }
                $lines = @(Get-Lines $grid)
                if (-not $lines) { continue }
                foreach ($l in $lines) { if ($l.Number -eq $number -and $l.Name.Contains($title)) { return $l.Line } }
                if ($milliseconds -eq 0) { continue }
                # further lines are loaded by scrolling
                $down = ($number -gt $lines[-1].Number) -eq ($turn -gt 0)
                $last = if ($down) { $lines[-1] } else { $lines[0] }
                if ($last.Name -eq $edge) { $same++; if ($same -ge 8) { $turn = -$turn; $same = 0 } } else { $edge = $last.Name; $same = 0 }
                $last.Line.GetCurrentPattern([System.Windows.Automation.ScrollItemPattern]::Pattern).ScrollIntoView()
            }
        }
        if ($milliseconds -gt 0) { Start-Sleep -Milliseconds 120 }
        if ($script:next.IsCompleted) { return $null } # something newer to do
    } while ($clock.ElapsedMilliseconds -lt $milliseconds)
}

function Set-Position($milliseconds) { [void](Wait-Result ((Get-Session).TryChangePlaybackPositionAsync([long]$milliseconds * 10000)) ([bool])) }

function Start-Song($id, $number, $position, $play, $title, $album) {
    $clock = [Diagnostics.Stopwatch]::StartNew()
    if (-not (Get-Process Spotify -ErrorAction SilentlyContinue)) { return "failed`tnot-running" }
    if ($id -notmatch '^[A-Za-z0-9]{22}$') { return "failed`tno-album" }
    $before = [Ts3jBridge.Win]::GetForegroundWindow()
    $window = Get-Window
    $small = $window -eq [IntPtr]::Zero -or [Ts3jBridge.Win]::IsIconic($window)
    $line = $null
    if ($script:open -eq $id) { $line = Find-Song $album $number $title 0 $false }
    $opened = $false
    if (-not $line) {
        Start-Process "spotify:album:$id"
        $opened = $true
        $script:open = $id
        $line = Find-Song $album $number $title 12000 $true
    }
    $answer = "failed`tnot-found"
    if ($line) {
        $line.FindFirst($Below, $isButton).GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke()
        for ($i = 0; $i -lt 40; $i++) {
            Start-Sleep -Milliseconds 100
            $now = Get-State
            if ($now -and $now.Title -eq $title -and $now.Playing) { $answer = 'started'; break }
        }
        if ($answer -eq 'started') {
            if ($play) { $position += $clock.ElapsedMilliseconds }
            if ($position -gt 1500) { Set-Position $position }
            if (-not $play) { [void](Wait-Result ((Get-Session).TryPauseAsync()) ([bool])) }
        }
    }
    if ($opened) { # Spotify came to the front: put things back
        $window = Get-Window
        if ($small) { [void][Ts3jBridge.Win]::ShowWindowAsync($window, 6) }
        elseif ($before -ne [IntPtr]::Zero -and $before -ne $window) { [void][Ts3jBridge.Win]::SetForegroundWindow($before) }
    }
    if ($script:next.IsCompleted -and $answer -ne 'started') { return "failed`tnewer" }
    $answer
}

$open = ''; $key = ''; $id = ''; $tries = 0; $round = 0
$next = $in.ReadLineAsync()
while ($true) {
    while ($next.IsCompleted) {
        $command = $next.Result
        if ($null -eq $command) { exit }
        $next = $in.ReadLineAsync()
        $c = $command -split "`t"
        try {
            switch ($c[0]) {
                'play' { [void](Wait-Result ((Get-Session).TryPlayAsync()) ([bool])) }
                'pause' { [void](Wait-Result ((Get-Session).TryPauseAsync()) ([bool])) }
                'seek' { Set-Position $c[1] }
                'start' { $out.WriteLine((Start-Song $c[1] ([int]$c[2]) ([long]$c[3]) ($c[4] -eq '1') $c[5] $c[6])) }
            }
        } catch { if ($c[0] -eq 'start') { $out.WriteLine("failed`t" + (Get-Clean $_.Exception.Message)) } }
    }
    try {
        $state = Get-State
        if (-not $state -or -not $state.Title) { $out.WriteLine('none'); $key = '' }
        else {
            $now = $state.Title + "`t" + $state.Artist + "`t" + $state.Album
            if ($now -ne $key) { $key = $now; $id = ''; $tries = 0 }
            if (-not $id -and $tries -lt 12) { $tries++; try { $id = Get-AlbumId $state } catch {} }
            $out.WriteLine(("state", [int]$state.Playing, $state.Position, $state.Length, $state.Number, $id, $now) -join "`t")
        }
    } catch { $out.WriteLine('none') }
    [void]$next.Wait(300)
}
