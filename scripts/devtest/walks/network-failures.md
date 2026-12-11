<sub class="doc-stamp">26.12.10 12:57</sub>

# Network failures - SFTP, FTP and SMB with a bad password, a bad link or a bad server

- requires: none
- flavor: standard

## Intent

The user keeps files on a server. The password is wrong, the server is off, the link drops mid-copy.
Every time the app has to say what happened, stop spinning, and never call a broken copy done.

## Setup

Emulator only. The emulator sees the workstation at `10.0.2.2`; the servers listen on loopback only.

```powershell
python -m venv temp/<ticket>/venv
temp/<ticket>/venv/Scripts/python.exe -m pip install pyftpdlib paramiko impacket
temp/<ticket>/venv/Scripts/python.exe scripts/devtest/net-fault-servers.py fixtures --root temp/<ticket>/served
Start-Process temp/<ticket>/venv/Scripts/python.exe -ArgumentList 'scripts/devtest/net-fault-servers.py','serve','--root','temp/<ticket>/served' -WindowStyle Hidden -PassThru
walk.ps1 begin -Scenario network-failures -DeviceId <serial>
```

- User `walk`, password `walkpass`. SFTP 2222, FTP 2121, SMB 4445 (share `WALK`).
- The SMB form has no port field and drops `:` from the host. Redirect 445 on a rootable AVD:
  `adb root`, then `adb shell "iptables -t nat -A OUTPUT -p tcp -d 10.0.2.2 --dport 445 -j DNAT --to-destination 10.0.2.2:4445"`.
  Undo with `-D` in place of `-A`, then `adb unroot`.
- The add-resource screens block screenshots; judge them from the node tree.
- A running spinner or speed test never lets the UI go idle: use `act -NoIdle`, and take the frame with `adb exec-out screencap -p` when `step` hangs.
- The impacket SMB server drops reads around the emoji names. Confirm an SMB-only failure against a real share before parking it.

## Walk

### 1. network.wrong-password - test a connection with a bad password, once per protocol
- Do:         add resource, fill the form with password `wrongpass`, press Test connection; `walk.ps1 step -Name network.wrong-password`
- Expect:     within 30 s a message that says the user name or password was refused
- Defect if:  success, an endless spinner, or a message that does not name the cause

### 2. network.wrong-port - test SFTP on port 2299
- Do:         same form, port `2299`, Test connection
- Expect:     a message that the server did not answer on that port
- Defect if:  the same words as for a bad password

### 3. network.unreachable-host - test host 10.0.2.99
- Do:         same form, host `10.0.2.99`, Test connection
- Expect:     a timeout message within 30 s
- Defect if:  the spinner outlives a minute

### 4. network.add-and-browse - add `/basic` over SFTP, `/big` over FTP, `WALK/names` over SMB
- Do:         add each resource and open it
- Expect:     six files in `basic` with real thumbnails, one in `big`
- Defect if:  a count that differs from the server folder, or a leftover `.speedtest_*.tmp` file on the server
- Truth:      list the served folder on the workstation

### 5. network.link-cut - drop the link while a big file copies
- Do:         restart the servers with `--throttle-kbps 400`; copy `big_60mb.mp4` to a local folder; `adb shell svc wifi disable; adb shell svc data disable`; wait 30 s; enable both
- Expect:     a failure message; no file, or a resumed complete file, at the destination
- Defect if:  a success message, or a partial file under the final name
- Truth:      `walk.ps1 fs -Path dst`; md5 equals the served file or the file is absent

### 6. network.server-killed-mid-copy - stop the server process during an FTP copy
- Do:         start the same copy from the FTP resource, stop the server process, wait 30 s, start it again
- Expect:     as in 5; the message names the server resource correctly
- Defect if:  as in 5, or a malformed source path in the message
- Truth:      `walk.ps1 fs -Path dst`

### 7. network.server-restart-mid-browse - refresh with the server down, then up
- Do:         open `basic`, stop the server, press Refresh, wait 20 s; start the server, press Refresh
- Expect:     a readable "server not reachable" message, then the list again
- Defect if:  an endless spinner, a silent stale list, wording about something the user never set up, or cut-off text

### 8. network.deleted-on-server - open a file that is gone
- Do:         open `basic`, delete `net_03.png` on the workstation, tap its thumbnail
- Expect:     a message that the file is no longer there
- Defect if:  a blank viewer or an endless spinner

### 9. network.read-only - delete on a read-only server
- Do:         restart the servers with `--readonly`, delete `net_01.png` from the app and confirm
- Expect:     a failure message; the row stays
- Defect if:  the row disappears or no message appears
- Truth:      the file is still in the served folder

### 10. network.slow-link - refresh on an EDGE link
- Do:         `adb emu network speed edge; adb emu network delay gprs`; press Refresh; afterwards `speed full`, `delay none`
- Expect:     the list, or a message, within a minute; a visible way to stop waiting
- Defect if:  an endless spinner or a frozen screen

### 11. network.huge-folder - a server folder of 5000 files
- Do:         add `/many` over SFTP, open it, scroll
- Expect:     5000 files, every row with its name and size, scrolling stays responsive
- Defect if:  rows without names, a wrong count, or an unexplained empty folder

### 12. network.odd-names - Cyrillic, emoji, `%20` and `#`
- Do:         open `WALK/names`, open each file, copy one to a local folder
- Expect:     names exactly as on the server, every file opens, the copy has the same bytes
- Defect if:  mangled names, a file that will not open, a scan overlay that never goes away
- Truth:      `walk.ps1 fs -Path dst`

## Cleanup

Stop the server process, undo the iptables rule, restore the network speed, `walk.ps1 end`.
