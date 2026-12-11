---
layout: doc
title: "Going on air: broadcast from a phone or a watch"
description: "How to start a live broadcast from a phone - sound, camera, the screen or a ready file - or from a watch microphone, how listeners get the link or the QR code, and why the password travels separately."
category: "Media exchange"
permalink: /docs/media-exchange-portal/broadcast-start.html
---
<sub class="doc-stamp">26.12.06 06:21</sub>

# Going on air: broadcast from a phone or a watch

On a Windows PC, follow [Broadcast from this PC in STREAMS Player](streamsplayer.html#broadcast-from-this-pc).

A broadcast is a live stream that a device is capturing right now. This page is the sender's side: what you can put on air, how to start it and how listeners find it. The listeners' side is on [Receiving a broadcast](broadcast-receive.html).

![Four steps: open Live Broadcast, choose what goes out - sound, camera, the screen or a file - start, then give the link or the QR code to the listeners.](diagrams/steps-broadcast-start-en.svg)

## What you can put on air

Open **Live Broadcast** from the programs menu, the quick-access panel, a launcher shortcut, a home-screen widget or a quick tile. Under **Broadcast mode** choose one of three, and with a camera choose the lens:

- **Audio only** - the microphone.
- **Camera + audio** - video with sound.
- **Camera only** - video without sound.
- **Camera** - **Back**, **Front** or **External**; **Switch Camera** changes the lens while you are on air.

Two more sources sit beside the modes:

- **Broadcast the screen** - the picture of the phone's own screen, without sound. The system asks for your consent at the start of every session and the step cannot be skipped.
- **Broadcast a file** - a stored music file or a film goes out as a live broadcast, so every listener is at the same moment of it.

Going on air from a phone exists in the Standard, noLegal and Legacy editions, see [Editions](editions.html).

## Start

Tap **Start broadcast**. A notification stays up while you are on air, with a **Stop** button; **Stop Broadcast** on the control screen ends it too, and the control screen counts the listeners.

- **The camera keeps going in the background** in the Standard and noLegal editions: **Screen Off** lets the display sleep while the broadcast runs. The Legacy edition covers the app with a black screen instead and keeps the broadcast running.
- **A watch broadcasts sound only.** Open **Broadcast** on the watch, tap **Start broadcast**, and it serves its microphone to up to four listeners at once, counted together on the local network and through the exchange server. No video ever leaves a watch.

## Give it to listeners

The control screen carries the share panel, and **Auto-open share screen** in the broadcast settings opens it by itself when a broadcast starts. It has three ways to hand the broadcast over:

- **The QR code**, to scan from the listening device; tap it to see it full screen.
- **The link**: **Copy Link** or **Send to**.
- **The descriptor file**: **Export File**, a `.fmsbcast` file that a listening device opens.

Whether devices of your own account find the broadcast without any of these depends on the account, see [Receiving a broadcast](broadcast-receive.html).

## The password goes separately

**Change password** on the share screen, or **Link password** in the broadcast settings, chooses how a link through the exchange server is protected:

- **Automatic** - the device makes the password and the share screen shows it as **Password**; **Generate new** makes a fresh one and the old one stops working.
- **My own** - you type the password yourself, from a simple word to a long phrase; a short one is easy to guess.
- **No password** - anyone who has the link can open the broadcast.

The link and the QR code never carry the password: tell it another way, by voice or in another messenger. Your own devices in **My devices** open the broadcast without asking, whichever option you chose.

## Send the link in advance

With an [exchange server](exchange-server.html) in **My devices**, **Link in advance** under **Start broadcast** makes a link, a QR code and a file for a broadcast you start later.

- **Choose** the kind of broadcast, how long the link works - 7 days, up to 30 - and its password, the same three options as above.
- **Up to five** links in advance exist at once; each one under the button has **Share** and **Revoke**.
- **The link works** from the moment you start that kind of broadcast through that server; the broadcast never starts by itself.
- **Starting another kind** of broadcast asks first: the link you handed out will not open it.

## How it reaches the listeners

- **On one Wi-Fi network** a listener connects to your device directly, with the lowest delay.
- **From another network**, through your [exchange server](exchange-server.html): when the device is signed in to a server in **My devices**, it announces the broadcast there and uploads it once, and the server passes the stream on to every listener, keeping only the last two seconds, so a slow listener skips ahead instead of falling behind. What the server sees of it is on the [exchange server](exchange-server.html) page; the picture and the sound are encrypted on your device.
- **Via Google Drive** a broadcast is only announced; the stream itself never goes through Drive, see [Files via Google Drive](folders-google-drive.html).

## StreamsPlayer

In StreamsPlayer the phone broadcasts its microphone or its camera from **Broadcast Control**, and the watch broadcasts its microphone from **Broadcast**. Listeners on your network reach the broadcast at the phone's address with the link or the QR code.

- With an exchange server added on the **Exchange server** screen, every broadcast of the phone is announced there from its start, with no switch to turn on. **Broadcast Control** names the server and the state of the broadcast there; without a server it says the broadcast is reachable on this network only. The server card says that the server's operator can see that a broadcast runs while the relay through the server runs; removing the server keeps broadcasts on your network.
- **Announce via Google Drive** is off until you turn it on. It writes a small announcement file to the hidden app folder of your own Google account while the broadcast runs and removes it when the broadcast stops; the sound and the picture never go through Drive.
- A guest account publishes and announces nothing.
- The server card carries **Learn more**, which opens this page.

## Step-by-step guides

- [Chromecast casting and live broadcast](../../documentation/player/casting-and-broadcast.html)
- [Listening through the watch and broadcasting from it](../../documentation/wear/watch-listening-and-broadcast.html)
- [The watch on your account](watch-exchange.html)

Back to the [portal start page](index.html).
