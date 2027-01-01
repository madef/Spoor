# Spoor

**Spoor** is an open source, non-profit GPS bike computer for Android phones (Fairphone, Pixel…). It is written in plain Kotlin, uses Bluetooth LE sensors directly and needs no Google services. The ride screen is orange on pure black, designed for OLED screens and long rides (80 km+, 5 h+, cold weather).

*Spoor* is Dutch for "track, trail" (pronounced "spore").

🇫🇷 [Lire en français](README.fr.md)

> **Early test version.** Spoor is being built and tested by one rider. It records rides, shows live data and talks to sensors, but most features have not yet been validated outdoors. Expect rough edges and settings that change between builds.

## What works today

| Feature | Status |
|---|---|
| Proximity sensor gestures (single pass, hand held), touch lock | Tested on a phone (rain mode from the menu: not tested yet) |
| Ride screen, GPS, GPX recording, configurable fields | Built, first outdoor test pending |
| Auto-pause, battery log, wind and temperature, estimated power, barometer | Built, not yet validated |
| Strava connection (bikes, weight, automatic upload above 10 m ridden, minimum distance and time adjustable) | Built, not yet validated |
| Komoot connection (list of planned tours, import as route) — unofficial API | Built, not yet validated |
| Garmin Varia radar | Built (V1 stream decoded after the open bike-radar-docs notes); not yet validated on the road |
| Varia tail light control | Only on models that expose it over Bluetooth (RearVue 820 per bike-radar-docs). The RTL515 does not (checked 2026-11-30: services 1800, 1801, 180a, 180f, 6a4e3200 only): its light is ANT+ only, so the light menu and settings stay hidden |
| Rides screen (list, totals, details, no map) | Built, not yet validated |
| Strava activities and Komoot recorded tours in the rides list, without duplicates | Built, not yet validated |
| Other sports (running, walking, hiking, swimming…) imported from Strava and Komoot, filter by sport, sport icon on each ride | Built, not tested on a phone |
| Read-only door for the Serge voice assistant (rides, analysis, rider profile) | Built, not tested on a phone |
| Routes: one list (phone, Komoot planned tours, Strava routes, no duplicates), source and favourites filters, search and distance range; richer route details (loss, min/max altitude, max grade, climbs, loop, Komoot or OpenStreetMap surfaces) | Built, not yet validated |
| Rides: search and distance range | Built, not yet validated |
| Rides: bar chart per week, month or year (tap a bar to pick the period, ‹ › move one bar and cross into the next year, tap the year to pick one), list filtered to that period | Built, not yet validated |
| Ride analysis behind 5 big icons: Overview (highlights, speed, stops), Power (normalized, intensity, load, kJ, best efforts vs the year, 7 zones, cadence), Heart (5 zones, drift), Elevation (detected climbs, VAM), Weather; cursor shared with the map | Built, not yet validated |
| Rider profile: FTP and max HR, user-defined (with history) and always estimated from all rides, evolution chart; background reading of power and heart rate from Strava activities (50 per 15 min, 850 per day, optional Wi-Fi only) | Built, not yet validated |
| Ride weather (Open-Meteo: observed, old rides included; forecast saved at the start): head/cross/tail wind on the map, temperature, wind chill, gusts, rain, estimated wind cost | Built, not yet validated |
| Turn-by-turn navigation and offline maps | In progress on a separate branch (see below) |

### Route surfaces

Route details and full-screen maps offer **Grade / Surface** colouring. The legend shows each surface colour, distance and share of the route. **Komoot segments take priority** and are never overwritten by a late OpenStreetMap response. For GPX and Strava routes without Komoot surfaces, Spoor queries **Overpass in sections of about 5 km**, sequentially, with at least one shared point and a 40 m geographic margin at junctions. After **each successful section**, known values are saved on the phone, the route and legend are updated, and **“Revêtement : section X/Y”** plus a progress bar show the advancement. Short routes therefore remain fast, while a long route visibly progresses instead of waiting for one global response.

Queries still target **40 m circles around points at most 75 m apart**, with a `highway` filter: neither the route name nor the GPX content is transmitted. Significant turns are preserved by 2 m simplification and long intervals are interpolated. Spoor groups at most 100 points per request and waits **400 ms** between calls, including between sections. The **40-request** and **250 km** limits now apply **per section/call**, not to the whole route; a safeguard against absurd inputs rejects sectioned loads over **2,000 km**. This bounds the work but cannot guarantee that Overpass will never be saturated.

Surface mode also works with **partial data**: loaded parts are coloured, while pending parts use a distinct grey and **“Pas encore chargé”**. That grey does **not** mean **Unknown**: UNKNOWN is reserved for a loaded OSM response with no surface information, and asphalt is never inferred from `highway` alone. On failure or saturation, loading stops without clearing previous sections; a short message, retained progress and **“Continuer le revêtement”** (or **“Réessayer le revêtement”** when no data exists) allow a manual retry of only the missing sections. Reopening attempts one automatic resume without downloading existing sections again. Once every section is present, the **complete** state is saved to prevent further automatic loads; **partial** remains a distinct state. Pre-import previews show the same progress and partial values: import is not blocked, saves what is present, and can be continued later in the route detail. OpenStreetMap data is credited to its contributors.

### Ride screen

- One single page, orange on black. Each data field is a tile of the same size; you choose which fields appear and in which order (**Champs de l'écran**, screen fields). Each field can be *always shown*, *shown only when its sensor is sending*, or *hidden*.
- Fields: power (3 s and average), speed (and average), cadence (and average), heart rate (and average), elevation gain, moving time (and total time), distance, clock, wind (direction relative to you, real and felt), outside temperature.
- Status bar: GPS accuracy or satellites, pause, sensors, radar, bike. Each sensor shows its state in words: **OK** (sending data, filled dot), **…** (connected but silent, e.g. cranks not turning), **OFF** (not connected: off, asleep or out of range; hollow dot, dim text).
- Vertical radar strip on the right when a Varia radar is paired (rider at the top, vehicles coming up from the bottom, 150 m away, one small top-view car per vehicle): green for 3 s when the road is clear again, orange when a vehicle approaches, red when it closes faster than the set threshold (30 km/h by default). Dashed outline when the radar is lost.
- A map area can be shown on demand. It is an empty placeholder in this version ("map: soon").
- **Back to front**: if another app covers the ride screen during a ride, Spoor comes back after 30 s (adjustable, 0 = never), only with the screen on and unlocked, outside calls, and when no other Spoor screen is open. Needs the "Display over other apps" permission (Réglages → permissions).
- **Eco mode**: fully black screen, then Android turns the screen off. After a wake-up, Spoor goes back to eco after 10 s (adjustable, 0 = never).

### Controls without touching the screen

The proximity sensor (top of the screen) is read by a foreground service, also when the screen is off:

| Gesture | Ride screen | In eco mode / screen off |
|---|---|---|
| Single pass of the hand | Show or hide the map area | Wake up |
| Double pass | Eco mode | Wake up with the map area |
| Hand held (≥ 1.2 s) | Ride menu | Ride menu |

- The phone vibrates on each gesture. Durations are adjustable in **Réglages** (settings). On the first test the double pass showed up in the log but its effect was not noticeable; its timing may still change.
- **Proximity off**: the **Proximity** tile of the full menu (touch) turns the proximity sensor gestures off while touch is active; the choice is kept across rides. In rain mode the gestures come back on their own (they are then the only control besides the volume keys).
- **Rain mode**: touch is active by default; a **double tap** on the screen opens the quick menu. In rain, the **Rain mode** entry (rain icon) of the quick menu or the full menu blocks touch so drops trigger nothing; **Unlock touch** in the quick menu (hand held on the sensor, or double press / long press on a volume key) ends it. System gestures (home, notifications) stay active: a regular app cannot block them.
- **Volume down, long press**, or **double press on a volume key** (within 0.4 s, also in rain mode): opens the quick ride menu. A single press still zooms the map; on a double press the first zoom is cancelled. Not tested on a phone yet.
- With the screen off, a gesture turns the screen on and shows Spoor over the lock screen (on Android 14+, allow "full screen notifications" in **Réglages → Autorisations Android**).

### Sensors (Bluetooth LE only, no ANT+)

- **Capteurs** (sensors) screen: scan, add, remove. Standard profiles: cycling power (0x1818: power and cadence, e.g. Favero Assioma), heart rate (0x180D), speed and cadence (0x1816).
- Garmin Varia radar through its proprietary service. Spoor asks for Bluetooth pairing first, which the radar requires. Beep on the alarm stream (heard even when the phone is on silent) when a vehicle arrives, double beep when it is fast, optional vibration, and the screen wakes up (eco or off) for a fast vehicle. The tail light is switched from the quick menu (on/off, solid and peloton modes; flashing modes only if enabled in settings) and is off at the start of each ride by default.
- A sensor missing at the start (off, asleep) is searched for during the whole ride with a Bluetooth scan filtered on its address: as soon as it advertises, Spoor connects and records it. Not yet tested on the road.
- Without a power meter, Spoor shows an **estimated power** from speed, slope, wind, temperature, altitude and the weight of rider and bike. It is an estimate (±15 to 25 %).
- The phone's barometer, when present, gives a steadier altitude for slope and elevation gain.

### Bikes and rider

- **Vélos et cycliste** (bikes and rider): rider weight with gear, and a list of bikes (name, type road / gravel / MTB / city, weight, sensors mounted on it).
- Spoor picks the first bike whose sensor is sending; during a ride that bike is kept until the end even if the sensor falls asleep (so a sensor switched on mid-ride moves the ride to its bike). Otherwise the default bike, chosen in the Vélos screen (failing that, the first bike without sensors). The bike type sets drag and rolling resistance for the estimated power.
- Tyre size (from a list) only appears when you have a speed sensor.

### Recording

- GPS at 1 Hz from the GNSS chip (`LocationManager`, no Google services): speed, distance, moving time, elevation gain (counted only while riding).
- **Auto-pause** below 3 km/h for 5 s (can be turned off): averages and moving time exclude pauses.
- At the end of a ride, the track is saved as **GPX** in `Downloads/Spoor/spoor-YYYY-MM-DD-HHMM.gpx`, one point per second, with power, heart rate and cadence in the extensions read by Strava and Komoot.
- A **battery log** is saved next to it (`…-batterie.csv`, one line every 30 s: percentage, current, voltage, temperature, screen and GPS state), with a summary on the home screen (% per hour, estimated battery life).
- **Mes sorties** (home screen): weekly, monthly or yearly totals (distance, moving time, elevation gain), a list of rides and details for each one (average and max power, heart rate, cadence, max speed), with Strava upload, GPX sharing, **Modifier la sortie** (edit the ride: name, ride type and bike; a checkbox also updates the Strava activity: name, sport type, and gear when the bike was imported from Strava). Automatic name: "Sortie" + the bike's designation when set ("Sortie vélo trekking"), otherwise type and time of day ("Sortie gravel du matin") and removal from the list (the copy in Downloads is kept). Each ride is also kept inside the app; GPX files in `Downloads/Spoor` created since the app was installed are picked up. Strava activities and Komoot recorded tours of every sport are shown in the same list, marked with their source and with the icon of their sport at the bottom of the thumbnail (bike, runner, walker…); a row of buttons above the chart filters the chart, the totals and the list by sport (it only appears once there is more than one sport). The first sync after this change reads the whole Strava and Komoot history again to add the other sports. On foot, the list shows the pace instead of the speed. Power estimation and the rider profile (FTP, max HR, power records) only use bike rides; a ride found in several places (same start within 15 min, distance within 10 %) appears once. The list of remote rides is kept on the phone and only newer rides are requested; the full track is downloaded when a ride is opened. The list shows 30 rides at a time. Reading Strava activities needs the `activity:read_all` permission: connections made before build 44 must reconnect.

### Weather

Wind and temperature come from [Open-Meteo](https://open-meteo.com/) (free, no key), refreshed every 10 minutes from your position rounded to about 1 km. They need a network connection and are only fetched when the wind or temperature field is shown. The phone's temperature sensor is used instead when it has one (rare).

**Route weather** (button in a route preview, from Komoot, Strava or imported): from a departure time and an average speed (Komoot duration when known, otherwise adjustable, slower uphill), Spoor estimates when you pass each point and reads the Open-Meteo hourly forecast there (one request, points every ~5 km, 7 days). Wind map (route red for headwind, beige for crosswind, green for tailwind, rain highlighted in violet), a score out of 10 for each departure hour of the day with the best one in green, three key points, and a weather profile (elevation, relative wind, rain, temperature and felt temperature on the bike). Not yet tested on a phone.

### Strava

Optional. Spoor can import your bikes and weight, and upload each ride automatically. Each user creates their own Strava API application; the client ID and secret stay on the phone and are never in this repository.

1. On strava.com, open **Settings → My API Application** (<https://www.strava.com/settings/api>).
2. Fill in: application name `Spoor`, category `Training`, website `https://github.com/madef/Spoor`, and **Authorization Callback Domain**: `localhost`.
3. In Spoor, open **Strava**, paste the client ID and secret, then tap **Se connecter à Strava** and accept in the browser.
4. Spoor then imports your bikes and weight. The **Envoyer automatiquement chaque sortie à Strava** option (automatic upload) is on by default.

The upload sends the GPX file at the end of the ride. Strava then processes it on its side for a few minutes.

## Install

Each push to `main` builds the APK with GitHub Actions and publishes it in the **test** release:
<https://github.com/madef/spoor/releases/tag/test>

1. On the phone, open that link and download `spoor-test.apk`.
2. Open the file. Android asks to allow installs from the browser ("unknown sources"): accept.
3. Start Spoor and grant Bluetooth, location and notifications.

Requirements: Android 12 or later (minSdk 31), Bluetooth LE. GPS, proximity sensor and barometer are used when present.

**Updates**: when it starts (never during a ride), Spoor reads the build number published in the test release (`version.txt`) and offers to install the new version. You can also check from **Mise à jour** on the home screen. All test builds are signed with a shared test key (`app/debug.keystore`), so a new build installs over the previous one without uninstalling. That key must never be used for a public release.

**Diagnostic**: raw sensor values, gesture log, and a **Tester le réseau** button that checks DNS and HTTP access to GitHub and Open-Meteo.

The app's interface is in French only for now; screen names above are given as they appear in the app.

## Navigation (work in progress, separate app)

Turn-by-turn navigation is being developed on the `claude/project-thread-3lajkq` branch and is **not part of the main app yet**. That branch builds a separate app, **Spoor Nav** (`io.github.madef.spoor.nav`), published in the **nav** pre-release: <https://github.com/madef/spoor/releases/tag/nav>. It installs next to Spoor without replacing it.

What it is trying out:

- Import routes from a GPX file, from your Strava routes or from your Komoot planned tours (both: list with thumbnails, detail with offline map, elevation profile and surfaces before importing). Komoot has no public API: Spoor uses the internal API of the Komoot apps (same method as KomootGPX), which Komoot may change or block at any time. The password is used once and not stored; the returned token is encrypted with the Android Keystore.
- Turns inferred from the shape of the route (direction change over 35°, no street names), an alert 150 m before each turn, an off-route alert, reverse direction.
- Offline maps downloaded per region or country (Mapsforge, OpenStreetMap data from download.mapsforge.org), in color on black: forests, meadows, water, drinking water and springs, tracks and paths drawn differently.
- Slopes: the followed route changes color with the grade (orange under 4 %, then redder at 8 % and 12 %). Without a route, the roads around you show their slopes too, using elevation data (SRTM, about 3 MB per 1° tile) downloaded from **Cartes hors ligne**.
- Automatic map: shown 200 m before a turn and on climbs over 3 % (configurable in **Réglages**); a pass of the hand pins it, another one hides it. The volume keys zoom while the map is visible.
- Touch-free quick menu: hand held = open, then validate the framed button; pass = next; double pass = close (volume down: next, volume up: previous, long press on either: validate). It turns rain mode or eco on, re-enables touch, picks a route (with a preview, nearest first), ends the ride or opens the full tile menu.
- Screen profiles (replacing "Champs de l'écran"): tiles, order and visibility per profile, and four power modes (hidden; always, estimated without a sensor; always, sensor only; only when the sensor is sending).
- A simulation mode (a virtual rider at 25 km/h) to check the announcements; simulated rides are not sent to Strava.

None of this has been tested outdoors yet, and the map download could not be tested from the build environment.

## Build it yourself

```
./gradlew assembleDebug
```

You need the Android SDK (compileSdk 35) and Java 17. The APK is written to `app/build/outputs/apk/debug/`. Spoor Nav is built on its branch with `./gradlew assembleDebug -PspoorNav=true`.

The main app has no third-party dependency: the interface is built in code (no XML layouts) and the ride screen is drawn on a `Canvas`.

| File | Role |
|---|---|
| `SpoorService.kt` | Foreground service: sensors, GPS, proximity, recording, auto-pause |
| `RideActivity.kt`, `RideView.kt` | Ride screen, gestures, touch lock, eco mode |
| `BleSensors.kt` | Bluetooth LE connection and decoding (power, heart rate, speed/cadence, radar) |
| `Varia.kt` | Varia radar tracking (vehicles, closing speed, alerts) and tail light modes |
| `ProximityGestures.kt` | Single pass, double pass, hand held |
| `GpsTracker.kt`, `GpxRecorder.kt` | GPS and GPX file |
| `Rides.kt`, `RidesActivity.kt`, `RideDetailActivity.kt` | Rides screen: GPX reading, totals, details, sharing |
| `PowerEstimator.kt`, `Bikes.kt` | Estimated power, bikes |
| `Wind.kt` | Open-Meteo wind and temperature |
| `RouteWeather.kt`, `WeatherActivity.kt` | Forecast weather along a route |
| `Sport.kt` | Sport of a ride (bike, run, walk…), from Strava and Komoot types |
| `SportProvider.kt` | Read-only content provider for another app on the phone (Serge): rides, analysis, profile; callers are checked by signing certificate |
| `Strava.kt` | Strava OAuth, bikes, upload |
| `Komoot.kt`, `KomootActivity.kt` | Komoot (unofficial API): login, planned tours, import |
| `BatteryLogger.kt` | Battery log |
| `Updater.kt` | Automatic update from the test release |

## License

Spoor is free software, released under the [GNU General Public License v3.0](LICENSE) (GPL-3.0). You may use, study, share and modify it; versions you distribute must stay under the same license, with their source code.
