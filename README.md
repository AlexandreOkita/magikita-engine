# Magikita 0.2.3: source code

The source of Magikita's rules engine and of its app for hosting games, for the Mac and Windows, under the GNU General Public License, version 3 (`LICENSE`).
You may use, study, change and share it under that license. It comes with no warranty.

- `forge/`: Forge 2.0.16, the rules engine (https://github.com/Card-Forge/forge), already with the changes made for this app. Those
  changes, from November and December 2026, are one by one in `services/forge-play/forge-patches`. Parts of Forge that the app does
  not use (its own programs, adventure, quest, music, skins) are left out.
- `services/forge-play/`: the bridge, which plays Forge's games through the network, with its bots' data and extra cards.
- `services/forge-play/wasm/`: what compiles Forge and the bridge to WebAssembly, for games in the browser; its README says how to build it.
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

    services/play-relay/mac/build.sh "$PWD/built" 0.2.3

Windows, with its installer (on Windows, with `JAVA_HOME` at a JDK 17):

    services\play-relay\desktop\build.ps1 -Out "$PWD\built\Magikita" -Version 0.2.3 -Image deckbench-forge-bridge:local

Windows without the installer, from a Mac or Linux (with the .NET SDK, and `WINDOWS_JDK` at a JDK 17 for Windows, unzipped):

    services/play-relay/desktop/build.sh "$PWD/built" 0.2.3

A changed app runs like the original one: on the Mac, `build.sh` signs it for the computer that packs it.

All need `PLAY_RELAY_URL`, the address of the relay that takes the players to the computer that hosts: this package does not include one.

## Libraries and Java

The app also carries, unchanged, its own Java 17 (Eclipse Temurin, https://adoptium.net), under the GPL version 2 with the Classpath
Exception; its notices are in the app's `engine/java/legal`. Its source is the file `OpenJDK17U-jdk-sources_...tar.gz`, published next
to each download of the app.

The libraries below come from Maven Central, each under its own license, and their sources are in `libraries/`; `lz4-java`
also has its whole repository there, for its part in C. Not there, because nobody publishes them that way: `xmlpull`, four small
interfaces in the public domain; and `netty-all` and `listenablefuture`, which have no code.

- apfloat-1.10.1.jar
- checker-qual-3.43.0.jar
- commons-lang3-3.18.0.jar
- commons-math3-3.6.1.jar
- commons-text-1.12.0.jar
- error_prone_annotations-2.27.0.jar
- failureaccess-1.0.2.jar
- gson-2.11.0.jar
- guava-33.3.1-android.jar
- j2objc-annotations-3.0.0.jar
- javax.servlet-api-3.1.0.jar
- jetty-client-9.4.57.v20241219.jar
- jetty-http-9.4.57.v20241219.jar
- jetty-io-9.4.57.v20241219.jar
- jetty-security-9.4.57.v20241219.jar
- jetty-server-9.4.57.v20241219.jar
- jetty-servlet-9.4.57.v20241219.jar
- jetty-util-9.4.57.v20241219.jar
- jetty-util-ajax-9.4.57.v20241219.jar
- jgrapht-core-1.5.2.jar
- jheaps-0.14.jar
- jsr305-3.0.2.jar
- listenablefuture-9999.0-empty-to-avoid-conflict-with-guava.jar
- lz4-java-1.10.2.jar
- mxparser-1.2.2.jar
- netty-all-4.1.115.Final.jar
- netty-buffer-4.1.115.Final.jar
- netty-codec-4.1.115.Final.jar
- netty-codec-dns-4.1.115.Final.jar
- netty-codec-haproxy-4.1.115.Final.jar
- netty-codec-http-4.1.115.Final.jar
- netty-codec-http2-4.1.115.Final.jar
- netty-codec-memcache-4.1.115.Final.jar
- netty-codec-mqtt-4.1.115.Final.jar
- netty-codec-redis-4.1.115.Final.jar
- netty-codec-smtp-4.1.115.Final.jar
- netty-codec-socks-4.1.115.Final.jar
- netty-codec-stomp-4.1.115.Final.jar
- netty-codec-xml-4.1.115.Final.jar
- netty-common-4.1.115.Final.jar
- netty-handler-4.1.115.Final.jar
- netty-handler-proxy-4.1.115.Final.jar
- netty-handler-ssl-ocsp-4.1.115.Final.jar
- netty-resolver-4.1.115.Final.jar
- netty-resolver-dns-4.1.115.Final.jar
- netty-resolver-dns-classes-macos-4.1.115.Final.jar
- netty-resolver-dns-native-macos-4.1.115.Final-osx-aarch_64.jar
- netty-resolver-dns-native-macos-4.1.115.Final-osx-x86_64.jar
- netty-transport-4.1.115.Final.jar
- netty-transport-classes-epoll-4.1.115.Final.jar
- netty-transport-classes-kqueue-4.1.115.Final.jar
- netty-transport-native-epoll-4.1.115.Final-linux-aarch_64.jar
- netty-transport-native-epoll-4.1.115.Final-linux-riscv64.jar
- netty-transport-native-epoll-4.1.115.Final-linux-x86_64.jar
- netty-transport-native-kqueue-4.1.115.Final-osx-aarch_64.jar
- netty-transport-native-kqueue-4.1.115.Final-osx-x86_64.jar
- netty-transport-native-unix-common-4.1.115.Final.jar
- netty-transport-rxtx-4.1.115.Final.jar
- netty-transport-sctp-4.1.115.Final.jar
- netty-transport-udt-4.1.115.Final.jar
- org.jupnp-3.0.5.jar
- org.jupnp.support-3.0.5.jar
- rssreader-3.8.2.jar
- sentry-8.21.1.jar
- slf4j-api-2.0.11.jar
- slf4j-tinylog-2.7.0.jar
- tinylog-api-2.7.0.jar
- tinylog-impl-2.7.0.jar
- xmlpull-1.1.3.4a.jar
- xstream-1.4.21.jar
