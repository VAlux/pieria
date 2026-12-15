FROM eclipse-temurin:25-jdk-noble AS build
ARG TARGETARCH
ARG PIERIA_VERSION
ENV SQLITE_VEC_VERSION=0.1.9
RUN apt-get update && apt-get install --no-install-recommends -y build-essential curl git \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle/ gradle/
COPY modules/ modules/
COPY packaging/native/README.md packaging/native/README.md
COPY .github/scripts/fetch-sqlite-vec.sh .github/scripts/fetch-sqlite-vec.sh
RUN case "$TARGETARCH" in \
      amd64) platform=linux-x86_64 ;; \
      arm64) platform=linux-aarch64 ;; \
      *) exit 1 ;; \
    esac \
    && bash .github/scripts/fetch-sqlite-vec.sh "$platform" \
    && ./gradlew --no-daemon -PpieriaVersion="$PIERIA_VERSION" \
         :daemon:buildTreeSitterLibraries :daemon:bootJar :harvesters:bootJar

FROM eclipse-temurin:25-jre-noble
RUN apt-get update && apt-get install --no-install-recommends -y git \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --uid 10001 --create-home pieria \
    && install -d -o pieria -g pieria /var/lib/pieria /var/lib/pieria/config
WORKDIR /opt/pieria
COPY --from=build /src/modules/daemon/build/libs/pieria-daemon.jar ./
COPY --from=build /src/modules/harvesters/build/libs/pieria-harvest.jar ./
COPY --chmod=755 packaging/docker/pieria-harvest ./
USER pieria
EXPOSE 8077
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-jar", "/opt/pieria/pieria-daemon.jar"]
