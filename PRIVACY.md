# Privacy policy

Self Watch is a health, food and smartwatch app that keeps your data on your phone.

## What Self Watch collects

Nothing is collected by the developers. There is no account, no server, no analytics and no crash reporting.

The app stores your health data (weight, measurements, activity, sleep, heart rate, workouts, food diary and settings) **only on your phone**, in the app's private storage. It leaves the phone only when you choose to send it somewhere: an export, a backup to a folder you pick, or Health Connect sync if you turn it on.

## Internet

Every internet feature has its own switch in **Me › Privacy center**. Nothing is sent unless its switch is on; only the features the app needs out of the box start on.

| Feature | What is sent | Default |
|---|---|---|
| Food list updates | Nothing about you; checks for and downloads a newer food list when you ask in Me › Food data (the food list itself is built into the app) | On, Wi-Fi only |
| Barcode lookups | Only the barcode number, to Open Food Facts, when the food list doesn't have it | Off |
| Watch app web requests | Whatever a Connect IQ app on your watch asks to fetch, to the address it asks for (Garmin servers stay blocked) | On |
| Apps on this phone | Watch apps talking to apps on this phone (127.0.0.1); never leaves the phone | On |
| GPS help for the watch | Nothing. The watch gets the satellite file stored on this phone; Self Watch never downloads it from Garmin | On |

**Self Watch never contacts Garmin.** Requests to Garmin's servers are refused on the phone for every feature, whatever any switch says.

Weather on the watch comes from a weather app on your phone (for example Breezy Weather). Self Watch passes its forecast to the watch and makes no weather requests of its own; it is on by default and can be turned off in Devices › Weather.

Every 90 days or so a Garmin watch asks to sign in to Garmin Connect. Self Watch never signs in to Garmin and sends nothing for this. If you turn on **Devices › Watch settings › Answer the watch's Garmin sign-in requests itself** (off by default, per watch), Self Watch answers the watch over Bluetooth with a made-up sign-in so weather and GPS help keep working; nothing goes over the internet.

## Location

If you allow it, Self Watch gives your watch the phone's location, as Gadgetbridge does: the last known position when the watch asks where it is (for weather and faster GPS), and the phone's GPS while the watch asks for live location. It goes only to the watch over Bluetooth, never anywhere else. Turn it off in **Devices › Watch settings**. Without the permission the watch gets the place of the latest forecast from your weather app.

## Permissions

| Permission | Why |
|---|---|
| Bluetooth / nearby devices | Pair and sync with your watch |
| Camera | Scan food barcodes. Pictures are processed in memory and never saved |
| Notifications and notification access | Show sync status; forward phone notifications to the watch if you turn it on |
| Location | Give the watch the phone's position (see Location above), only if you allow it |
| Calendar | Show your calendar events on the watch, only if you turn it on in Devices › Notifications |
| Phone, call log, contacts | Show caller names on the watch and answer or reject calls from it, only if you turn it on |
| Health Connect (Android 14+) | Share data with Health Connect, only if you turn it on |
| Internet | The features in the table above |

## Third parties

- **Open Food Facts** receives a barcode number when you look one up. See their [privacy policy](https://world.openfoodfacts.org/privacy).
- **Health Connect** is part of Android; data you share there follows Android's rules.

## Logs and clean-up

Self Watch keeps a small technical log on the phone (no health data, capped at about 1 MB per part of the app) so problems can be found. It never leaves the phone unless you export it. Old files are deleted automatically:

| What | Kept for |
|---|---|
| App and watch logs | 7 days |
| Bluetooth capture (test builds only) | 3 days |
| GPS help satellite file | 14 days |
| Log zips you exported (`selfwatch-logs-*.zip` in Download/Self Watch or your backup folder) | 14 days |

Self Watch no longer keeps a list of internet requests.

## Deleting your data

Uninstalling the app deletes everything it stored. Workouts, foods and measurements can be deleted one at a time, and any import can be undone from **Me › Data › Import**.

## Contact

Open an issue on this repository. For security issues, see [SECURITY.md](SECURITY.md).
