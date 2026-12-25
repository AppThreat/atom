# edga, for the opt-in EDG C/C++ frontend (`--c-frontend edg`): the static binary from the edga
# release, checked against the release's SHA-256 file
FROM alpine:3.22 AS edga
ARG TARGETARCH
ARG EDGA_VERSION=0.4.0
RUN apk add --no-cache curl \
    && mkdir /edga && cd /edga \
    && base="https://github.com/AppThreat/edga/releases/download/v${EDGA_VERSION}" \
    && curl -fsSL --retry 3 -o "edga-linux-${TARGETARCH}" "${base}/edga-linux-${TARGETARCH}" \
    && curl -fsSL --retry 3 -o "edga-linux-${TARGETARCH}.sha256" "${base}/edga-linux-${TARGETARCH}.sha256" \
    && sha256sum -c "edga-linux-${TARGETARCH}.sha256" \
    && mv "edga-linux-${TARGETARCH}" edga && chmod 0755 edga

FROM ghcr.io/appthreat/base-al10:main

LABEL maintainer="appthreat" \
      org.opencontainers.image.authors="Team AppThreat <cloud@appthreat.com>" \
      org.opencontainers.image.source="https://github.com/appthreat/atom" \
      org.opencontainers.image.url="https://github.com/appthreat/atom" \
      org.opencontainers.image.version="4.0.14" \
      org.opencontainers.image.vendor="appthreat" \
      org.opencontainers.image.licenses="MIT" \
      org.opencontainers.image.title="atom" \
      org.opencontainers.image.description="Container image for AppThreat atom" \
      org.opencontainers.docker.cmd="docker run --rm -v /tmp:/tmp -v $HOME:$HOME -v $(pwd):/app:rw -it ghcr.io/appthreat/atom atom -o /app/app.atom -l java /app"

ARG JAVA_VERSION=26.0.1-tem
ARG MAVEN_VERSION=3.9.16
ARG SCALA_VERSION=3.9.0
ARG SBT_VERSION=1.12.12
ARG RUBY_VERSION=4.0.10

ENV MAVEN_VERSION=$MAVEN_VERSION \
    MAVEN_HOME="/opt/maven/${MAVEN_VERSION}" \
    SCALA_VERSION=$SCALA_VERSION \
    SBT_VERSION=$SBT_VERSION \
    SCALA_HOME="/opt/scala/${SCALA_VERSION}" \
    SBT_HOME="/opt/sbt/${SBT_VERSION}" \
    ANDROID_HOME=/opt/android-sdk-linux \
    JAVA_VERSION=$JAVA_VERSION \
    JAVA_HOME="/opt/java/${JAVA_VERSION}" \
    JAVA_TOOL_OPTIONS="-Dfile.encoding=UTF-8 -XX:MinRAMPercentage=30 -XX:MaxRAMPercentage=90" \
    PHP_PARSER_BIN=/opt/vendor/bin/php-parse \
    PYTHONUNBUFFERED=1 \
    PYTHONIOENCODING="utf-8" \
    CDXGEN_NO_BANNER=true \
    COMPOSER_ALLOW_SUPERUSER=1 \
    RUBY_VERSION=$RUBY_VERSION

ENV PATH=/opt/bin:/opt/vendor/bin:${PATH}:${JAVA_HOME}/bin:${MAVEN_HOME}/bin:${SCALA_HOME}/bin:${SBT_HOME}/bin:/usr/local/bin/:/root/.local/bin:${ANDROID_HOME}/cmdline-tools/latest/bin:${ANDROID_HOME}/tools:${ANDROID_HOME}/tools/bin:${ANDROID_HOME}/platform-tools:/root/.rbenv/bin:/root/.rbenv/versions/4.0.10/bin:

WORKDIR /opt

RUN set -e; \
    ARCH_NAME="$(rpm --eval '%{_arch}')"; \
    url=; \
    case "${ARCH_NAME##*-}" in \
        'x86_64') \
            OS_ARCH_SUFFIX=''; \
            ;; \
        'aarch64') \
            OS_ARCH_SUFFIX='-aarch64'; \
            ;; \
        *) echo >&2 "error: unsupported architecture: '$ARCH_NAME'"; exit 1 ;; \
    esac; \
    microdnf install -y gcc gcc-c++ git-core php php-cli php-curl php-zip php-bcmath php-json php-pear php-mbstring php-devel make \
        python3 python3-devel python3-pip \
        wget bash glibc-common glibc-all-langpacks \
        openssl-devel libffi-devel readline-devel libyaml zlib-devel ncurses ncurses-devel \
        pcre2 findutils which tar gzip zip unzip sudo nodejs rust \
    && microdnf install -y epel-release \
    && microdnf install --enablerepo=crb -y libyaml-devel \
    && curl -s "https://get.sdkman.io" | bash \
    && source "/root/.sdkman/bin/sdkman-init.sh" \
    && echo -e "sdkman_auto_answer=true\nsdkman_selfupdate_feature=false\nsdkman_auto_env=true\nsdkman_curl_connect_timeout=20\nsdkman_curl_max_time=0" >> /root/.sdkman/etc/config \
    && sdk install java $JAVA_VERSION \
    && sdk install maven $MAVEN_VERSION \
    && sdk install scala $SCALA_VERSION \
    && sdk install sbt $SBT_VERSION \
    && mv /root/.sdkman/candidates/* /opt/ \
    && rm -rf /root/.sdkman \
    && java --version \
    && scalac --version \
    && sbt --version \
    && git clone https://github.com/rbenv/rbenv.git --depth=1 ~/.rbenv \
    && echo 'export PATH="/root/.rbenv/bin:$PATH"' >> ~/.bashrc \
    && echo 'eval "$(/root/.rbenv/bin/rbenv init - bash)"' >> ~/.bashrc \
    && source /root/.bashrc \
    && mkdir -p "$(rbenv root)/plugins" \
    && git clone https://github.com/rbenv/ruby-build.git --depth=1 "$(rbenv root)/plugins/ruby-build" \
    && rbenv install ${RUBY_VERSION} -- --disable-install-doc \
    && rbenv global ${RUBY_VERSION} \
    && ruby --version \
    && which ruby \
    && rm -rf /root/.rbenv/cache $RUBY_BUILD_BUILD_PATH \
    && python3 --version \
    && node --version \
    && python3 -m pip install --upgrade pip atom-tools \
    && atom-tools --version && atom-tools --help \
    && mkdir -p ${ANDROID_HOME}/cmdline-tools \
    && curl -L https://dl.google.com/android/repository/commandlinetools-linux-10406996_latest.zip -o ${ANDROID_HOME}/cmdline-tools/android_tools.zip \
    && unzip ${ANDROID_HOME}/cmdline-tools/android_tools.zip -d ${ANDROID_HOME}/cmdline-tools/ \
    && rm ${ANDROID_HOME}/cmdline-tools/android_tools.zip \
    && mv ${ANDROID_HOME}/cmdline-tools/cmdline-tools ${ANDROID_HOME}/cmdline-tools/latest \
    && yes | /opt/android-sdk-linux/cmdline-tools/latest/bin/sdkmanager --licenses --sdk_root=/opt/android-sdk-linux \
    && /opt/android-sdk-linux/cmdline-tools/latest/bin/sdkmanager 'platform-tools' --sdk_root=/opt/android-sdk-linux \
    && /opt/android-sdk-linux/cmdline-tools/latest/bin/sdkmanager 'platforms;android-34' --sdk_root=/opt/android-sdk-linux \
    && /opt/android-sdk-linux/cmdline-tools/latest/bin/sdkmanager 'build-tools;34.0.0' --sdk_root=/opt/android-sdk-linux \
    && npm install -g @cdxgen/cdxgen --omit=optional \
    && php -r "copy('https://getcomposer.org/installer', 'composer-setup.php');" && php composer-setup.php \
    && mv composer.phar /usr/local/bin/composer \
    && curl -LO https://raw.githubusercontent.com/AppThreat/chen/main/platform/frontends/php2atom/composer.lock \
    && curl -LO https://raw.githubusercontent.com/AppThreat/chen/main/platform/frontends/php2atom/composer.json \
    && composer update --no-progress --prefer-dist --ignore-platform-reqs \
    && rm composer.json composer.lock composer-setup.php \
    && npm install -g @appthreat/atom-parsetools@2.0.11 \
    && which astgen \
    && which phpastgen \
    && phpastgen --parser-info \
    && which rbastgen \
    && rbastgen --help \
    && microdnf clean all

# edga, pulled in the stage above
COPY --from=edga /edga/edga /usr/local/bin/edga
RUN edga --version

ENV LC_ALL=en_US.UTF-8 \
    LANG=en_US.UTF-8 \
    LANGUAGE=en_US.UTF-8
COPY ./target/atom.zip target/atom.zip
COPY ./wrapper wrapper
RUN cd /opt/wrapper/nodejs && bash build.sh && npm install -g ./packages/atom --omit=optional && npm install -g ./packages/atom-jar && cd /opt \
    && atom --version | tee /dev/stderr | grep -q '^parsa [0-9]' \
    && rm -rf target \
    && /usr/local/bin/atom --help

WORKDIR /app

CMD ["/usr/local/bin/atom"]
