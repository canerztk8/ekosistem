# v0.2.0 — Camera, document scanner and sending from File Explorer

Update the phone and the computer together. Pairing with a device that still runs v0.1.0 is refused with the message "The other device runs an older Ekosistem; update it to pair".

## Android

- **Receive in the background** (⋮ menu, off by default): the computer can send files to the phone at any time, even with the screen off. A persistent notification shows that the phone is listening, and listening starts again after a restart or an app update. On first use the app walks through the phone settings that keep it running. The screen and Wi-Fi are kept awake only during a transfer. When a file or text arrives while the app is not on screen, a notification with a sound says what arrived and from which device.
- **Camera:** take a photo, confirm it, and it is sent straight to the computer. The photo is not stored on the phone. **Flip camera** switches between the back and front camera.
- **Scan document:** scan pages with a live edge outline, drag the corners, rotate, and choose Original, Magic color, Grayscale, Black & white, Lighten or Sepia. Pages can be imported from the gallery, and several pages go into one document. The result is saved as a **searchable PDF** in **My scans**, where it can be opened, shared, renamed, deleted or sent to the computer.
- Text recognition runs on the phone and offline. The recognized text is added to the PDF as a searchable layer and is shown with the scan. Because the text-recognition models are included in the app, the APK is about 80 MB.
- **Send text:** type or paste text or a link at the top of the app and choose the computer. You can also select text in any app and choose **Ekosistem** from the selection menu; the text lands on the computer's clipboard.
- When text that contains a web link arrives, the phone offers **Open link**.
- A second send cannot be started while a transfer is still running; the app says so instead of failing.

## Windows

- **Send from File Explorer:** right-click files → **Send with Ekosistem** (on Windows 11, under **Show more options**), **Send to → Ekosistem**, or the tray icon's **Send files…**. The files open in the Ekosistem window ready to send. The entries can be turned off in **Settings** and are removed when the app is uninstalled.
- **Or send text or a link:** type or paste text and click **Send text** next to the phone.
- When text arrives from the phone, the notification shows a short preview and, if the text contains a web link, an **Open link** button.
- **Settings → Ask before every transfer** is on by default: the computer asks before each incoming transfer. Turn it off to receive from paired devices without confirmation.
- The app no longer keeps its interface engine running while it waits in the tray. After a notification has been shown and the window is closed, only the small background process remains.

## Pairing and security

- Pairing shows a **6-digit verification code on both devices**. Pair only if the two codes match. The code is derived from a key exchange between the devices, so a device impersonating the other side on the same network cannot show the same code. The pairing secret is never sent over the network.
- Every connection is pinned to the certificate recorded at pairing; a changed certificate is rejected.
- A transfer is refused unless the receiving device has enough free space. The sender sees "Not enough free space on the other device".
- At most three pairing attempts can be started from one device within ten minutes. Six wrong codes within ten minutes block further attempts from that device until the ten minutes are over.
- Incomplete files are written as `.ekosistem-part` and renamed only when they are complete.
- Windows: the firewall permission is limited to Private and Domain networks. On a network marked Public the app explains this and stays unreachable; mark the Wi-Fi as Private to use it.

## Fixes

- If the connection drops during a transfer of several files, the files that already arrived are kept and listed.
- Error messages now name the file that could not be sent or read.
- A damaged settings, pairing or certificate file no longer stops the app from starting. If the certificate had to be renewed, the app says so and the devices must be paired again.

## Known issues

- The camera and the document scanner have been tried on one phone model. The latest corrections (a photo arriving upside down, and faint or missing text in Black & white) still need to be checked on a phone.
- Quotation marks, the long dash and the € and ₺ signs are left out of a scan's searchable text.
- On a blurry photo of ruled paper, the ruling stays visible in Black & white mode.

## Install

- **Windows:** run `Ekosistem_0.2.0_x64-setup.exe`, or use **Settings → Check for updates** in v0.1.0. The app is not code-signed, so Windows SmartScreen may show a warning ("More info" → "Run anyway").
- **Android:** download `Ekosistem-0.2.0.apk` to the phone and open it, or use **⋮ → Check for updates**. If a device is no longer listed as paired after the update, pair the two devices again.

The source code is open under the MIT license: https://github.com/canerztk8/ekosistem
