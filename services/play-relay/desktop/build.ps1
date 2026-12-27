# Packs the panel and the bridge, with its own Java, into a folder for Windows, and next to it the installer that carries that folder.
# Needs Docker with the bridge's image and a JDK 17 for Windows (JAVA_HOME). The panel is compiled with the .NET Framework
# that every Windows 10 and 11 has.
#   services\play-relay\desktop\build.ps1 -Out <folder> [-Version 0.1.0] [-Image name]
#   services\play-relay\desktop\build.ps1 -Out <folder> -PanelOnly      just Magikita.exe, to look at it
param([Parameter(Mandatory)][string]$Out, [string]$Version = '0.1.0', [string]$Image = 'deckbench-own-computer:build', [switch]$PanelOnly)
$ErrorActionPreference = 'Stop'
function Check($what) { if ($LASTEXITCODE) { throw "$what failed" } }
$Out = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Out)
if (Test-Path $Out) { throw "$Out already exists" }
$installer = Join-Path (Split-Path $Out) "Magikita-$Version-Setup.exe"
if (-not $PanelOnly -and (Test-Path $installer)) { throw "$installer already exists" }
$net = "$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319"
$work = Join-Path ([IO.Path]::GetTempPath()) ('magikita-pack-' + [guid]::NewGuid())
New-Item -ItemType Directory -Force $work, "$work\app" | Out-Null
$box = $null
try {
  [IO.File]::WriteAllText("$work\Version.cs", "[assembly: System.Reflection.AssemblyTitle(`"Magikita`")]`n[assembly: System.Reflection.AssemblyProduct(`"Magikita`")]`n[assembly: System.Reflection.AssemblyVersion(`"$Version`")]`n[assembly: System.Reflection.AssemblyInformationalVersion(`"$Version`")]`n")
  function Compile($to, $main, $more) {
    & "$net\csc.exe" /nologo /codepage:65001 /optimize+ /warnaserror+ /target:winexe /platform:x64 "/out:$to" "/win32icon:$PSScriptRoot\Magikita.ico" "/win32manifest:$PSScriptRoot\app.manifest" `
      "/lib:$net,$net\WPF" /r:WindowsBase.dll /r:PresentationCore.dll /r:PresentationFramework.dll /r:System.Xaml.dll /r:System.Web.Extensions.dll $more `
      $main "$PSScriptRoot\Panel.cs" "$PSScriptRoot\Engine.cs" "$PSScriptRoot\Host.cs" "$work\Version.cs"
    Check "Compiling $(Split-Path -Leaf $to)"
  }
  Compile "$work\app\Magikita.exe" "$PSScriptRoot\App.cs" @()
  $setup = '/r:System.IO.Compression.dll', '/r:System.IO.Compression.FileSystem.dll', '/r:Microsoft.CSharp.dll'
  if (-not $PanelOnly) {
    if (-not $env:JAVA_HOME -or -not (Select-String -Quiet 'JAVA_VERSION="17' "$env:JAVA_HOME\release")) { throw 'Set JAVA_HOME to a JDK 17 for Windows' }
    if (-not $env:PLAY_RELAY_URL) { throw 'Set PLAY_RELAY_URL to the address of the relay the app connects to' }
    $jdk = "$env:JAVA_HOME\bin"; $engine = "$work\app\engine"
    New-Item -ItemType Directory -Force $engine | Out-Null
    # Put together inside the image and brought out as one file: copied one by one, the 34,000 cards take minutes on Windows.
    # Only what a table opens (assets.txt, shared with the Mac), and the cards as the one archive Forge also reads.
    $gather = @'
set -e
cd /opt/deckbench-bridge; e=/tmp/engine; res=/opt/forge-source/forge/forge-gui/res
mkdir -p $e/lib $e/assets/res/cardsfolder /tmp/cards
cp -r target/dependency/. $e/lib/; cp -r data LICENSE NOTICE.md $e/; cp -r distribution $e/source-info; cp -r /root/.forge/custom $e/custom
rm $e/source-info/README.md # how our own server runs; the app's source has its own (source.sh)
(cd $res; tar -cf - @PARTS@) | tar -xf - -C $e/assets/res
(cd $res/cardsfolder; find . -type f -name '*.txt' -print0 | tar --null -T - -cf -) | tar -xf - -C /tmp/cards
jar --create --no-manifest --file $e/assets/res/cardsfolder/cardsfolder.zip -C /tmp/cards .
jar --create --file $e/lib/deckbench-bridge.jar -C target/classes .
tar -cf /tmp/engine.tar -C $e .
'@
    $parts = (Get-Content "$PSScriptRoot\..\assets.txt" | Where-Object { $_ -and $_ -ne 'cardsfolder' }) -join ' '
    [IO.File]::WriteAllText("$work\gather.sh", $gather.Replace('@PARTS@', $parts).Replace([string][char]13, ''))
    $box = docker create --network none $Image bash /tmp/gather.sh; Check 'docker create'
    docker cp -q "$work\gather.sh" "${box}:/tmp/gather.sh"; Check 'Copying the script'
    docker start -a $box; Check 'Putting the engine together'
    docker cp -q "${box}:/tmp/engine.tar" "$work\engine.tar"; Check 'Copying the engine'
    & "$env:WINDIR\System32\tar.exe" -xf "$work\engine.tar" -C $engine; Check 'Unpacking the engine'
    [IO.File]::WriteAllText("$engine\relay.txt", $env:PLAY_RELAY_URL)
    & "$jdk\jlink.exe" --add-modules 'java.se,jdk.httpserver,jdk.unsupported,jdk.crypto.ec,jdk.charsets,jdk.zipfs,jdk.localedata' `
      --strip-debug --no-header-files --no-man-pages --output "$engine\java"; Check 'jlink'
  }
  New-Item -ItemType Directory -Force (Split-Path $Out) | Out-Null
  if (-not $PanelOnly) {
    # The same program without the app inside it is what uninstalls it.
    Compile "$work\app\Uninstall.exe" "$PSScriptRoot\setup\Setup.cs" $setup
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [IO.Compression.ZipFile]::CreateFromDirectory("$work\app", "$work\app.zip")
    Compile "$work\Setup.exe" "$PSScriptRoot\setup\Setup.cs" ($setup + "/resource:$work\app.zip,app.zip")
    Copy-Item "$work\Setup.exe" $installer
  }
  Copy-Item -Recurse "$work\app" $Out   # Not moved: the temporary folder may be on another drive.
} finally {
  if ($box) { docker rm $box | Out-Null }
  Remove-Item -Recurse -Force $work
}
if (-not $PanelOnly) { '{0}: {1:N0} MB' -f $installer, ((Get-Item $installer).Length / 1MB) }
'{0}: {1:N0} MB' -f $Out, ((Get-ChildItem $Out -Recurse -File | Measure-Object Length -Sum).Sum / 1MB)
