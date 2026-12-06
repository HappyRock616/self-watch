# Changelog

## 0.0.7

- Self Watch never contacts Garmin. Requests to Garmin's servers are refused on the phone for every feature. GPS help now comes only from the satellite file stored on the phone, as in Gadgetbridge (0.0.6 fetched it from Garmin).
- The watch gets the phone's location, as with Gadgetbridge: the last known position when it asks where it is, and the phone's GPS while it asks for live location. Turn it off in Devices > Watch settings. Without location permission the watch gets the place of the latest forecast.
- Weather matches Gadgetbridge: hourly forecast, sunrise and sunset, UV, dew point, pressure, cloud cover, visibility, air quality, the weather app's own condition text, and daily wind and humidity.
- The watch is told Self Watch supports the same features as Gadgetbridge, so it uses all of them; anything not built yet is answered "not supported" without stalling the link.
- Calendar events on the watch (off until you turn it on), quick replies you can edit, and contacts you pick, in Devices > Notifications.
- Watch status lights on the Devices page: Bluetooth, sync, weather, notifications, watch internet and location. Each says in a few words whether it works, with details and a fix behind a tap. Anything turned off or not allowed is a gray Off, never red.
- The exported log lists the watch's features and every location and weather request.
- Sleep is read as Gadgetbridge reads it. A normal night no longer shows about 3.5 hours: bedtime and wake-up come from the watch's own sleep marks, and each stage is placed where the watch put it. Past days are counted again once after the update.
- Intensity minutes are the watch's own, as in Garmin Connect, instead of every minute with a raised heart rate. Old heart-rate marks are cleared once.
- Body: the resting heart rate card draws 30 days and opens Heart on the month. Heart adds nightly sleep and resting heart rate to its graphs. Intensity minutes moved to Activity. Graph titles are short, body signals show real values and your usual range, and the morning summary is easier to read.
- The watch link no longer drops every few minutes when another app shares the watch.
- Watch notifications are on for texts, email and calls only; turn on other apps in Devices > Notifications. Choices you already made are kept.
- Food tracking is always on. Network activity is gone: no list of requests is kept. Old logs, Bluetooth captures and log zips are deleted automatically.
- Location has an Allow button in Devices > Watch settings.
- The watch's permissions (Bluetooth, notification access, notifications, calls, contacts, location, calendar, battery) moved from the Privacy center to Devices: a Permissions row at the bottom of the status card says how many are not allowed and opens the list. Location and Calendar are listed now. Each row opens its own Android page where Android has one; otherwise App info opens with the right row highlighted and a note saying what to tap. The Privacy center keeps Camera and Health Connect.
- Sleep: deleting a night that came in two parts removes both parts and all of its stages.
- Privacy center: a Right now card says what came in from the internet in the last 24 hours and which apps on this phone are sending data. Every source is listed in a few words with what turns it off: a switch for each internet feature (with when it was last used), and the permission or setting for the weather app, location, calendar, contacts and Health Connect. The privacy promise is shorter and moved to About.

## 0.0.6

- The food database is built into the app: food search finds about 266,000 foods, packaged products and restaurant meals from the first time you open Add food, with no download and no Wi-Fi. It takes a few seconds to set up, once. Me › Food data can still check for newer food data.
- GPS help works: the watch's weekly satellite file (about 66 KB) was just over the 64 KB web limit, so every download failed and the watch kept asking. GPS help now has its own 1 MB limit, like Gadgetbridge.
- Weather: Devices → Weather lists the weather apps that work offline with Self Watch (Breezy Weather, QuickWeather, Tiny Weather Forecast Germany), shows which are installed, gives the steps for each and opens them. The Breezy steps now point to Settings → External modules → Send Gadgetbridge data.
- Privacy center: a Weather (offline) section shows whether local weather is on, which app sends it and when the last forecast came.
- Menus cleaned up, each setting in one place. Me holds what is about you: Goals, Profile, Preferences (units, food tracking, theme), the Privacy center (with Network activity and Permissions), Data and backups (with Health Connect), Food data and About. The duplicate rows (Network activity, Permissions, Health Connect, Appearance) are gone.
- Watch connection (always connected or sync only, and how often) is set only in Devices > Watch settings. Debug builds: Bluetooth capture is only in Watch settings too.
- Logs moved from About to Data and backups. Export logs saves one zip with the app log and the network activity list, in your backup folder (or Download/Self Watch). New switch: Include logs with backups saves that zip next to every backup.
- Steps counted twice: the watch keeps running totals since midnight, and Self Watch forgot its place in them on every reconnect, so the next file put the whole day so far into one minute (one day showed 22,830 steps for 9.2 km). The totals are now kept across reconnects and app restarts, and past days are repaired once after the update.
- Charts: axis labels show their unit, stress is always drawn on Garmin's 0–100 scale, and distance and active minutes start at zero so a small change no longer fills the chart. One very large day no longer flattens the other bars (it is drawn cut off at the top). Zoomed in, the scale fits what is on screen. The Effort axis on Training is labelled, and sleep bars read "7h 48m" instead of "7.8 h". On a daylight-saving day the hourly timeline keeps its 23rd or 25th hour.
- Each minute counts once everywhere: when two devices logged the same minute, the today timeline and the daily totals take one of them, as the day summary does.
- Active time uses the same intensity minutes as the weekly goal (vigorous minutes count double) on every card, instead of mixing two definitions.
- Running and walking cadence is shown in steps a minute (it was half). Heart-rate trends leave out sensor glitches below 25 bpm instead of dropping the day's low. Body measurements round instead of cutting off the last digit.

## 0.0.5

- Watch link: Bluetooth writes no longer wait for a reply per packet, so syncs are faster and the watch stops resending data. A sync can no longer leave the watch stuck mid-transfer; failed syncs retry on their own. The link keeps the larger packet size Android already agreed on.
- Weather: the watch's own weather requests are answered on the phone from the latest forecast. With "Answer the watch's Garmin sign-in requests" on, the watch's sign-in token requests are answered too, so it stops re-asking every minute.
- Requests the watch makes to Garmin's servers are answered at once on the phone; watch web requests never wait behind other work.
- Watch battery level is asked on connect and on each sync.
- Heart-rate zones default to heart-rate reserve (from resting to maximum heart rate). Maximum is 220 minus your age, raised to your highest workout heart rate. Zones you set by hand are kept.
- Active minutes follow ACSM: moderate from 40% of heart-rate reserve, vigorous (counts double) from 60%. Past days are worked out again once after the update.
- Today's steps: every card, ring and chart uses the same latest count as the Steps today card.
- Export logs (About) saves one zip in Download/Self Watch, ready to share.

## 0.0.4

Every data field was reviewed against Garmin and Gadgetbridge; Self Watch now follows Garmin's definitions.

- Heart-rate zones, Garmin style (Me › Goals › Heart-rate zones). Auto by default: zones as % of maximum heart rate (50/60/70/80/90%), maximum 220 minus your age, as on the vívoactive 5. When a workout goes higher, Self Watch offers that value instead of changing your zones. Switch to % of heart-rate reserve (uses your watch's resting heart rate), type your own maximum or resting heart rate, or set each zone by hand; Back to auto undoes it.
- Active minutes are time in zone 2 and up: zones 2 and 3 count 1 minute, zones 4 and 5 count 2. A raised heart rate below zone 2, such as from stress or nerves, no longer counts. Past days are worked out again from your stored heart rate, and again whenever you change your zones.
- Workout zone charts, Weekly effort and Easy/hard use the same zones.
- Goals: Auto step goal like Garmin's (starts at 7,500 and goes up after days you reach it; it never goes down), or type a fixed goal. Active minutes goal 150 a week by default (Garmin and WHO). A floors goal of 0 means no goal.
- Steps: cycling and swimming movement no longer counts as steps, as on the watch.
- Resting heart rate: the watch's value for today (no longer its 7-day average by mistake), else the lowest 30-minute average of the day; the card shows today with the 7-day average.
- HRV: the watch's own status (Balanced, Unbalanced, Low, Poor), 7-day average, last night and baseline.
- Blood oxygen: the night's value is the average while asleep, with the lowest reading.
- Heart-rate recovery: the drop 2 minutes after you stop (Garmin's definition).
- Garmin's names and ranges for sleep score (Excellent, Good, Fair, Poor), energy level (with charged and drained today), readiness (Prime to Poor), VO2 max (Superior to Poor for your age and sex), BMI (WHO), body fat (ACE) and blood pressure (the five AHA categories).
- New from the watch: Recovery time, and naps from the watch's own nap records.
- New card: Fitness age, worked out from your VO2 max as Garmin does.
- Workout time is labeled as such, with the time including stops when it differs.
- Hidden on watches that can't measure them: floors, skin temperature and Weekly effort. The Day clock card is gone.

## 0.0.3

- Sleep: a night that the watch hands over in two parts (before and after a sync at midnight) is now one night. It starts when you fell asleep, not at midnight, counts all of it, and belongs to the day you wake up. Sleep stages are read from every watch file, not only the sleep file. The watch's original sleep files are kept on the phone for 14 days so an odd night can be checked.
- Fresh data while you look at the app: Self Watch syncs when you open it (if the last sync is over 5 minutes old) and every 15 minutes while it stays open. No need to tap Sync now.
- Stuck link guard: if syncs keep finishing with no new watch data for 4 hours during the day, Self Watch reconnects to the watch by itself (at most every 2 hours), instead of needing a phone restart.
- Intensity minutes now match Garmin Connect: only the minutes the watch itself credits as moderate (count 1) or vigorous (count 2) exercise, rated from heart rate. Before, ordinary walking around counted too. Past days show 0 because the old figures could not be corrected.
- Watch pairing: the pairing list shows Garmin watches by name. Nameless Garmin devices nearby no longer show up as hex addresses. If the watch is not in the list, Self Watch explains how to put it in pairing mode (Pair phone on the watch).

## 0.0.2

A big redesign of every page, a much better food database, and a new Devices page.

- Cards: every card comes in a small (half-width) and a large size, and any card can go on any tab. One clean default layout per tab that only shows what your devices record. Goals are the main display: Body today and Activity goals show every goal at a glance.
- Body: Body today (calories eaten and burned, water, energy level, sleep, weight against your goals), Sleep, HRV, resting heart rate, stress, readiness, body signals and blood oxygen, plus an optional catalog covering what Gadgetbridge and Garmin Connect offer (body composition, blood pressure, temperature, naps, battery, last sync and more).
- Activity: Activity goals, weekly effort, workout time this week, VO2 max (running and cycling, read from the watch), heart-rate recovery, Day clock, Live heart rate and Weather. Recent activities lists your latest workouts with full stats.
- Workouts: pick a sport in All activities for a trends dashboard (heart rate, calories, distance, pace, heart-rate recovery, VO2 max and more, each switchable), and trim a workout from the start or end when you forgot to stop the watch. Pace shows as minutes and seconds.
- Food: Daily balance (calories eaten, burned and left; protein, carbs and fat against balanced ranges; fat types, fiber, sodium, added sugar) and a Weight goal card that works out safe daily calories to reach your goal weight by your date. Tap a meal for its nutrition summary; remove foods by swipe or the (−) button; recent foods per meal with one-tap add.
- Food database v2: about 266,000 foods with trans, mono and poly fat, added sugar, potassium, calcium, iron and vitamins A, C and D, plus diet flags and allergens. Search shows the everyday food first ("carrot", "coke", "big mac", "mcdonalds"). It downloads automatically on Wi-Fi the first time you add food.
- Diet and allergens: set vegan, vegetarian, gluten-free, heart-healthy or high protein and your allergens; foods show badges, clashes turn red, and Day nutrition shows your targets by day or week. Targets can be edited.
- Devices: one card per device (watch, strap, scale); connect several at once, remove a device, or hold for 3 seconds to reset its data (workouts are kept). A connected heart-rate strap always wins over the watch.
- Weight loss: pick a goal weight and date and the app fills in a safe calorie goal.
- Privacy: nothing is sent unless you allow it, except the food database download, watch app web requests (for watch apps such as TCS), the local phone-app link and GPS help for the watch. Barcode lookups start off. Permissions are buttons that open the right Android setting.
- Units: everything follows your Metric or Imperial choice in Me › Settings; water counts 12 fl oz (350 ml) glasses.
- Watch battery: no layer retries the Bluetooth link faster than every 5 seconds.

## 0.0.1

First build.

- Color themes: pick one of five themes (Turquoise, Purple, Orange, Yellow, Forest, the same as the Just Go 5K watch app) in Me › Settings; it colors every screen and chart, and changes apply at once.
- Body: your own stack of cards (calories in vs out, protein and macros, steps, vigorous minutes, weight, measurements, recovery, blood oxygen), reorder or hide them; the default set follows your main goal.
- Activity: steps, active minutes, streaks and trends; workouts with route, heart rate and splits. Its cards can be reordered or hidden too.
- Food: the cards between calories left and the meals (water, protein and macros) can be reordered or hidden. Changing your main goal can switch the cards on Body, Activity and Food in one go.
- Sleep: stages, heart rate, HRV, breathing and SpO2.
- Food diary: search, barcode scanning with the built-in camera, custom foods, meals and recipes. Copy a day or one meal to another day (with undo), rename, reorder, add or remove meals, and export a day as CSV.
- Recipe book: import recipe files, export the whole book, filter by tag.
- The + button logs a glass of water or starts and ends a fast in one tap.
- Garmin watch pairing and sync over Bluetooth, notifications, and phone-app ↔ watch-app messaging.
- Import from Gadgetbridge, Garmin Connect exports, FIT/GPX/TCX and calorie-counting apps; export to CSV, JSON, GPX, TCX and FIT.
- Backups (optionally encrypted) and Health Connect sync (Android 14+).
- Privacy center with a switch for each internet feature and a log of every request.
- Help built into the app (works offline), Bluetooth help with quick fixes, and Export activities: every workout in a date range as GPX, FIT or TCX in one zip.
