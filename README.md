# SPEED32 Android Companion App

Native Android companion application (Kotlin + ViewBinding) for the **SPEED32 ESP32** smart motorcycle dashboard and ECU diagnostic logger. Connects over low-noise Bluetooth Low Energy (BLE GATT) to stream live 10 Hz ECU/GPS telemetry, send diagnostic commands, and record CSV trip logs directly on the phone.

## Key Features

- **Real-Time 10 Hz Telemetry Viewer:** Displays live RPM, GPS/ECU speed, TPS (%), engine temperature, battery voltage, MAP, IAT, injector pulse, and ignition timing streamed from `SPEED32-ECU`.
- **ECU Diagnostic Commands:** Trigger `SCAN_DTC`, `CLEAR_DTC`, `RESCAN_ECU`, `CLEAR_BUFFER`, and `GET_STATUS` over BLE GATT directly from the app.
- **Synchronized CSV Trip Recorder:** Exports 13-column CSV logs matching the onboard microSD logger schema to `Downloads/SPEED32/speed32_<profile>_YYYYMMDD_HHMMSS.csv`.
- **In-App Log Management:** Browse and inspect recorded CSV sessions directly from the companion interface.

## BLE GATT Contract

Compatible 1:1 with `speed32-ecu-dashboard/src/ble_bridge.h`:

| Attribute | UUID / Value | Properties |
| :--- | :--- | :--- |
| **Device Name** | `SPEED32-ECU` (Target MTU: 247 bytes) | BLE Peripheral |
| **Service UUID** | `4f9a0001-8c3b-4e1d-9b2a-7e6f5c4d3a00` | Custom GATT Service |
| **CHAR_TELEMETRY** | `4f9a0002-8c3b-4e1d-9b2a-7e6f5c4d3a00` | `READ`, `NOTIFY` (10 Hz) |
| **CHAR_COMMAND** | `4f9a0003-8c3b-4e1d-9b2a-7e6f5c4d3a00` | `WRITE`, `WRITE_NR` |
| **CHAR_DIAG_RESP** | `4f9a0004-8c3b-4e1d-9b2a-7e6f5c4d3a00` | `READ`, `NOTIFY` |

### CSV Log Schema (13 Columns)

```text
timestamp_ms,rpm,tps_percent,map_kpa,iat_c,batt_v,gps_speed_kmh,gps_lat,gps_lon,gps_sats,gps_valid,ecu_vss_kmh,ecu_temp_c
```

## Tech Stack

- **Language:** Kotlin
- **Android SDK:** `minSdk 26` (Android 8.0), `targetSdk 35`
- **UI:** Android ViewBinding
- **Connectivity:** Android BLE GATT API
- **Build & CI:** Gradle Kotlin DSL (`.kts`) + GitHub Actions workflow (`.github/workflows/build-android-apk.yml`)

## Build Instructions

### Option 1: GitHub Actions (No Local Android Studio Required)
1. Open the **Actions** tab on GitHub and select **Build SPEED32 Android Debug APK**.
2. Trigger the workflow and download the `speed32-android-debug-apk` artifact containing `app-debug.apk`.

### Option 2: Android Studio / Gradle CLI
```bash
gradle assembleDebug --no-daemon
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`.
