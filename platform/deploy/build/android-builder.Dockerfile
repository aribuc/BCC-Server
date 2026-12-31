# Build environment for the BCC Android app: JDK 17, Android SDK 37 (build tools 36), Gradle 9.6 (for AGP 9.5)
# Tag in bcc-dev: bcc-android-builder:2 - raise the number there when this file changes (the image is built once per tag).
FROM eclipse-temurin:17-jdk

ENV ANDROID_HOME=/opt/android-sdk \
    GRADLE_VERSION=9.6.0
RUN apt-get update && apt-get install -y --no-install-recommends unzip curl && rm -rf /var/lib/apt/lists/*

RUN mkdir -p $ANDROID_HOME/cmdline-tools \
 && curl -fsSLo /tmp/cmdtools.zip https://dl.google.com/android/repository/commandlinetools-linux-16111833_latest.zip \
 && unzip -q /tmp/cmdtools.zip -d $ANDROID_HOME/cmdline-tools \
 && mv $ANDROID_HOME/cmdline-tools/cmdline-tools $ANDROID_HOME/cmdline-tools/latest \
 && rm /tmp/cmdtools.zip
RUN yes | $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager --licenses > /dev/null \
 && $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager --install "platforms;android-37.0" "build-tools;36.0.0" > /dev/null

RUN curl -fsSLo /tmp/gradle.zip https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip \
 && unzip -q /tmp/gradle.zip -d /opt && rm /tmp/gradle.zip
ENV PATH=/opt/gradle-${GRADLE_VERSION}/bin:$ANDROID_HOME/build-tools/36.0.0:$PATH

# world-writable so the build can run as the calling (non-root) user (and AGP may add a missing SDK part itself)
RUN chmod -R a+rwX $ANDROID_HOME
