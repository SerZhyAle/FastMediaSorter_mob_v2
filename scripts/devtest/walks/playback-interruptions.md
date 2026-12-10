<sub class="doc-stamp">26.12.10 12:57</sub>

# Playback interruptions - calls, audio focus, screen off, system controls, bad network

- requires: none
- flavor: standard

## Intent

The user is listening or watching and life interrupts: the phone rings, another app plays a sound, the screen
goes off, they leave for the home screen, they pause from the notification, the network gets bad. They expect
playback to stop making noise when it should, to come back where it was, never to play twice, and the system
controls to say what is really happening.

Emulator only: the steps use the emulator console (`gsm call`, `network speed`).

## Setup

- On the workstation make two long tracks and one clip, then push them into the fixture's `src`:
  `ffmpeg -f lavfi -i sine=frequency=440:duration=600 -c:a libmp3lame temp/scratch/walk_tone1.mp3`
  (the second at 880 Hz as `walk_tone2.mp3`), and
  `ffmpeg -f lavfi -i testsrc=size=640x360:rate=25:duration=600 -f lavfi -i sine=frequency=330:duration=600 -c:v libx264 -preset ultrafast -c:a aac -shortest temp/scratch/walk_long.mp4`.
- Add `src` as a resource (`add-resources`, first folder only), with audio among its media types.

## Reading player state

Screenshots cannot hear, so every checkpoint reads the platform:

- `adb.ps1 shell -Cmd "dumpsys media_session"` - the app's session: `state=PLAYING(3)` / `PAUSED(2)`,
  `position=`, and the track title. More than one active session for the package is a defect.
- `adb.ps1 shell -Cmd "dumpsys audio | grep -E 'AudioPlaybackConfiguration|Focus Stack' -A3"` - how many
  players of the app are `state:started`, and who holds focus. Two started players is a defect.
- `adb.ps1 shell -Cmd "dumpsys notification --noredact | grep -A30 'pkg=com.sza.fastmediasorter.debug'"` -
  the media notification, its actions and title.

## Walk

### 1. playback.call-audio - incoming call during audio

- Do: play `walk_tone1.mp3`; `adb -s <serial> emu gsm call 5551234`, wait 8 s, read state;
  `adb -s <serial> emu gsm cancel 5551234`, wait 5 s, read state.
- Expect: paused while ringing; resumed afterwards from the same position, or still paused by setting.
- Defect if: audible state `PLAYING` during the call, a position jump or reset, two started players.

### 2. playback.call-video - incoming call during video

- Do: the same with `walk_long.mp4` open.
- Expect: as in 1; the picture and the controls agree with the state.
- Defect if: as in 1.

### 3. playback.focus-steal - another app takes audio focus

- Do: while `walk_tone1.mp3` plays, start another player
  (`am start -a android.intent.action.VIEW -t audio/mpeg -d <content uri of walk_tone2>` in a different app),
  then force-stop it. A stock emulator may have no second player; a clock timer takes the focus the same way:
  `am start -a android.intent.action.SET_TIMER --ei android.intent.extra.alarm.LENGTH 6 --ez android.intent.extra.alarm.SKIP_UI true`,
  wait 15 s, read state, `am force-stop com.google.android.deskclock`, wait 8 s, read state.
- Expect: ours pauses while the other plays.
- Defect if: both play, or our controls still show "playing" while paused.

### 4. playback.screen-off - screen off and on during audio, video and slideshow

- Do: `input keyevent 223`, wait 10 s, read state; `input keyevent 224`, `wm dismiss-keyguard`, frame.
- Expect: audio continues or pauses by setting; video pauses or continues as audio by setting; the position
  is kept and the same file is on screen.
- Defect if: video restarts from zero, a black picture after wake, the slideshow advances while off and loses
  its place or comes back out of full screen, two players.

### 5. playback.home-recents - Home, then back through Recents

- Do: `input keyevent 3` during video, read state and `dumpsys activity activities` (PiP window); return with
  `input keyevent 187` and a tap on the card. Repeat during audio.
- Expect: PiP or pause for video; audio goes on with a notification; one player after return.
- Defect if: video sound with no window, a second player after return, the position lost.

### 6. playback.media-keys - system media controls

- Do: with audio playing and the app in the background,
  `cmd media_session dispatch pause|play|next|previous|stop`, reading state after each; open the shade
  (`cmd statusbar expand-notifications`) and take a frame.
- Expect: each command changes the state, the notification follows, `next` changes the title.
- Defect if: the notification title or button disagrees with the session, the notification survives `stop`
  with a dead button, `next` does nothing in a folder with two tracks.

### 7. playback.lock-screen - controls on the lock screen

- Do: `input keyevent 223`, `input keyevent 224`, frame; `cmd media_session dispatch pause`, frame.
- Expect: the media card shows the current track and its real state.
- Defect if: no card while playing, or a stale title.

### 8. playback.stop-relaunch - stop, then reopen the app

- Do: `cmd media_session dispatch stop`, `walk.ps1 launch`, read state.
- Expect: nothing starts to play by itself.
- Defect if: playback resumes (S5318).

### 9. playback.bad-network - stream under a degraded link

- Do: play a radio station from the streams catalogue; `adb -s <serial> emu network speed edge` and
  `emu network delay edge`, wait 30 s; then `svc wifi disable; svc data disable`, wait 30 s; enable both.
- Expect: buffering is shown, then playback comes back or an error with a retry.
- Defect if: a silent player that claims `PLAYING`, an endless spinner after the link is back, two players.

## Afterwards

`adb -s <serial> emu network speed full`, `emu network delay none`, wifi and data on,
`adb.ps1 shell -Cmd "am force-stop com.sza.fastmediasorter.debug"`, then `walk.ps1 end`.
