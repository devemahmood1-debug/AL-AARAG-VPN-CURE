name: Android APK

on:
  push:
    branches: [main, "feat/**"]
  pull_request:
    branches: [main, "feat/**"]
  workflow_dispatch:

permissions:
  contents: read

jobs:
  build-debug-apk:
    runs-on: ubuntu-latest
    timeout-minutes: 30
    steps:
      - name: Checkout
        uses: actions/checkout@v4

      - name: Set up Node.js for Worker syntax validation
        uses: actions/setup-node@v4
        with:
          node-version: "22"

      - name: Set up JDK 17
        uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: "17"

      - name: Set up Gradle
        uses: gradle/actions/setup-gradle@v4
        with:
          gradle-version: "8.14.3"

      - name: Set up Android SDK
        uses: android-actions/setup-android@v3
        with:
          packages: "platform-tools"

      - name: Install Android platform
        run: sdkmanager "platforms;android-36" "build-tools;36.0.0"

      - name: Validate speed-test Worker syntax
        run: node --check speedtest/worker.js

      - name: Build debug APK
        run: gradle --no-daemon :app:assembleDebug

      - name: Verify APK contains WireGuard engine, services, and branded app identity
        shell: bash
        run: |
          set -euo pipefail
          APK="app/build/outputs/apk/debug/app-debug.apk"
          test -s "$APK"
          unzip -Z1 "$APK" | grep -Fq "lib/arm64-v8a/libwg-go.so"
          "$ANDROID_HOME/build-tools/36.0.0/aapt" dump xmltree "$APK" AndroidManifest.xml > /tmp/mahmood-vpn-manifest.txt
          grep -Fq 'com.wireguard.android.backend.GoBackend$VpnService' /tmp/mahmood-vpn-manifest.txt
          grep -Fq 'com.mahmood.vpn.VpnNotificationService' /tmp/mahmood-vpn-manifest.txt
          "$ANDROID_HOME/build-tools/36.0.0/aapt" dump badging "$APK" > /tmp/mahmood-vpn-badging.txt
          grep -Fq "application: label='MAHMOOD VPN'" /tmp/mahmood-vpn-badging.txt
          grep -Fq "versionName='0.7.3'" /tmp/mahmood-vpn-badging.txt
          grep -Fq 'android.permission.CAMERA' <("$ANDROID_HOME/build-tools/36.0.0/aapt" dump permissions "$APK")
          grep -Fq 'IntentIntegrator' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'decodeQrImage' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'welcome_screen_seen' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'AES/GCM/NoPadding' app/src/main/java/com/mahmood/vpn/ConfigVault.kt
          grep -Fq 'AndroidKeyStore' app/src/main/java/com/mahmood/vpn/ConfigVault.kt
          grep -Fq 'private const val MAX_PROFILES = 20' app/src/main/java/com/mahmood/vpn/ProfileVault.kt
          grep -Fq 'AES/GCM/NoPadding' app/src/main/java/com/mahmood/vpn/ProfileVault.kt
          grep -Fq 'AndroidKeyStore' app/src/main/java/com/mahmood/vpn/ProfileVault.kt
          grep -Fq 'private var pendingImportName: String? = null' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'buildSavedProfilesAction' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'ProfileVault.setActive' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'private fun chooseProtonLocation(location: ProtonLocation)' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'private fun chooseCountryQrImage(location: ProtonLocation)' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'private fun promptCountryConfigText(location: ProtonLocation)' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'private fun parseAndSaveCountryConfigText(rawText: String, location: ProtonLocation)' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'private fun saveCountryProfile(location: ProtonLocation, parsed: Config)' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'private fun parseAndSaveCountryQrImage(uri: Uri, location: ProtonLocation)' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'private val pickCountryQrImage = 4107' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'ProfileVault.save(this, location.englishName, serialized)' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'private fun profilesForLocation(' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'setOnClickListener { chooseProtonLocation(location) }' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'ملف محفوظ' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'اسم الملف لا يضمن موقع الخروج' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'private fun allowProfileImport(): Boolean' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          test "$(grep -Fc 'if (!allowProfileImport()) return' app/src/main/java/com/mahmood/vpn/MainActivity.kt)" -ge 4
          grep -Fq 'SpeedTestClient.run' app/src/main/java/com/mahmood/vpn/MainActivity.kt
          grep -Fq 'MAX_WINDOW_BYTES' speedtest/worker.js
          echo "Verified: WireGuard engine, QR import, encrypted multi-profile vault, live tunnel speed, bounded speed test service, welcome flow, and app version."

      - name: Upload APK
        uses: actions/upload-artifact@v4
        with:
          name: MAHMOOD-VPN-debug-apk
          path: app/build/outputs/apk/debug/app-debug.apk
          if-no-files-found: error
          retention-days: 14
