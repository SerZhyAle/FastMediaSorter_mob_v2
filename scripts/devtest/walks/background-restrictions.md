<sub class="doc-stamp">26.12.10 12:57</sub>

# Background restrictions - schedules under Doze, standby buckets, battery saver and clock changes

- requires: add-resources
- flavor: standard

## Intent

The user schedules a copy and puts the phone away. The phone dozes, restricts the app, saves battery, they
deny notifications, they fly across time zones or the clocks change for summer. They expect the operation to
run once, or the app to say why it did not, and every time on screen to match the clock they see.

Emulator only, on a `google_apis` image (not `google_apis_playstore`): setting the clock needs `adb root`.
API 33 or newer.

## Setup

- `add-resources`: both folders, with `dst` usable as a destination.
- Open Scheduled operations from the main screen menu and create a daily copy `src` -> `dst` whose start time
  is three minutes ahead. Each checkpoint below that waits for a slot re-edits the start time the same way and
  empties `dst` first: `adb.ps1 shell -Cmd "rm -f /sdcard/Download/FastMediaSorter_Walk/dst/*"`.

## Reading scheduler state

- `adb.ps1 shell -Cmd "dumpsys jobscheduler com.sza.fastmediasorter.debug | grep -E 'JOB #|TIME=|Unsatisfied|Standby'"` -
  the pending job, its earliest run time and the constraints that hold it.
- `adb logcat -d | grep -E "WorkManagerScheduler|ScheduledOp"` - `scheduled op=N in Ms` is the delay the app
  asked for; compare it with the time shown on screen minus the device clock.
- `walk.ps1 fs -Path dst` - whether the run really happened.

## Walk

In checkpoints 2-4 press Home and then `am kill com.sza.fastmediasorter.debug`. While the process lives,
WorkManager's in-process timer fires the slot on time and the restriction is never exercised.

### 1. background.baseline - the operation runs with no restriction
- Do: create the operation, press Home, wait past the slot.
- Expect: files in `dst`; the screen shows the last run as successful and the next run one day later.
- Defect if: nothing copied, no log entry, or a next run that is not the configured time of day.
- Truth: `walk.ps1 fs -Path dst`

### 2. background.doze - the slot falls inside deep Doze
- Do: Home; `am kill`; `dumpsys battery unplug`; `dumpsys deviceidle force-idle`; wait two minutes past the slot; read
  `dst`; then `dumpsys deviceidle unforce`; `dumpsys battery reset`; wait one minute; read `dst` and the log.
- Expect: the run happens at the slot or right after Doze lifts, exactly once.
- Defect if: it never runs, runs twice, or the screen claims a run at a time when nothing ran.
- Truth: `walk.ps1 fs -Path dst`

### 3. background.standby-restricted - the app is in the restricted bucket
- Do: Home; `dumpsys battery unplug`; `am set-standby-bucket com.sza.fastmediasorter.debug restricted`; wait
  two minutes past the slot; read `dst` and the job; then `am set-standby-bucket .. active`; wait one minute.
  Repeat with `rare`.
- Expect: a late run is acceptable; the screen says the run is pending or overdue until it happens.
- Defect if: the screen shows a next run in the past as if all were well, or two runs after the lift.

### 4. background.battery-saver - battery saver is on
- Do: `dumpsys battery unplug`; `cmd power set-mode 1`; open Scheduled operations; wait past the slot; then
  `cmd power set-mode 0`; `dumpsys battery reset`.
- Expect: the run happens, or the screen says battery saver delays it.
- Defect if: silent skip.

### 5. background.notifications-denied - POST_NOTIFICATIONS revoked
- Do: `pm revoke com.sza.fastmediasorter.debug android.permission.POST_NOTIFICATIONS`; open Scheduled
  operations; let a slot pass.
- Expect: the run happens; the screen or the log tells the result, and the app says that notifications are off.
- Defect if: no run, a crash, or no trace of the result anywhere.

### 6. background.clock-forward - the user sets the clock past the slot
- Do: `adb root`; `settings put global auto_time 0`; with the slot an hour ahead, set the clock two hours
  ahead (`date MMDDhhmmYYYY.ss`; `am broadcast -a android.intent.action.TIME_SET`); wait one minute.
- Expect: the missed slot runs once and the next run is the next configured time of day.
- Defect if: nothing runs until the original delay elapses, so the shown next run lies in the past.
- Truth: `walk.ps1 fs -Path dst`

### 7. background.clock-back - the clock goes back a day
- Do: set the clock 24 hours back; open Scheduled operations.
- Expect: the next run is the next occurrence of the configured time of day.
- Defect if: a whole day is skipped, or the operation runs again for a day it already ran.

### 8. background.timezone-change - the zone moves several hours
- Do: `settings put global auto_time_zone 0`; `service call alarm 3 s16 Asia/Tokyo`; open Scheduled
  operations; compare the configured start time, the shown next run and the job's remaining delay.
- Expect: the next run is the configured time of day in the new zone, on screen and in the job.
- Defect if: the screen shows a shifted time of day, or the job still waits for the old zone's moment.

### 9. background.dst-transition - the night the clocks jump
- Do: zone `Europe/Berlin`; set the clock to 2027-03-28 01:50; set the start time to 02:30 (it does not
  exist that night); open the screen, then jump the clock to 03:35.
- Expect: one run that night, the next one at 02:30 the following day.
- Defect if: no run, two runs, or a next run an hour off.

## Restore

`settings put global auto_time 1`; `settings put global auto_time_zone 1`; `cmd power set-mode 0`;
`dumpsys deviceidle unforce`; `dumpsys battery reset`; `am set-standby-bucket .. active`;
`pm grant .. android.permission.POST_NOTIFICATIONS`.
