FROM node:22-bookworm-slim
ENV DEBIAN_FRONTEND=noninteractive
RUN apt-get update && apt-get install -y --no-install-recommends \
      openjdk-17-jre-headless unzip zip curl ca-certificates apksigner zipalign \
    && rm -rf /var/lib/apt/lists/*
# JADX (Java decompiler)
ARG JADX_VERSION=1.5.1
RUN curl -fsSL -o /tmp/jadx.zip https://github.com/skylot/jadx/releases/download/v${JADX_VERSION}/jadx-${JADX_VERSION}.zip \
    && unzip -q /tmp/jadx.zip -d /opt/jadx && rm /tmp/jadx.zip && ln -s /opt/jadx/bin/jadx /usr/local/bin/jadx
WORKDIR /app
COPY package.json ./
COPY src ./src
COPY web ./web
ENV HOST=0.0.0.0 TRUST_PROXY=true JANM_DATA=/tmp/janm JAVA_OPTS="-Xmx256m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m"
CMD ["node", "src/server.js"]
