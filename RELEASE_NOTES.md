# v0.3.0 — Pairing that stays in sync, and sending from the phone's main screen

Update the phone and the computer together. Existing pairings are kept.

## Fixed: "Paired", but nothing could be sent

A device could keep showing **Paired** after the other side had lost or removed the pairing, and every send then failed. Now:

- Each app checks its paired devices while its window is open and shows **Pair again** when the other side no longer has the pairing.
- Unpairing on one device also removes the pairing on the other one, if it can be reached.
- Pairing is saved only after both screens have confirmed the same code. Answering "No" on either screen leaves no half-finished pairing behind.
- On Windows, the questions before unpairing and pairing did not wait for the answer; they do now.
- Devices are found again after their IP address changes, and several known addresses are tried at once.

## Android

- **Send files** next to a paired computer opens a file picker; sharing from another app is no longer the only way. The progress of a transfer is shown on the main screen and can be cancelled there or from the notification.
- Unpairing asks first.
- Sending works on a Wi-Fi network without internet access, and no longer goes through a system proxy.
- Pairing requests are shown on every screen of the app, and as a notification when the app is not on screen.
- "Not enough free space on the other device" now reaches the sender when the phone is the one that is full.
- Transfers that stop halfway are closed after 15 minutes without activity; files that already arrived are kept and listed.
- Files whose type Android's gallery does not accept are saved to Downloads instead of failing.
- A file that changes or becomes unreadable while it is being sent is reported by name.
- Notifications use a proper status-bar icon.

## Windows

- The notification band resizes to fit its content.
- The notification band could stay empty on the screen when it opened at the same moment as the main window.
- A new installation no longer starts with the message "The device certificate was renewed; pair your devices again."
- The firewall button repairs rules that blocked the app.
- The phone shows the device name set in **Settings** when the computer asks to pair.
- A paired device can only cancel or finish its own transfers.

## Known issues

- This version was tested with automated tests, including transfers in both directions between the Windows and Android code. It has not been tried on a physical phone yet.
- The camera and the document scanner have been tried on one phone model. The corrections made in v0.2.0 (a photo arriving upside down, and faint or missing text in Black & white) still need to be checked on a phone.
- Quotation marks, the long dash and the € and ₺ signs are left out of a scan's searchable text.
- On a blurry photo of ruled paper, the ruling stays visible in Black & white mode.

## Install

- **Windows:** run `Ekosistem_0.3.0_x64-setup.exe`, or use **Settings → Check for updates**. The app is not code-signed, so Windows SmartScreen may show a warning ("More info" → "Run anyway").
- **Android:** download `Ekosistem-0.3.0.apk` to the phone and open it, or use **⋮ → Check for updates**.

The source code is open under the MIT license: https://github.com/canerztk8/ekosistem
