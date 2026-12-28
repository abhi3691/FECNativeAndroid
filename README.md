# FEC Native Android Card Manager

Native Android app built with Kotlin, Jetpack Compose, Room (SQLite), and Bluetooth Classic SPP for HC-05.

## Features
- Connect to a paired HC-05 using the standard SPP UUID.
- Receive `TAP,<requestId>,<UID>` lines and reply with `APPROVED,<requestId>,<balance>` or `DECLINED,<requestId>,<reason>`.
- Local Room database for up to 20 cards, balances, settings, and transaction history.
- Add cards manually or arm "Register next tap".
- Recharge, activate/deactivate, delete cards, and configure game cost.
- Game debits and transaction insertion run in a Room transaction.

## Requirements
- Android Studio Ladybug or newer.
- JDK 17.
- Android phone with Bluetooth Classic support.
- HC-05 paired in Android Bluetooth settings before connecting.
- Arduino HC-05 UART set to 9600 baud.

## Build an APK
1. Extract the ZIP.
2. Open the `FECNativeAndroid` folder in Android Studio.
3. Let Gradle sync complete (internet is required for the first dependency download).
4. Connect an Android phone or select an emulator.
5. For a debug APK: **Build > Build Bundle(s) / APK(s) > Build APK(s)**.
6. APK output: `app/build/outputs/apk/debug/app-debug.apk`.
7. Install on the phone, allow the Nearby devices/Bluetooth permission, pair HC-05 in Android Settings, then open the app and tap **Find paired HC-05**.
8. Select the HC-05 device to connect.

Command-line build from project root:
```bash
./gradlew assembleDebug
```
If the project does not contain a Gradle wrapper, use Android Studio's bundled Gradle sync/build, or generate a wrapper with `gradle wrapper`.

## Hardware / protocol
- HC-05 TXD -> Arduino D2 (SoftwareSerial RX)
- HC-05 RXD <- Arduino D3 (SoftwareSerial TX) through a voltage divider
- HC-05 GND -> Arduino GND
- Typical HC-05 breakout VCC -> 5V; verify your board.
- RC522 wiring and Arduino firmware remain unchanged.
- Arduino should send one newline-terminated line per tap:
  `TAP,72070-2,8E097900`
- App sends one newline-terminated response:
  `APPROVED,72070-2,90`
  or `DECLINED,72070-2,LOW_BALANCE`

## Important integration note
The app expects the Arduino firmware to accept `DECLINED,<requestId>,REGISTERED` as a registration acknowledgement only if it can handle that response without treating it as a game rejection. If your current firmware only accepts APPROVED/DECLINED for a pending game request, registration mode should be used only with a firmware that safely handles this acknowledgement. For ordinary game taps, the app replies with the existing APPROVED/DECLINED protocol.

The app is a local single-phone system. Balances are stored on that phone only. Uninstalling/clearing app data removes the local database unless separately backed up. For a live-money deployment, add authenticated admin access, database backup, audit controls, and idempotent request handling before production use.
