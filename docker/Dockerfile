FROM debian:bookworm-slim

ARG API_LEVEL=33
ARG CMDLINE_TOOLS=11076708
ENV ANDROID_HOME=/opt/android-sdk \
    JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 \
    HOME=/home/tv
ENV PATH="${ANDROID_HOME}/cmdline-tools/latest/bin:${ANDROID_HOME}/platform-tools:${ANDROID_HOME}/emulator:${PATH}"

RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates curl jq unzip socat openjdk-17-jre-headless \
    libasound2 libdbus-1-3 libgl1 libglu1-mesa libnss3 libpulse0 \
    libx11-6 libxcomposite1 libxcursor1 libxdamage1 libxi6 libxrandr2 \
    libxkbcommon0 libxkbcommon-x11-0 libxtst6 libvulkan1 \
    && rm -rf /var/lib/apt/lists/* && useradd -m tv

RUN mkdir -p "$ANDROID_HOME/cmdline-tools" && \
    curl -fsSL "https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS}_latest.zip" -o /tmp/tools.zip && \
    unzip -q /tmp/tools.zip -d /tmp && rm /tmp/tools.zip && \
    mv /tmp/cmdline-tools "$ANDROID_HOME/cmdline-tools/latest"

# Google TV ABIs vary by SDK level. Prefer x86_64 when both are available.
RUN set -eu; \
    yes | sdkmanager --licenses >/dev/null; \
    sdkmanager --list > /tmp/packages; \
    prefix="system-images;android-${API_LEVEL};google-tv"; \
    for abi in x86_64 x86; do \
        if grep -Fq "$prefix;$abi " /tmp/packages; then break; fi; \
    done; \
    echo "$prefix;$abi" > "$ANDROID_HOME/tv-package"; \
    sdkmanager platform-tools emulator "$prefix;$abi"; \
    rm -rf /tmp/packages "$HOME/.android"

COPY --chmod=755 entrypoint.sh /usr/local/bin/
USER tv
WORKDIR /home/tv
RUN mkdir cache && echo no | avdmanager create avd -n tvbridge -k "$(cat "$ANDROID_HOME/tv-package")" -d tv_1080p
EXPOSE 15555
ENTRYPOINT ["/usr/local/bin/entrypoint.sh"]
