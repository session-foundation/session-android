# Build image for Anthropic's OSS Scanner (https://github.com/anthropics/oss-scanner).
#
# The scanner builds this with network access, then audits the finished image with none. Everything
# the build or the test suite needs has to be fetched here: the Android SDK and NDK, Gradle and its
# dependencies, and the native sources that CMake would otherwise download.
#
# Google publishes the SDK's Linux tools for x86-64 only, so this image builds on linux/amd64.

FROM debian:trixie@sha256:4c25275446ca371766b8b093c696782eabce06263fccacb8d5d813b3dc44b308

ENV DEBIAN_FRONTEND=noninteractive \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8

# libsession's bundled dependencies need ninja and binutils on the PATH, although the SDK's CMake and the
# NDK have their own.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        ca-certificates curl git unzip make m4 ninja-build binutils pkg-config python3 \
        openjdk-21-jdk-headless \
    && rm -rf /var/lib/apt/lists/*

# With the licences accepted, the Android Gradle plugin installs the exact platform, build tools,
# NDK and CMake versions that the build asks for, so they are not listed here.
ENV ANDROID_HOME=/opt/android-sdk
ARG CMDLINE_TOOLS=14742923
ARG CMDLINE_TOOLS_SHA256=04453066b540409d975c676d781da1477479dde3761310f1a7eb92a1dfb15af7
RUN curl --proto '=https' --tlsv1.2 -fsSL -o /tmp/tools.zip \
        "https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS}_latest.zip" \
    && echo "${CMDLINE_TOOLS_SHA256}  /tmp/tools.zip" | sha256sum -c - \
    && mkdir -p "$ANDROID_HOME/cmdline-tools" \
    && unzip -q /tmp/tools.zip -d "$ANDROID_HOME/cmdline-tools" \
    && mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest" \
    && rm /tmp/tools.zip \
    && yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --licenses >/dev/null

COPY . /src
WORKDIR /src

# libsession, and the Kotlin and JNI wrapper around it, normally arrive as a prebuilt AAR. They are
# built from source here so that the scan covers them, at the version the app pins. A pin that is not
# a release tag is `git describe` output, which ends in the commit's abbreviated hash.
RUN version="$(sed -n 's/^libsessionUtilAndroidVersion *= *"\(.*\)"/\1/p' gradle/libs.versions.toml)" \
    && git clone --quiet https://github.com/session-foundation/libsession-util-android.git \
        /opt/libsession-util-android \
    && cd /opt/libsession-util-android \
    && git -c advice.detachedHead=false checkout "${version##*-g}" \
    && git submodule update --init --recursive --depth 1 --jobs 8

# The wrapper's CMake project clones a few libraries, and does so again whenever it is reconfigured. Git
# is pointed at local mirrors of them, so that also works during the audit.
RUN sed -n 's/^ *GIT_REPOSITORY *//p' /opt/libsession-util-android/library/src/main/cpp/CMakeLists.txt \
        | while read -r url; do \
            mirror="/opt/native-sources/${url#https://}" \
            && git clone --quiet --mirror "$url" "$mirror" \
            && git config --global "url.$mirror.insteadOf" "$url" \
            || exit 1; \
        done

# These apply to every later Gradle run too, including the audit's. One ABI is enough to compile all
# of the native code, and x86_64 matches the audit machine.
RUN mkdir -p /root/.gradle \
    && printf '%s\n' \
        'systemProp.session.libsession_util.project.path=/opt/libsession-util-android' \
        'android.injected.build.abi=x86_64' \
        >/root/.gradle/gradle.properties

# libsession's build downloads a few source tarballs, and the Android Gradle plugin deletes them
# whenever it starts a native build directory afresh. They are kept in /opt/session-deps-sources, and
# CMake puts them back each time it configures, so that a rebuild during the audit needs no network.
RUN mkdir -p /opt/session-deps-sources /root/.gradle/init.d \
    && printf '%s\n' \
        'file(GLOB tarballs /opt/session-deps-sources/*)' \
        'if(tarballs)' \
        '    file(COPY ${tarballs} DESTINATION "${CMAKE_BINARY_DIR}/static-deps-sources/src")' \
        'endif()' \
        >/opt/session-deps-sources.cmake \
    && printf '%s\n' \
        'allprojects {' \
        '    pluginManager.withPlugin("com.android.library") {' \
        '        if (projectDir.path == "/opt/libsession-util-android/library") {' \
        '            android.defaultConfig.externalNativeBuild.cmake.arguments(' \
        '                "-DCMAKE_PROJECT_session_util_INCLUDE=/opt/session-deps-sources.cmake")' \
        '        }' \
        '    }' \
        '}' \
        >/root/.gradle/init.d/session-deps-sources.gradle

RUN ./gradlew --no-daemon --console=plain :app:assemblePlayDebug \
    && cp /opt/libsession-util-android/library/.cxx/Debug/*/x86_64/static-deps-sources/src/*.tar.* \
        /opt/session-deps-sources/

# The whole unit test suite, because Robolectric downloads an Android framework jar for each API
# level a test asks for the first time that test runs. A failing test should reach the maintainers as
# a report, not as a build failure that stops the scan.
RUN ./gradlew --no-daemon --console=plain --continue :app:testPlayDebugUnitTest \
    || echo "WARNING: the unit tests reported failures"

# The audit has no network. Gradle would otherwise stall on repository lookups before failing.
RUN echo 'gradle.startParameter.offline = true' >/root/.gradle/init.d/offline.gradle
