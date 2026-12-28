# Build verification only: this image does not include an interactive game API.
FROM maven:3.9-eclipse-temurin-17 AS forge-build
ARG FORGE_TAG=forge-2.0.16
ARG FORGE_REVISION=583714b8bfbd9cb04f8bc39ad95861190caf7691
# 1 (default): apply the performance and payment prediction patches in forge-patches/.
# 0: build plain upstream Forge for comparison.
ARG FORGE_PATCHES=1
WORKDIR /opt/forge-source
COPY forge-patches/*.patch forge-patches/build-local.sh forge-patches/check-cardproperty.sh /opt/forge-patches/
# Upstream Forge at a release tag, then the patches (each checked with git apply --check first: one that no longer
# applies stops the build and names itself), then the purity guard of patch 0002. The modules install in dependency
# order (parent POM, core, game, ai) because Forge does not publish them, and
# flatten:flatten resolves the ${revision} placeholder in the installed POMs.
RUN git clone --depth 1 --branch "$FORGE_TAG" https://github.com/Card-Forge/forge.git forge \
 && cd forge \
 && test "$(git rev-parse HEAD)" = "$FORGE_REVISION" \
 && if [ "$FORGE_PATCHES" = "1" ]; then \
      sh /opt/forge-patches/build-local.sh --apply-only "$FORGE_TAG" || exit 1; \
    else echo "building unpatched upstream Forge (FORGE_PATCHES=$FORGE_PATCHES)"; fi \
 && mvn -N -B -q -DskipTests -s .mvn/local-settings.xml flatten:flatten install \
 && for module in forge-core forge-game forge-ai; do \
      (cd "$module" && mvn -B -q -DskipTests -s ../.mvn/local-settings.xml flatten:flatten install) || exit 1; \
    done
# Keep corresponding source, licenses, build scripts and compiled jars
# together. Do not distribute a jar-only image without corresponding source.
LABEL org.opencontainers.image.description="Forge build verification; no interactive game server" deckbench.forge-patches="$FORGE_PATCHES"
CMD ["sh", "-c", "echo 'Forge core/game/ai compiled. Interactive game bridge is not implemented.'"]

# Development bridge retains all corresponding source and build tools.
FROM forge-build AS bridge
RUN cd /opt/forge-source/forge/forge-gui \
 && mvn -B -q -DskipTests -s ../.mvn/local-settings.xml flatten:flatten install
WORKDIR /opt/deckbench-bridge
COPY bridge/pom.xml ./pom.xml
COPY bridge/src ./src
COPY bridge/data ./data
COPY LICENSE NOTICE.md ./
# Unreleased cards, where Forge looks for custom ones (custom/README.md); the tests below play them.
COPY custom/ /root/.forge/custom/
# The local development build skips the Java tests (compose.yaml sets SKIP_TESTS); a deployed image always runs them.
ARG SKIP_TESTS=false
RUN mvn -B -q -Dforge.assets=/opt/forge-source/forge/forge-gui/ -DskipTests=${SKIP_TESTS} verify dependency:copy-dependencies -DincludeScope=runtime
COPY Dockerfile compose.yaml README.md smoke.mjs ./distribution/
COPY forge-patches/ ./distribution/forge-patches/
ENV FORGE_ASSETS=/opt/forge-source/forge/forge-gui/ FORGE_BIND=0.0.0.0 FORGE_BOT_AGENT=rl.play.TabAgent:mode=full
LABEL org.opencontainers.image.description="Experimental Forge human bridge; Team-Up readiness false"
CMD ["java", "-Xmx1500m", "-XX:+ExitOnOutOfMemoryError", "-cp", "target/classes:target/dependency/*", "deckbench.bridge.BridgeServer"]

# From here on: the same Forge and bridge as WebAssembly, for games in the player's own browser (wasm/README.md). The server's
# image stops above, and builds none of this.
FROM bridge AS browser-classes
COPY wasm/one-thread.patch /wasm/
RUN cd /opt/forge-source/forge && git apply /wasm/one-thread.patch && mkdir /wasm/forge && javac -nowarn -parameters -proc:none -encoding UTF-8 \
    -cp "/opt/deckbench-bridge/target/dependency/*" -d /wasm/forge $(sed -n 's#^+++ b/##p' /wasm/one-thread.patch)
# What a game reads: every card, and no pictures, sounds, quests or other languages.
RUN mkdir -p /wasm/data/res/languages && cd /opt/forge-source/forge/forge-gui/res \
 && cp -r ai blockdata cardsfolder defaults draft editions formats lists setlookup tokenscripts /wasm/data/res/ && cp languages/en-US.properties /wasm/data/res/languages/

# Games as the server plays them, to hold the browser's engine to.
FROM bridge AS browser-recordings
COPY wasm/check/deckbench /wasm/check/deckbench
COPY wasm/src/rl /wasm/check/rl
RUN mkdir /wasm/classes /wasm/games && javac -nowarn -cp "target/classes:target/dependency/*" -d /wasm/classes /wasm/check/deckbench/bridge/*.java /wasm/check/rl/play/*.java
# Each with a home of its own: Forge fails when two start at once and create the same folders there.
RUN for seed in 2 3 4 5; do mkdir /tmp/home$seed && cp -r /root/.forge /tmp/home$seed/ && java -Duser.home=/tmp/home$seed -cp "/wasm/classes:target/classes:target/dependency/*" deckbench.bridge.RecordGame data/bench/decks.json $seed 150 /wasm/games/$seed.json > /tmp/$seed.log 2>&1 & done; wait; \
    for seed in 2 3 4 5; do test -s /wasm/games/$seed.json || { tail -30 /tmp/$seed.log; exit 1; }; done
# Shorter ones with the project's bot, whose search is given work instead of time so that it can be repeated.
RUN for seed in 2 3; do mkdir /tmp/bot$seed && cp -r /root/.forge /tmp/bot$seed/ && java -Duser.home=/tmp/bot$seed -cp "/wasm/classes:target/classes:target/dependency/*" deckbench.bridge.RecordGame data/bench/decks.json $seed 12 /wasm/games/bot-$seed.json 8000 > /tmp/bot-$seed.log 2>&1 & done; wait; \
    for seed in 2 3; do test -s /wasm/games/bot-$seed.json || { tail -30 /tmp/bot-$seed.log; exit 1; }; done

FROM scratch AS toolchain-arm64
ADD --checksum=sha256:df0cfac80ee066e510c025a5a2160796a6134e3651117655faa407a0eb95bec2 https://github.com/graalvm/oracle-graalvm-ea-builds/releases/download/jdk-25i7-25.0.5.1-ea.03/graalvm-jdk-25i7-25.0.5.1-ea.03_linux-aarch64_bin.tar.gz /graalvm.tar.gz
ADD --checksum=sha256:4b6bd61ba6cd3b18c993b4657d93426c782f9b91b74be0d38018cd8be1319376 https://github.com/WebAssembly/binaryen/releases/download/version_123/binaryen-version_123-aarch64-linux.tar.gz /binaryen.tar.gz
FROM scratch AS toolchain-amd64
ADD --checksum=sha256:5d83ff91be4af4f35e60ae3798f7420ee67ba1af4aa96f04679f166148b13eee https://github.com/graalvm/oracle-graalvm-ea-builds/releases/download/jdk-25i7-25.0.5.1-ea.03/graalvm-jdk-25i7-25.0.5.1-ea.03_linux-x64_bin.tar.gz /graalvm.tar.gz
ADD --checksum=sha256:e959f2170af4c20c552e9de3a0253704d6a9d2766e8fdb88e4d6ac4bae9388fe https://github.com/WebAssembly/binaryen/releases/download/version_123/binaryen-version_123-x86_64-linux.tar.gz /binaryen.tar.gz
FROM toolchain-${TARGETARCH} AS toolchain

FROM node:24-bookworm-slim AS browser-build
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends gcc libc6-dev zlib1g-dev > /dev/null && rm -rf /var/lib/apt/lists/*
COPY --from=toolchain / /tmp/toolchain/
RUN for tool in graalvm binaryen; do mkdir /opt/$tool && tar xzf /tmp/toolchain/$tool.tar.gz -C /opt/$tool --strip-components=1 || exit 1; done && rm -r /tmp/toolchain
ENV JAVA_HOME=/opt/graalvm PATH=/opt/graalvm/bin:/opt/binaryen/bin:$PATH
WORKDIR /wasm
COPY --from=bridge /opt/deckbench-bridge/target/dependency ./lib
COPY --from=bridge /opt/deckbench-bridge/target/classes ./classes
COPY --from=browser-classes /wasm/forge ./forge
COPY --from=browser-classes /wasm/data ./data
COPY bridge/data/models ./models
COPY --from=browser-recordings /wasm/classes ./check
COPY bridge/data/bench/decks.json ./
COPY custom /root/.forge/custom
COPY wasm/metadata.mjs wasm/pack.mjs ./
# The card scripts are one file in there: as 34,000, they would take 400 MB of the engine's memory (one-thread.patch, CardStorageReader).
RUN mkdir -p out config/listed && node pack.mjs scripts.pack data/res/cardsfolder . \
 && rm -r data/res/cardsfolder && mkdir data/res/cardsfolder && mv scripts.pack data/res/cardsfolder/ \
 && node pack.mjs out/forge.pack data /forge /root/.forge/custom /home/.forge/custom \
 && node pack.mjs out/bot.pack models data/models \
 && node metadata.mjs classes lib/forge-core-*.jar lib/forge-game-*.jar lib/forge-ai-*.jar > config/listed/reachability-metadata.json
# What a list by package misses, noted while two games are played. The agent slows undo down so much that a game would take many
# minutes, so each is cut off after one.
RUN for seed in 2 3; do mkdir /tmp/home$seed && cp -r /root/.forge /tmp/home$seed/ && FORGE_ASSETS=/wasm/data/ timeout 60 java -Dforge.lazy=true -Duser.home=/tmp/home$seed \
      -agentlib:native-image-agent=config-output-dir=config/seen$seed,config-write-period-secs=5,config-write-initial-delay-secs=5 \
      -cp "check:forge:classes:lib/*" deckbench.bridge.RecordGame decks.json $seed 150 /tmp/$seed.json > /tmp/$seed.log 2>&1 & done; wait; \
    for seed in 2 3; do test -s config/seen$seed/reachability-metadata.json || { tail -30 /tmp/$seed.log; exit 1; }; done
COPY wasm/src ./src
RUN javac -nowarn -parameters -proc:none -encoding UTF-8 --add-modules org.graalvm.webimage.api -cp "forge:classes:lib/*" -d forge src/deckbench/bridge/*.java src/rl/play/*.java
# Extra arguments for the compiler: -Ob compiles faster and runs slower, -H:+DebugNames names methods in stack traces.
ARG COMPILE_ARGS=
RUN native-image --tool:svm-wasm --no-fallback --add-modules org.graalvm.webimage.api -H:+UnlockExperimentalVMOptions \
      --report-unsupported-elements-at-runtime -H:ConfigurationFileDirectories=config/listed,config/seen2,config/seen3 -H:IncludeResourceBundles=en-US \
      --initialize-at-run-time=forge,deckbench,rl,org.tinylog,org.slf4j,io.netty,io.sentry --initialize-at-build-time=com.google.common.util.concurrent \
      -Djava.awt.headless=true -J-Xmx6g $COMPILE_ARGS -cp "forge:classes:lib/*" -o out/engine deckbench.bridge.BrowserTable \
 && rm -f out/*.wat

FROM browser-build AS browser-check
COPY --from=browser-recordings /wasm/games ./games
COPY wasm/check/replay.mjs ./
# Three at a time, each with little more memory than a long game needs, so an engine that starts needing more is noticed here.
RUN ls games/*.json | xargs -P 3 -I{} sh -c 'timeout 180 node --max-old-space-size=700 replay.mjs out {} 2>{}.log || { echo "{} failed"; tail -30 {}.log; exit 1; }'

# docker build --target browser --output wasm/out .
FROM scratch AS browser
COPY --from=browser-check /wasm/out /
