# sgdg_body_link

A small Flutter plugin with two jobs:

- **Health store (read only)** — hiking/walking workouts, heart rate, distance, energy and (when the
  person allows it) the route, from Health Connect on Android and Apple Health on iOS.
- **Live heart rate** — any watch, band or strap that broadcasts the standard Bluetooth heart rate
  service (`0x180D`).

It can also tell the name of the watch paired with the phone (Android, with the Bluetooth permission).

On Android it can read GPX/TCX files from one folder the person picks (Samsung Health saves its routes to a folder
instead of sharing them through Health Connect).

It never writes health data, never sends anything over the network, and holds no keys.

## App setup

Android: the app needs `minSdk 24+`. Health Connect itself needs Android 8+; below that
`BodyLink.status()` returns `none`. Add to the app manifest:

```xml
<meta-data android:name="app.ollago.body_link.PRIVACY_URL" android:value="https://…" />
```

iOS: turn on the HealthKit capability and add `NSHealthShareUsageDescription`,
`NSBluetoothAlwaysUsageDescription` and the `bluetooth-central` background mode.
