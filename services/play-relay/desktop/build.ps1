# Packs the panel and the bridge, with its own Java, into a folder for Windows: whoever hosts installs nothing else.
# Needs Docker with the bridge's image and a JDK 17 for Windows (JAVA_HOME). The panel is compiled with the .NET Framework
# that every Windows 10 and 11 has.
#   services\play-relay\desktop\build.ps1 -Out <folder> [-Version 0.1.0] [-Image name]
#   services\play-relay\desktop\build.ps1 -Out <folder> -PanelOnly      just Magikita.exe, to look at it
param([Parameter(Mandatory)][string]$Out, [string]$Version = '0.1.0', [string]$Image = 'deckbench-own-computer:build', [switch]$PanelOnly)
$ErrorActionPreference = 'Stop'
function Check($what) { if ($LASTEXITCODE) { throw "$what failed" } }
$Out = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Out)
if (Test-Path $Out) { throw "$Out already exists" }
$net = "$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319"
$work = Join-Path ([IO.Path]::GetTempPath()) ('magikita-pack-' + [guid]::NewGuid())
New-Item -ItemType Directory -Force $work, "$work\app" | Out-Null
$box = $null
try {
  [IO.File]::WriteAllText("$work\Version.cs", "[assembly: System.Reflection.AssemblyTitle(`"Magikita`")]`n[assembly: System.Reflection.AssemblyProduct(`"Magikita`")]`n[assembly: System.Reflection.AssemblyVersion(`"$Version`")]`n[assembly: System.Reflection.AssemblyInformationalVersion(`"$Version`")]`n")
  & "$net\csc.exe" /nologo /codepage:65001 /optimize+ /warnaserror+ /target:winexe /platform:x64 "/out:$work\app\Magikita.exe" "/win32icon:$PSScriptRoot\Magikita.ico" "/win32manifest:$PSScriptRoot\app.manifest" `
    "/lib:$net,$net\WPF" /r:WindowsBase.dll /r:PresentationCore.dll /r:PresentationFramework.dll /r:System.Xaml.dll /r:System.Web.Extensions.dll `
    "$PSScriptRoot\App.cs" "$PSScriptRoot\Panel.cs" "$PSScriptRoot\Engine.cs" "$PSScriptRoot\Host.cs" "$work\Version.cs"
  Check 'Compiling the panel'
  if (-not $PanelOnly) {
    if (-not $env:JAVA_HOME -or -not (Select-String -Quiet 'JAVA_VERSION="17' "$env:JAVA_HOME\release")) { throw 'Set JAVA_HOME to a JDK 17 for Windows' }
    if (-not $env:PLAY_RELAY_URL) { throw 'Set PLAY_RELAY_URL to the address of the relay the app connects to' }
    $jdk = "$env:JAVA_HOME\bin"; $engine = "$work\app\engine"; $bridge = '/opt/deckbench-bridge'
    New-Item -ItemType Directory -Force "$engine\lib", "$engine\assets\res\cardsfolder" | Out-Null
    [IO.File]::WriteAllText("$engine\relay.txt", $env:PLAY_RELAY_URL)
    $box = docker create $Image; Check 'docker create'
    foreach ($copy in @("$bridge/target/dependency/.", "$engine\lib"), @("$bridge/target/classes", "$work\classes"), @("$bridge/data", "$engine\data"),
        @("$bridge/distribution", "$engine\source-info"), @("$bridge/LICENSE", "$engine\LICENSE"), @("$bridge/NOTICE.md", "$engine\NOTICE.md"),
        @('/root/.forge/custom', "$engine\custom")) { docker cp -q "${box}:$($copy[0])" $copy[1]; Check "Copying $($copy[0])" }
    # Only what a table opens (assets.txt, shared with the Mac), and the cards as the one archive Forge also reads.
    foreach ($part in Get-Content "$PSScriptRoot\..\assets.txt") {
      $to = if ($part -eq 'cardsfolder') { "$work\cards" } else { "$engine\assets\res\$($part.Replace('/', '\'))" }
      New-Item -ItemType Directory -Force (Split-Path $to) | Out-Null
      docker cp -q "${box}:/opt/forge-source/forge/forge-gui/res/$part" $to; Check "Copying $part"
    }
    Get-ChildItem "$work\cards" -Recurse -File | Where-Object Extension -ne '.txt' | Remove-Item -Force
    & "$jdk\jar.exe" --create --no-manifest --file "$engine\assets\res\cardsfolder\cardsfolder.zip" -C "$work\cards" .; Check 'Packing the cards'
    & "$jdk\jar.exe" --create --file "$engine\lib\deckbench-bridge.jar" -C "$work\classes" .; Check 'Packing the bridge'
    & "$jdk\jlink.exe" --add-modules 'java.se,jdk.httpserver,jdk.unsupported,jdk.crypto.ec,jdk.charsets,jdk.zipfs,jdk.localedata' `
      --strip-debug --no-header-files --no-man-pages --output "$engine\java"; Check 'jlink'
  }
  New-Item -ItemType Directory -Force (Split-Path $Out) | Out-Null
  Copy-Item -Recurse "$work\app" $Out   # Not moved: the temporary folder may be on another drive.
} finally {
  if ($box) { docker rm $box | Out-Null }
  Remove-Item -Recurse -Force $work
}
'{0}: {1:N0} MB' -f $Out, ((Get-ChildItem $Out -Recurse -File | Measure-Object Length -Sum).Sum / 1MB)
