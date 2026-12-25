# Zephyr VoiceChat Client

An open-source Android voice chat client built with **Kotlin** and **Jetpack Compose**, powered by the Zephyrbridge Gateway.

## Features

- 🎙️ Microphone input selection
- 🔊 Audio output selection
- 🔉 Speaker testing
- 💬 WebSocket-based voice communication
- 🪟 Floating voice chat overlay
- ⚙️ Foreground voice chat service
- 🔄 Session management and reconnection support
- 🎨 Modern interface built with Jetpack Compose and Material 3

## Screenshots

<table>
  <tr>
    <td align="center"><b>Home</b></td>
    <td align="center"><b>Pair</b></td>
    <td align="center"><b>Voice</b></td>
    <td align="center"><b>Settings</b></td>
  </tr>
  <tr>
    <td><img src="https://github.com/user-attachments/assets/ee008828-2cc0-47e7-a234-de9e77f3bc1c" width="180" /></td>
    <td><img src="https://github.com/user-attachments/assets/cac2eda5-40f8-4034-96a4-0ea96ec262af" width="180" /></td>
    <td><img src="https://github.com/user-attachments/assets/615b1c0f-ae08-4c59-9f44-6574de9760bd" width="180" /></td>
    <td><img src="https://github.com/user-attachments/assets/261a98e9-f86c-40b6-a5de-1425d5f47b67" width="180" /></td>
  </tr>
</table>


## Requirements

- Android 8.0 (API 26) or newer
- Internet connection
- Microphone permission

## Technology Stack

| Technology | Usage |
|---|---|
| Kotlin | Main programming language |
| Jetpack Compose | User interface |
| Material 3 | UI components |
| OkHttp | WebSocket communication |
| Kotlin Coroutines | Asynchronous operations |
| Android AudioRecord | Audio input |
| Android AudioTrack | Audio output |
| Gradle | Build system |

## Gateway

Zephyr VoiceChat Client connects to the Zephyrbridge Gateway:

```text
wss://voice.zephyrnet.my.id/voice
```

**Note:** This repository contains the Android client application, not the gateway backend.

## Installation

1. Open the [Releases](https://github.com/XeonXID/Zephyr-VoiceChat-Client/releases) page.
2. Download the latest APK.
3. Install the APK on your Android device.
4. Grant the required microphone and overlay permissions.
5. Launch Zephyr VoiceChat Client.

## Build From Source

Clone the repository:

```bash
git clone https://github.com/XeonXID/Zephyr-VoiceChat-Client.git
cd Zephyr-VoiceChat-Client
```

Build the debug APK:

```powershell
.\gradlew.bat assembleDebug
```

Build the release APK:

```powershell
.\gradlew.bat assembleRelease
```

APK output:

```text
app/build/outputs/apk/
```

## Security Scan

The published APK was scanned with VirusTotal.

**Detection result: 0/67**

[View VirusTotal Report](https://www.virustotal.com/gui/file/a1703ab7f777574b72f392fd240106c379c07a70555b0fdc76be44cbd061f45a)

A clean scan result does not guarantee that software is completely free of security risks.

## License

Copyright 2026 Zephyrbridge.

This project is licensed under the **Apache License 2.0**.

See the [LICENSE](LICENSE) file for details.

---

Made with ❤️ by Zephyrbridge.
