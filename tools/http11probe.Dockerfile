# Http11Probe (https://github.com/http-arena/Http11Probe), an HTTP/1.1 conformance probe, built from a pinned commit on
# a pinned base image. Only the CLI project is built. tools/install-http11probe.sh builds this image.
FROM mcr.microsoft.com/dotnet/sdk:10.0@sha256:8e275ae10c1e25bad09a33afd15ae38a96fb8c7b7183b3a158a35d58e4dd46da

ARG PROBE_COMMIT=d91311da62c48bf8985818545abc29069a882eb4
ARG PROBE_SHA256=510adb8160bb9f01cd29b035762c3c4831a251dfea28bed8de1bcdea60909440

ENV DOTNET_CLI_TELEMETRY_OPTOUT=1 \
    DOTNET_NOLOGO=1

RUN curl -fsSL "https://github.com/http-arena/Http11Probe/archive/${PROBE_COMMIT}.tar.gz" -o /tmp/probe.tar.gz \
    && echo "${PROBE_SHA256}  /tmp/probe.tar.gz" | sha256sum -c - \
    && mkdir /probe-src \
    && tar -xzf /tmp/probe.tar.gz -C /probe-src --strip-components=1 \
    && dotnet publish /probe-src/src/Http11Probe.Cli -c Release -o /probe \
    && rm -rf /tmp/probe.tar.gz /probe-src /root/.nuget

ENTRYPOINT ["dotnet", "/probe/Http11Probe.Cli.dll"]
