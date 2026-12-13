# syntax=docker/dockerfile:1

FROM node:22-slim AS node-base

FROM eclipse-temurin:17-jdk-noble

ARG ANDROID_CMDLINE_TOOLS_REV=15859902
ARG ANDROID_COMPILE_SDK=37
ARG ANDROID_BUILD_TOOLS=37.0.0
ARG ANDROID_NDK_VERSION=28.2.13676358
ARG ANDROID_CMAKE_VERSION=3.22.1

ENV DEBIAN_FRONTEND=noninteractive \
    ANDROID_HOME=/opt/android-sdk \
    ANDROID_SDK_ROOT=/opt/android-sdk \
    GRADLE_USER_HOME=/cache/gradle \
    npm_config_cache=/cache/npm

ENV PATH="${ANDROID_HOME}/cmdline-tools/latest/bin:${ANDROID_HOME}/platform-tools:${PATH}"

RUN apt-get update && apt-get install -y --no-install-recommends \
      bash \
      ca-certificates \
      curl \
      file \
      g++ \
      git \
      make \
      python3 \
      tzdata \
      unzip \
      xz-utils \
    && rm -rf /var/lib/apt/lists/* \
    && git config --system --add safe.directory '*'

COPY --from=node-base /usr/local/bin/node /usr/local/bin/node
COPY --from=node-base /usr/local/lib/node_modules /usr/local/lib/node_modules
RUN ln -sf /usr/local/lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm \
    && ln -sf /usr/local/lib/node_modules/npm/bin/npx-cli.js /usr/local/bin/npx \
    && node --version \
    && npm --version

RUN mkdir -p "${ANDROID_HOME}/cmdline-tools" \
    && curl -fsSL "https://dl.google.com/android/repository/commandlinetools-linux-${ANDROID_CMDLINE_TOOLS_REV}_latest.zip" -o /tmp/cmdline-tools.zip \
    && unzip -q /tmp/cmdline-tools.zip -d /tmp/cmdline-tools \
    && mv /tmp/cmdline-tools/cmdline-tools "${ANDROID_HOME}/cmdline-tools/latest" \
    && rm -rf /tmp/cmdline-tools /tmp/cmdline-tools.zip \
    && (yes | sdkmanager --licenses >/dev/null || true) \
    && if sdkmanager --list 2>/dev/null | grep -qE "^[[:space:]]*platforms;android-${ANDROID_COMPILE_SDK}[[:space:]]"; then \
         PLATFORM_PKG="platforms;android-${ANDROID_COMPILE_SDK}"; \
       else \
         PLATFORM_PKG="platforms;android-${ANDROID_COMPILE_SDK}.0"; \
       fi \
    && sdkmanager --install \
      "platform-tools" \
      "${PLATFORM_PKG}" \
      "build-tools;${ANDROID_BUILD_TOOLS}" \
      "ndk;${ANDROID_NDK_VERSION}" \
      "cmake;${ANDROID_CMAKE_VERSION}" \
    && chmod -R a+rwX "${ANDROID_HOME}"

COPY entrypoint.sh /usr/local/bin/docker-build-entrypoint.sh
RUN sed -i 's/\r$//' /usr/local/bin/docker-build-entrypoint.sh \
    && chmod +x /usr/local/bin/docker-build-entrypoint.sh

WORKDIR /workspace

ENTRYPOINT ["/usr/local/bin/docker-build-entrypoint.sh"]
CMD ["bash", "-lc", "npm run apk"]
