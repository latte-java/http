# The image tools/fuzz.sh runs Jazzer in. Everything is pinned: the JDK image by digest, and Jazzer by version and by
# the sha256 of its release tarball, which the build verifies. Jazzer only publishes this tarball for linux/arm64 and
# a different one for linux/amd64, so the build stops on any other architecture.
FROM eclipse-temurin:25-jdk@sha256:a3004be8af9de358fb952d3535a3c3475d16d32430b9dff29f91a6fb8f9c8677

RUN [ "$(uname -m)" = "aarch64" ] || { echo "The pinned Jazzer tarball is linux/arm64 only; got $(uname -m)" >&2; exit 1; }

ADD --checksum=sha256:16636a4d3e98f1d3a7fcf59d4ab37f5be1d1ad6df9d94d5c3ca8de644838e369 \
    https://github.com/CodeIntelligenceTesting/jazzer/releases/download/v0.30.0/jazzer-linux-arm64.tar.gz \
    /tmp/jazzer.tar.gz

RUN mkdir /opt/jazzer && tar -xzf /tmp/jazzer.tar.gz -C /opt/jazzer && rm /tmp/jazzer.tar.gz

COPY run-targets.sh /opt/fuzz/run-targets.sh

ENTRYPOINT ["/opt/fuzz/run-targets.sh"]
