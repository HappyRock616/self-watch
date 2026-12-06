# Issues for 0.0.7 (from HappyRock, 2026-12-02)

Status: open unless marked.

## Health numbers (check against Garmin Connect and Gadgetbridge, not guesses)
1. **Active (intensity) minutes are wrong.** They must be exercise intensity minutes like Garmin Connect's weekly goal
   (150 or 300 a week; vigorous counts double), not "activity minutes" or time moving. The app showed a full week's
   worth in one office day. Check: which watch variable is read, the math, double counting, and the heart-rate zones.
2. **Sleep is wrong.** It showed about 3.5 h for a normal night. Check against Gadgetbridge's Garmin sleep handling and
   Garmin Connect: which numbers are read, the stage levels and thresholds, and how the night window is chosen.

## Body screen
3. **Resting heart rate card:** the graph is useless (a "1 day ago" scale is always a straight line). Tapping it never
   shows an expanded resting heart rate view; resting heart rate seems mixed up with intensity.
4. **Graph titles** are full sentences; shorten them.
5. **Detail view:** resting heart rate (and probably sleep) belongs on the top graph; the bottom intensity-minutes graph
   belongs in Activity with steps and similar metrics.
6. **Body signals:** unclear what it does; the graph and bars are meaningless. Review its benchmarks.
7. **Morning summary table:** the units are far too large.

## App
8. **Food database always on:** remove the food tracking toggle; food tracking and the built-in database are always on.
9. **Network activity:** remove it from the menu (and stop logging it); Garmin requests are blocked anyway.
10. **Log cleanup:** anything the app logs (app log, Bluetooth captures, network log, exports) must be purged
    automatically after a set time, so the app never fills the phone.

## Watch link (found in the 0.0.7 test, 2026-12-02)
11. With the full feature list the watch sends about 12 request types Self Watch has no definitions for; identify them
    (Bluetooth capture) and answer them as Gadgetbridge does.
12. Location permission: "turn the switch off and on to allow it" is clumsy; give it a proper Allow button.
13. The Play app kept opening its own connection to the watch while its link was set to Off (seen 2026-12-02 in the side-by-side test: GATT clients from app.selfwatch every few minutes). "Off" must mean no connection at all, including companion presence wake-ups and Exclusive mode.
