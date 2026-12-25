# Builds the modules and copies them into TeamSpeak. CLion's run configurations (.run) use it.
#
#   tools\dev.ps1 modules all          every module
#   tools\dev.ps1 modules video,direct only these
#   tools\dev.ps1 test                 builds everything and runs all tests, copies nothing
#
# -BuildOnly copies nothing. -Target is another folder than %APPDATA%\TS3Client\plugins.
param(
    [Parameter(Mandatory = $true)][ValidateSet('modules', 'test')][string]$What,
    [string]$Names = 'all',
    [switch]$BuildOnly,
    [string]$Target = "$env:APPDATA\TS3Client\plugins"
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$copies = -not $BuildOnly -and $What -eq 'modules'

function Stop-With([string]$text) {
    Write-Host ''
    Write-Host $text -ForegroundColor Red
    exit 1
}

function Assert-Closed {
    if ($copies -and (Get-Process 'ts3client*' -ErrorAction SilentlyContinue)) {
        Stop-With 'TeamSpeak is running. Close it completely (also in the tray), then click again. Nothing was copied.'
    }
}

function Find-First([string[]]$patterns) {
    foreach ($p in $patterns) {
        $found = Get-Item $p -ErrorAction SilentlyContinue | Sort-Object { [regex]::Replace($_.FullName, '\d+', { $args[0].Value.PadLeft(6, '0') }) } | Select-Object -Last 1
        if ($found) { return $found.FullName }
    }
}

function Invoke-Tool([string]$exe, [string[]]$arguments) {
    & $exe @arguments
    if ($LASTEXITCODE -ne 0) { Stop-With "That did not work, see above. Nothing was copied." }
}

function Set-Java {
    $wanted = @($env:JAVA_HOME, "$env:ProgramFiles\Java\jdk-25*", "$env:ProgramFiles\Eclipse Adoptium\jdk-25*", "$env:USERPROFILE\.jdks\*25*") | Where-Object { $_ }
    foreach ($w in $wanted) {
        $java = Find-First @($w)
        if ($java -and (Test-Path "$java\release") -and (Select-String -Path "$java\release" -Pattern 'JAVA_VERSION="25' -Quiet)) {
            $env:JAVA_HOME = $java
            return
        }
    }
    Stop-With 'No JDK 25 found. Install one, or set JAVA_HOME.'
}

function Invoke-Maven([string[]]$arguments, [string]$project = $root) {
    Set-Java
    $mvn = (Get-Command mvn.cmd -ErrorAction SilentlyContinue).Source
    if (-not $mvn) { $mvn = Find-First @("$env:USERPROFILE\.m2\wrapper\dists\apache-maven-3.9*\*\apache-maven-*\bin\mvn.cmd") }
    if (-not $mvn) { Stop-With 'Maven 3.9 was not found. Install it, or put it into PATH.' }
    Invoke-Tool $mvn (@('-B', '-ntp', '-q', '-T', '1C', '-f', "$project\pom.xml") + $arguments)
}

function Invoke-Native {
    $clion = Find-First @("$env:LOCALAPPDATA\Programs\CLion*\bin", "$env:ProgramFiles\JetBrains\CLion*\bin")
    if ($clion) { $env:PATH += ";$clion\cmake\win\x64\bin;$clion\ninja\win\x64;$clion\mingw\bin" }
    if (-not (Get-Command cmake -ErrorAction SilentlyContinue)) { Stop-With 'CMake was not found. Install it, or put it into PATH.' }
    Write-Host 'Building the native part'
    if (-not (Test-Path "$root\build\CMakeCache.txt")) {
        $how = @('-S', $root, '-B', "$root\build", '-DCMAKE_BUILD_TYPE=Release')
        if (Get-Command ninja -ErrorAction SilentlyContinue) { $how += @('-G', 'Ninja') }
        Invoke-Tool cmake $how
    }
    Invoke-Tool cmake @('--build', "$root\build", '--config', 'Release')
}

function Copy-Checked([string]$from, [string]$folder) {
    New-Item -ItemType Directory -Force $folder | Out-Null
    $to = Join-Path $folder (Split-Path $from -Leaf)
    Copy-Item $from $to -Force
    if ((Get-FileHash $from).Hash -ne (Get-FileHash $to).Hash) { Stop-With "$to could not be copied correctly." }
    Write-Host "  copied $(Split-Path $from -Leaf)"
}

# The modules need the SDK of the plugin, which is not in a public Maven repository. The project ts3jbridge is expected next to this one.
function Install-Sdk {
    $bridge = Join-Path (Split-Path $root) 'ts3jbridge'
    if (Test-Path "$bridge\ts3jbridge-sdk\pom.xml") {
        Write-Host 'Building the SDK of ts3jbridge'
        Invoke-Maven @('install', '-DskipTests', '-pl', 'ts3jbridge-sdk', '-am') $bridge
    } elseif (-not (Test-Path "$env:USERPROFILE\.m2\repository\com\github\ozanaaslan\ts3jbridge-sdk")) {
        Stop-With "The SDK is missing. Put the project ts3jbridge next to this folder, or run 'mvn install' in it."
    }
}

# Some modules also work in Shadow and are compiled against it. It is a project of its own and needs two modules from here.
function Install-Shadow {
    $shadow = Join-Path (Split-Path $root) 'ts3jbridge-shadow'
    if (Test-Path "$shadow\pom.xml") {
        Write-Host 'Building the module Shadow'
        Invoke-Maven @('install', '-DskipTests', '-pl', 'ts3jbridge-direct,ts3jbridge-files', '-am')
        Invoke-Maven @('install', '-DskipTests', '-pl', 'plugin', '-am') $shadow
    } elseif (-not (Test-Path "$env:USERPROFILE\.m2\repository\com\github\ozanaaslan\ts3jbridge-shadow")) {
        Stop-With "Shadow is missing. Put the project ts3jbridge-shadow next to this folder."
    }
}

$modules = Get-ChildItem "$root\ts3jbridge-*\src\main\resources\module.json" -ErrorAction SilentlyContinue |
    ForEach-Object { $_.FullName.Substring($root.Length + 1).Split('\')[0] -replace '^ts3jbridge-', '' } | Sort-Object -Unique
# Folders that are not in pom.xml are private: only built when they are named.
$public = $modules | Where-Object { Select-String -Path "$root\pom.xml" -SimpleMatch "<module>ts3jbridge-$_</module>" -Quiet }
$chosen = if ($Names -eq 'all') { $public } else { $Names.Split(',') | ForEach-Object { $_.Trim() } }
foreach ($m in $chosen) { if ($modules -notcontains $m) { Stop-With "There is no module '$m'. There are: $($modules -join ', ')" } }

$start = Get-Date
Assert-Closed
if ($copies -and -not (Test-Path "$Target\ts3jbridge_win64.dll")) {
    Stop-With "ts3jbridge is not installed in $Target yet. Install it first with 'Install plugin' in the project ts3jbridge. Nothing was copied."
}
Install-Sdk
Install-Shadow
switch ($What) {
    'modules' {
        if (-not (Test-Path "$root\build\out")) { Invoke-Native } # some modules contain small native programs
        Write-Host "Building $($chosen -join ', ')"
        $known = @($chosen | Where-Object { $public -contains $_ })
        if ($known) { Invoke-Maven @('package', '-DskipTests', '-pl', (($known | ForEach-Object { "ts3jbridge-$_" }) -join ','), '-am') }
        $private = @($chosen | Where-Object { $public -notcontains $_ })
        # They are projects of their own and find the others only in the local repository.
        if ($private) { Invoke-Maven @('install', '-DskipTests', '-pl', 'ts3jbridge-subtitles', '-am') }
        foreach ($m in $private) { Invoke-Maven @('package', '-DskipTests') "$root\ts3jbridge-$m" }
    }
    'test' {
        Invoke-Native
        Write-Host 'Building everything and running all tests, this takes a few minutes'
        Invoke-Maven @('package')
    }
}
if ($copies) {
    Assert-Closed # it may have been started in the meantime
    Write-Host "Copying to $Target"
    foreach ($m in $chosen) { Copy-Checked "$root\ts3jbridge-$m\target\$m.jar" "$Target\ts3jbridge\modules" }
}
Write-Host ''
Write-Host ("Done in {0:n0} s.{1}" -f ((Get-Date) - $start).TotalSeconds, $(if ($copies) { ' You can start TeamSpeak now.' })) -ForegroundColor Green
exit 0
