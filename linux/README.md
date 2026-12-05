# Tether Linux Client

A Linux desktop client for an Android phone running Tether. The Android phone remains the SIM phone and continues to place/receive carrier calls and SMS. This client presents the calls and messages on Linux and sends answer, dial, reply and SMS-send commands back to the phone.

## Requirements

- Linux with BlueZ and a Bluetooth LE adapter
- Java 17
- Bluetooth enabled, with the Android phone nearby
- The Android phone's Tether app configured as its default phone app
- Pairing code shown by Tether on the Android phone

The client uses the protocol library in `android/core`; it does not reimplement the handshake or sealed-record format. Bluetooth access is through BlueZ's system D-Bus API. No Bluetooth bond is required by the Tether protocol.

## Build

From the repository root:

```sh
./android/gradlew -p linux :client:test
./android/gradlew -p linux :client:run
```

This is an early Linux client work branch. The supported first milestone is incoming/outgoing call control, two-way call audio, SMS inbox, SMS reply and new SMS. Wi-Fi transport, packaging, desktop autostart and full feature parity are separate follow-up work.
