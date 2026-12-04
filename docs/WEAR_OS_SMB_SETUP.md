---
layout: doc
title: "Wear OS - How to Set Up SMB Network Storage"
description: "How to set up SMB network storage for the Fast Media Sorter Wear OS app: connections added on the phone, browsing shares and playing from the watch."
permalink: /docs/WEAR_OS_SMB_SETUP.html
---
<sub class="doc-stamp">26.12.01 17:51</sub>

# Wear OS - How to Set Up SMB Network Storage

> **Step-by-step guides:** See our visual walk-throughs: [Connect Smartwatch to NAS & PC Shares](howto/scenario-watch-network.md) and [Listen to Music on Your Watch](howto/scenario-watch-music.md).

> **Both builds since S4029.** Network storage on the watch - SMB connections, browsing them and playing
> from them - works in the version from Google Play too, for connections added on the phone. Typing a new
> connection's username and password on the watch itself is `noLegal` only (Wear OS review item WO-P6).

## What is SMB in Wear OS?

SMB allows your Wear OS watch to access files from:

- Windows computers (shared folders)
- NAS devices (Synology, QNAP, etc.)
- Linux servers (Samba)

<a id="adding-a-connection-on-the-watch-development-builds-only"></a>
<a id="ui-steps-development-builds"></a>
<a id="step-1-open-resources"></a>
<a id="step-2-tap-add-smb-connection"></a>
<a id="step-3-enter-server-details"></a>
<a id="option-a-voice-input-recommended"></a>
<a id="option-b-character-picker"></a>
<a id="option-c-phone-app-see-the-phone-route-at-the-top-of-this-page"></a>
<a id="step-4-fill-in-fields"></a>
<a id="step-5-test-connection"></a>
<a id="step-6-save-connection"></a>
<a id="text-input-not-working"></a>
## How to add a connection: use your phone

**Add network connections in the phone app. They sync to your watch automatically.** This is the normal
way to create one in the `noLegal` build.

1. **On your phone**, open Fast Media Sorter & Organizer.
2. Go to **Resources**.
3. Tap **+ Add Network Source**.
4. Fill in the server, share, user and password with the phone keyboard.
5. Tap **Save**.

That is it. Within a few seconds the connection appears on the watch under **Browse -> Resources**, ready
to browse. Nothing needs to be typed on the watch, and your password is never entered on the small screen.

**If the connection has not appeared yet**, open **Browse -> Resources** on the watch and tap
**Sync from Phone**. That pulls the current list from the phone straight away instead of waiting.

> **Why the watch does not ask for a password.** Entering a username and password on a watch means a masked
> field on a screen the size of a stamp, in public, with voice input as the realistic alternative. We chose
> not to offer it: the credential stays on the phone, and the watch receives an already-working connection.

Once a connection is on the watch you can do everything else there - browse it, play from it, check its
status and remove it. Only *creating* one belongs to the phone.

---

## Example: Adding a NAS Device

**Typical settings:**

```
Server: 192.168.1.50
Share: media
User: admin
Password: your_password
```

**Steps:**

1. On the phone, open Fast Media Sorter & Organizer -> **Resources** -> **+ Add Network Source**
2. Server: `192.168.1.50`
3. Share: `media`
4. User: `admin`, Password: your password
5. Tap **Save**
6. On the watch: **Browse -> Resources** - the NAS is there, ready to browse

---

## Example: Adding Windows Shared Folder

**Typical settings:**

```
Server: 192.168.1.100
Share: MyVideos
User: (leave empty)
Password: (leave empty)
```

**Steps:**

1. On the phone, open Fast Media Sorter & Organizer -> **Resources** -> **+ Add Network Source**
2. Server: `192.168.1.100`
3. Share: `MyVideos`
4. Leave user and password empty
5. Tap **Save**
6. On the watch: **Browse -> Resources** - the shared folder is there

---

## What Happens After Save?

After saving, your connection:

1. Appears in the Resources list with icon 📡
2. Shows: **"[Name]"** and **"[Server IP]"**
3. Tap it to **browse files** on that share
4. Navigate folders like you would on your phone

---

## Checking a Connection You Already Saved

When a saved connection stops answering, you can test it without retyping anything:

1. Go to Browse -> Resources
2. **Press and hold** the connection
3. Choose **Test**
4. The watch reports the same result the setup screen gives: success, or the reason it failed

**Delete** sits in the same menu and still asks for confirmation before removing anything.

This works for every connection your phone sent to the watch.

---

## Troubleshooting

### "Failed: Cannot reach server"

- **Problem:** Network connection failed
- **Solutions:**
  - Verify server IP is correct
  - Check server is powered on and connected to network
  - Ensure watch is on same WiFi as server
  - Try pinging: On PC, open Command Prompt and type: `ping [server_ip]`

### "Failed: Access Denied"

- **Problem:** Wrong username/password
- **Solutions:**
  - Try without credentials (leave user/password empty)
  - Verify username spelling (case-sensitive)
  - Check server allows guest access
  - Ask your network admin for correct credentials

### "Cannot find share"

- **Problem:** Wrong share name
- **Solutions:**
  - Double-check exact share name (case matters sometimes)
  - On PC: `File Explorer → Network → Computer → see share names`
  - On NAS: Admin panel → File Services → Shared Folders
  - Try different share names

---

## Using the phone app

This is the primary route, described in full at the top of this page. In short:

1. **On your phone:**
   - Open main Fast Media Sorter & Organizer app
   - Go to Resources
   - Tap "+ Add Network Source"
   - Fill in details easily with phone keyboard
   - Save

2. **On your watch:**
   - Connection automatically syncs
   - Just browse and use!

In the `noLegal` build this is the normal way to create a connection; on the watch you browse and use it. The version distributed through Google Play does not offer network connections.

---

## Resources Files Browser

Once connected, you can:

- **Tap files** to preview/play
- **Long-press** for options (copy, move, delete)
- **Scroll** through folders
- **Go back** to previous folder
- **Exit** network browse to return to local files

---

## Performance Tips

1. **Use 5GHz WiFi** - Faster than 2.4GHz
2. **Stay close to router** - Better signal on watch
3. **Server should be wired** - Faster access
4. **Don't run other apps** - Frees up resources

---

## Removing a Network Connection

1. Go to Resources list
2. Long-press the connection you want to remove
3. Tap "Delete" or "Remove"
4. Confirm deletion

---

## Need Help?

- Check [SMB_SETUP_GUIDE.md](SMB_SETUP_GUIDE.md) for detailed network setup
- See [TROUBLESHOOTING.md](TROUBLESHOOTING.md) for more issues
- Contact your network administrator for server details

