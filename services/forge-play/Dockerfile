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
