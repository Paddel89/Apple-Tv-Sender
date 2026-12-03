#!/bin/bash
# Downloads the three jars build.sh needs (no Android SDK required) from Maven Central into ./sdk.
set -e
cd "$(dirname "$0")/.."
mkdir -p sdk
M=https://repo1.maven.org/maven2
get() { [ -s "sdk/$2" ] || { echo "Lade $2 …"; curl -fL --retry 3 -o "sdk/$2" "$M/$1"; }; }
get org/robolectric/android-all/14-robolectric-10818077/android-all-14-robolectric-10818077.jar android-all.jar
get com/jakewharton/android/repackaged/dalvik-dx/16.0.1/dalvik-dx-16.0.1.jar dx.jar
get com/android/tools/build/apksig/2.3.0/apksig-2.3.0.jar apksig.jar
echo "OK: sdk/ ist bereit – jetzt ./build.sh"
