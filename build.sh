#!/bin/bash
# Builds build/ATV_Sender.apk without the Android SDK (framework jar + dx + apksig from Maven Central).
set -e
cd "$(dirname "$0")"
SDK=${SDK:-sdk}
[ -f "$SDK/android-all.jar" ] || { echo "Fehlende Build-Jars – zuerst tools/fetch-sdk.sh ausführen"; exit 1; }
rm -rf build/classes build/dex build/stage && mkdir -p build/classes build/dex build/stage build/tools
javac -nowarn --release 8 -encoding UTF-8 -cp "$SDK/android-all.jar" -d build/classes $(find src -name '*.java')
java -cp "$SDK/dx.jar" com.android.dx.command.Main --dex --min-sdk-version=26 --output=build/dex/classes.dex build/classes
python3 tools/axml.py AndroidManifest.xml build/stage/AndroidManifest.xml
cp build/dex/classes.dex build/stage/
(cd build/stage && rm -f ../unsigned.apk && zip -q -X -0 ../unsigned.apk AndroidManifest.xml classes.dex)
[ -f keystore.p12 ] || keytool -genkeypair -keystore keystore.p12 -storetype PKCS12 -storepass android -keypass android -alias key -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=ATV Sender" >/dev/null 2>&1
[ -f build/tools/Sign.class ] || javac -cp "$SDK/apksig.jar" -d build/tools tools/Sign.java
java --add-exports java.base/sun.security.x509=ALL-UNNAMED --add-exports java.base/sun.security.pkcs=ALL-UNNAMED --add-exports java.base/sun.security.util=ALL-UNNAMED -cp "$SDK/apksig.jar:build/tools" Sign keystore.p12 build/unsigned.apk build/ATV_Sender.apk
echo "OK: build/ATV_Sender.apk ($(stat -c %s build/ATV_Sender.apk) bytes)"
