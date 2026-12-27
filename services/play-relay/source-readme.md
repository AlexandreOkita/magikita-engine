# Magikita @VERSION@: source code

The source of Magikita's rules engine and of its app for hosting games, for the Mac and Windows, under the GNU General Public License, version 3 (`LICENSE`).
You may use, study, change and share it under that license. It comes with no warranty.

- `forge/`: Forge 2.0.16, the rules engine (https://github.com/Card-Forge/forge), already with the changes made for this app. Those
  changes, from November and December 2026, are one by one in `services/forge-play/forge-patches`. Parts of Forge that the app does
  not use (its own programs, adventure, quest, music, skins) are left out.
- `services/forge-play/`: the bridge, which plays Forge's games through the network, with its bots' data and extra cards.
- `services/play-relay/mac` and `services/play-relay/desktop`: the panels for the Mac and Windows.
- `services/play-relay/*.sh`: the scripts that pack them.

## Building the engine

With a JDK 17 and Maven 3.9, from this folder:

    root="$PWD"
    cd "$root/forge"
    mvn -N -B -DskipTests -s .mvn/local-settings.xml flatten:flatten install
    for module in forge-core forge-game forge-ai forge-gui; do
      (cd "$module" && mvn -B -DskipTests -s ../.mvn/local-settings.xml flatten:flatten install) || break
    done
    cd "$root/services/forge-play/bridge"
    mvn -B -DskipTests package dependency:copy-dependencies -DincludeScope=runtime

The bridge is then in `target/classes` and its libraries in `target/dependency`.

## Packing the apps

The packing scripts take the engine from a Docker image, which downloads the same Forge and applies the same changes:

    docker compose -f services/forge-play/compose.yaml --profile development build bridge

Mac (Apple Silicon, with Xcode and `JAVA_HOME` at a JDK 17):

    services/play-relay/mac/build.sh "$PWD/built" @VERSION@

Windows, with its installer (on Windows, with `JAVA_HOME` at a JDK 17):

    services\play-relay\desktop\build.ps1 -Out "$PWD\built\Magikita" -Version @VERSION@ -Image deckbench-forge-bridge:local

Windows without the installer, from a Mac or Linux (with the .NET SDK, and `WINDOWS_JDK` at a JDK 17 for Windows, unzipped):

    services/play-relay/desktop/build.sh "$PWD/built" @VERSION@

A changed app runs like the original one: on the Mac, `build.sh` signs it for the computer that packs it.

All need `PLAY_RELAY_URL`, the address of the relay that takes the players to the computer that hosts: this package does not include one.

## Libraries and Java

The app also carries, unchanged, its own Java 17 (Eclipse Temurin, https://adoptium.net), under the GPL version 2 with the Classpath
Exception; its notices are in the app's `engine/java/legal`. Its source is the file `OpenJDK17U-jdk-sources_...tar.gz`, published next
to each download of the app.

The libraries below come from Maven Central, each under its own license, and their sources are in `libraries/`; `lz4-java`
also has its whole repository there, for its part in C. Not there, because nobody publishes them that way: `xmlpull`, four small
interfaces in the public domain; and `netty-all` and `listenablefuture`, which have no code.

