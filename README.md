# OBD CarInfo

A car infotainment screen for Android phones, foldables and tablets: your car seen from above with
live engine data on the left, a map with turn-by-turn directions on the right (plus **Open in Waze**),
and what's playing in your music app along the bottom. Calls show as a bar on the dashboard.
Dark or white, switching to dark after sunset or when the headlights come on.

An Android app for phones, foldables and tablets that shows live engine data from a
generic ELM327 OBD-II dongle: RPM, boost, temperatures, speed, battery and 15 more values
you can choose, plus engine fault codes. Your car is shown driving along a virtual road,
with wheels that spin with its speed and P/D/R.

## Permissions it asks for

| Permission | Used for |
| --- | --- |
| Bluetooth | Connecting to the dongle |
| Location | Map, navigation, sunset time |
| Notification access | Showing and controlling what your music app plays |
| Phone, call log, contacts | Calls on the dashboard (answer, decline, caller name) |
| Do Not Disturb access | "Silence pop-ups while it's open" |
| Display over other apps | Bringing the dashboard back after a call |

Map data © OpenStreetMap contributors; map style © CARTO; routes from the OSRM demo server; search by Nominatim.
These are free services meant for light, personal use.

## Install on your phone

1. Open the [latest release](../../releases/latest) on your phone.
2. Tap **OBD-CarInfo.apk** to download it, then open the file.
3. If Android asks, allow installs from your browser or Files app, then tap **Install**.

New versions install over the old one and keep your settings.

## First use

1. Pair the dongle in Android's Bluetooth settings (the PIN is usually 1234 or 0000).
   Wi-Fi dongles: join the dongle's Wi-Fi network instead.
2. Open **OBD CarInfo**, allow Bluetooth access, tap the gear icon, pick your dongle and tap **Connect**.
3. With the ignition on, values appear within a few seconds. The car's make and year are read from the VIN.

Settings also has: which tiles to show and their order, bar or psi for boost, your own car photo
(a cut-out with a transparent background drives along the road), the car's name and logo,
and a **demo mode** that plays a simulated drive without a car.

## What comes from where

| Shown | Source |
| --- | --- |
| RPM, speed, temperatures, boost and the other tiles | Standard OBD-II (any car from about 2008; some values only if your car reports them) |
| Battery voltage | Measured by the dongle |
| Fault codes, check engine light, Clear codes | Standard OBD-II modes 03, 07, 04 and PID 01 |
| Make and year | The car's VIN |
| Gear | In order: the standard gear value (PID A4, newer cars only); Ford gearbox values (mode 22, TCM 7E1, DIDs 11B3/16B3, used only once they agree with the calculated gear); otherwise calculated from engine speed ÷ road speed. The app learns each car's ratios over the first few drives. |
| N / D / R | N when stopped; D or R from the phone's motion sensor as the car moves off. Keep the phone fixed in a mount. P is shown only if the car reports the parking brake (not found on any car yet). |
| Brake light glow | Estimated from how fast the speed drops |

Headlights, high beam, handbrake, brake pedal and gear lever position aren't part of standard OBD-II.
Use **Settings → Find car codes** to teach the app where your car keeps them:

1. **Teach** a function: the app asks you to switch it back and forth (handbrake off, on, off, on) and
   listens to the messages the car's modules broadcast to each other (ELM327 monitor mode, 256 IDs at a time).
   No scan needed; about a minute per function.
2. The app lists messages whose bits match every recording, best first. Test one live, then **Use this**.
3. If listening finds nothing (some cheap dongles drop messages on a busy bus), **Other method: ask the modules**
   scans each module's values with read-only mode 22 requests and teaches from those instead.

Modules or messages on Ford's second network (MS-CAN) need a dongle with an MS-CAN switch.

Trained codes then drive the dashboard: handbrake → P when stopped, gear lever → P/R/N/D,
lights → indicators, brake pedal → brake light glow.

## Building

Every push to `main` builds the APK with GitHub Actions (`.github/workflows/build-apk.yml`)
and publishes it as a new release. To build locally, open the folder in Android Studio.

The screen is `app/src/main/assets/app/index.html`, shown in a WebView. The OBD code is in
`app/src/main/java/com/obdcarinfo/app/obd/`.

`app/signing.keystore` is a signing key kept in the repo so every build installs as an update
over the previous one. That's fine for a personal app, but anyone with the repo can sign an
app with it, so make a private key before publishing the app anywhere.
