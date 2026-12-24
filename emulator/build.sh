#!/bin/bash -e
# build.sh: the check as Plasma's mpv module's own test app, in the checkout in ./plasma.
cd plasma
mkdir -p player/mpv/src/androidTest/kotlin
cp ../emulator/Check.kt player/mpv/src/androidTest/kotlin/
cp ../emulator/AndroidManifest.xml player/mpv/src/androidTest/
cat >> player/mpv/build.gradle.kts <<'EOT'

android { defaultConfig { testInstrumentationRunner = "ca.gureet.plasma.player.mpv.Check" } }

dependencies { androidTestImplementation(libs.okhttp) }
EOT
grep -n '^libmpv' gradle/libs.versions.toml
./gradlew -Dorg.gradle.internal.repository.max.tentatives=6 -Dorg.gradle.internal.repository.initial.backoff=2000 :player:mpv:assembleDebugAndroidTest --console=plain -q
ls -la player/mpv/build/outputs/apk/androidTest/debug/
