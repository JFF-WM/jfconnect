# jfconnect

Native Kotlin + Jetpack Compose client for the jfremote server, a remote control for the jff compositor.
No WebView, no HTML. It talks to the server's `/ws` websocket and to a few JSON routes.

<img width="300" height="600" alt="Screenshot_2026-12-26-04-42-14-610_app jfconnect" src="https://github.com/user-attachments/assets/4e435ec7-71f9-4bbf-9c19-fa9845a8230b" />


## Setup

1. On the PC, run the jfremote server (it serves https; the app no longer speaks plain http).
2. Open this folder in Android Studio (it creates the Gradle wrapper jar and `local.properties`), run on the phone.
3. On the PC run `python jfremote.py pair`: it shows a QR code that works once, for 2 minutes.
4. Settings screen: **Scan the pairing QR** (or paste the pairing link the PC prints). The phone gets its
   own token and remembers the PC's certificate fingerprint; it reconnects by itself from then on.
   Only a new install, or a phone revoked with `python jfremote.py revoke`, has to pair again.

The phone must be inside `local_network_range` from the ini. The app trusts only the certificate the QR
named, so a fake server on the network cannot take its place. A phone paired with `--view-only` can see
the windows but cannot control the PC. Windows of apps listed in `private_apps` show as a "Private
window" card, without picture or title. Scanning uses Google's code scanner (Play services).

## The remote screen

The switch in the bottom bar picks one of two layouts, and the app remembers it.

- **Air**: the phone points, and the screen is a mouse for the thumb. Click, Right, and a wheel: drag it to
  scroll, tap it for a middle click. The body scrolls too (a tap on it clicks). The PC's volume is at the
  side, because the phone's volume keys click in this mode. The pointer stands still while a finger is on
  the mouse.
- **Touch**: a touchpad with a strip that scrolls with one finger, and Click, Middle and Right along its edge.

Both have Back, Forward, Enter, Full and Drag, and the bar with the keyboard, voice typing and **More**
(arrows, page keys, volume, Cast screen, PC menu, closing the PC's window). The top row shows the window in
front (tap it for every window), Overview and Settings. The icons are Tabler Icons (MIT, `assets/licenses`).

## Colours

The app takes its colours from the `theme { }` block of the PC's jff config: jfremote reads it and sends
it on every connect, and again when you save the file. It is remembered, so the app opens in them too.
Without the block (or with an older jfremote) the app has the same colours built in (`Theme.kt`).
Settings → Theme picks Same as the PC (its `mode`), Dark, Light or Same as the phone. View mode and
Gaming Mode are always dark. The font is Sora (SIL Open Font License, `assets/licenses`).

## Gestures

- one finger: move the pointer; short tap: left click
- two fingers: scroll (`scroll_speed` wheel notches per move; Settings can invert it)
- three finger tap: right click
- arrows, Up/Down/Left/Right repeat while held
- phone volume keys change the PC volume while the remote screen is open

Differences: a tap only clicks if the finger barely moved; typed symbols such as `!` or `?` now send Shift
(the web UI sent the bare key); Left/Right repeat like Up/Down.

## Not verified

Written without an Android SDK: nothing here was compiled or run. Most likely places to need a fix:
the touchpad loop (`Touchpad.kt`), the hidden keyboard field (`RemoteScreen.kt`, Backspace relies on a
sentinel character), SVG rendering of `menu.svg` through Coil, and on the server `before_websocket` +
`abort(401)` (Quart 0.18.4).

## Typing and voice typing

The keyboard button opens the phone's keyboard, and everything typed or dictated (the microphone key
of Gboard and others) goes to the focused window on the PC. Letters and symbols with a key on a US
layout are sent as key presses. Anything else, such as accents (ã, é, ç) or emoji, is sent with the
server's `type_text` command, which pastes it: it puts the text on the PC clipboard, presses Ctrl+V
(Ctrl+Shift+V in a terminal) and puts the old clipboard text back. The server must be updated and
restarted for that. While you dictate, the interim words are typed as they come and corrected with
Backspace when the final text arrives.

## Send to PC (share sheet)

jfconnect shows up as **Send to PC** in Android's share sheet: take a screenshot (or open a photo, a PDF,
any file), tap Share, pick Send to PC. A small card shows the progress over the app you came from and
closes by itself. Several files at once work too. Text and links go to the PC clipboard instead.

Where the files land is chosen in Settings, **Folder on the PC for files you send**. Empty uses the
server's default (`upload_dir` of `jfremote.ini`, else `~/Downloads`); a relative path is inside the PC's
home folder, and the folder is created when missing. A file never replaces one with the same name
(`shot.png` becomes `shot (1).png`). Files up to 11 MB. The Commands screen's upload button uses the
same folder. The server has to be updated and restarted.

## Notifications on the PC

jfconnect sends the phone's notifications to the PC, where jfremote shows them on the desktop (it uses `notify-send`). It is a notification listener service: Android starts it by itself and keeps it running, the app does not have to be open. Every time the app opens it checks what the forwarder cannot work without, and asks until it is there: that jfconnect may show notifications (Android 13+ has a system dialog; where it does not show, a dialog opens the app's notification settings) and the notification access (only the user can switch that on, so a dialog opens that screen). These dialogs cannot be dismissed; the way out is **Turn this feature off** (the same switch as in Settings). Running in the background (no battery restriction) is asked once per start of the app. In that list, switch jfconnect on (on a sideloaded install Android may call it restricted: app settings, three dots, Allow restricted settings).

Each one shows the sender's photo, or the app's icon when there is none, and the photo in the message when the app puts it in the notification (some only write "Photo"). jfremote keeps these pictures for 7 days, for the notification history of the PC.

What is sent is what interrupts you: notifications that make a sound or pop up. Silent ones, ongoing ones (music, downloads, running services), group summaries, ones an app keeps local to the phone or hides on the lock screen, and jfconnect's own stay on the phone. The same text posted again (a progress counter) is sent once. A PC that is off or out of reach just misses it, nothing is queued.

To turn it off, switch **Show this phone's notifications on the PC** off in Settings (it applies at once). The PC can refuse them too: `phone_notifications = false` in jfremote's ini. **Send a test notification to the PC** in Settings checks the whole path. While it is on, jfconnect shows a small silent notification ("Sending this phone's notifications to the PC") in the status bar: the service runs in the foreground, which also keeps phones that stop background apps (Xiaomi, Huawei...) from killing it. Switching the option off removes it. Dismissing a notification on the phone does not close it on the PC.

## Air mouse

Pick **Air** at the bottom of the remote screen and point the top edge of the phone at the PC screen: turning
it moves the pointer sideways, tipping it moves it up and down. While it is on, the volume keys click
(up = left, down = right) and a finger on the touch area freezes the pointer, so tapping does not shake
the cursor. The switch is remembered until you turn it off. While it is on, one finger dragging up or down on the touch area scrolls (a tap still clicks). Sensitivity is in Settings. It uses the same `move_cursor` / `get_cursor_position` commands as the touch area.

## Notes

The notes button of the remote screen shows the notes of jfshell's Notes plugin: what reminds next with its
countdown, the list to tick, and every note as a tile. **What's on your mind?** at the bottom becomes a task or
a note. All of it works without the PC: the phone keeps its own copy, and sends what changed when the PC is
back. A text changed on both sides is merged by line, or both versions stay. The PC tells the app about its own
changes while it is connected. It needs a jfremote with `/api/notes/sync` and a jfshell whose notes have uids.
The phone does not remind you by itself yet, and a note over 20,000 letters can only be read.

## Bluetooth connection

Settings → "Connection to the PC" → Bluetooth reaches the PC over a Bluetooth link instead of its IP address (no shared Wi-Fi needed). The app keeps speaking https/wss to a small bridge on the phone itself (`127.0.0.1`), which pipes each connection over its own Bluetooth serial link (RFCOMM) to jfremote. TLS runs end to end through it and the app still trusts only the pinned certificate, so the pairing code, the token and everything else work as on the network.

1. Pair the PC with the phone in Android's Bluetooth settings (and accept it on the PC).
2. Put `bluetooth = true` in jfremote's ini and restart it, then run `python jfremote.py pair`: the QR carries the PC's Bluetooth address.
3. In Settings choose Bluetooth, allow the Bluetooth permission (Android 12 and later asks for "Nearby devices"), pick the PC and scan the QR.

Slower than Wi-Fi (about 1-2 Mbit/s): the touchpad, keys and commands are fine, window thumbnails and file sends take longer. Every connection of the app is its own Bluetooth link. A failed link is reported with its reason (Bluetooth off, PC not paired, jfremote not running with Bluetooth on) instead of a TLS error.

## Monitor scale

Settings → "Scale the PC's monitors while connected" draws every monitor of the PC at the scale you
pick (0.5 to 4, in steps of 0.25), which is handy to read the PC from the couch. The app asks for it
every time it connects (`set_output_scale`), and the server puts the monitors back at their normal
scale when the app is closed, goes to the background or loses the connection. Share-sheet visits do
not change the scale. The server needs a jff with the `output-scale` command, see jfremote's README.

## Hide the PC's panels

Settings → "Hide the PC's panels while connected" hides every bar, dock and launcher of the PC (jff's
`layer-all hide`) so the windows use the room they held. The app asks for it every time it connects
(`set_hide_layers`), and the server brings the panels back (`layer-all unhide`) when the app is closed,
goes to the background or loses the connection. Share-sheet visits do not hide anything. The server
needs a jff with the `layer-all` command, see jfremote's README.

## Monitors

Menu → Monitors lists every monitor jff knows and lets you switch each one on or off (jff's
`output on|off|toggle`), or keep just one with "Only this". It is for watching something from the
couch on a multi monitor desk. The choice lasts until jff reloads its config, and jff always keeps
one monitor lit. The server needs the jff build that has the `output` command and offers
`GET /api/monitors` and `POST /api/monitors/<name>/<on|off|toggle>`.

## Windows

The windows icon at the top of the remote screen opens every window on the PC as a thumbnail. Scroll
the grid, tap a card and that window gets the focus (jff switches workspace if it is on another one,
and a minimized window comes back); the app returns to the remote. The pictures are live: the server
asks jff for a `window-thumbnail` of each card on screen a few times a second (`LIVE_FPS` in
`WindowsScreen.kt`, 6 by default), a window that stops changing is looked at twice a second, and
cards scrolled out of sight are not drawn. Nothing is asked of jff while the screen is closed or the
app is in the background. The server offers `/ws/windows` (list and pictures) and
`POST /api/windows/<id>/focus`.

**Gaming Mode.** *Play* on a window card opens that window full screen in landscape, as a
video stream: jff's `window-stream` (GPU VAAPI, x264 as the fallback), relayed by jfremote's
`/ws/game/<id>` and decoded with `MediaCodec` in low-latency mode onto a `SurfaceView` (1080p at 60
fps and about 10 Mbit/s unless Settings says otherwise). The on-screen pad and any gamepad attached to the
phone go to the PC as a virtual gamepad. It vibrates with the game: the attached gamepad when it has motors, else the phone (Settings has a switch). Touching the picture touches the window on the PC at the same spot (`window_pointer`): the pointer follows the finger, a short tap clicks there, two fingers scroll, a short two-finger tap right-clicks (the *Touch on/off* button in the top bar switches this). With a jfremote that does not have `/ws/game` yet, the window
is shown as the slower JPEG pictures of the windows screen.

**Picture.** Settings → *Picture in Gaming Mode* has the size (720p, 1080p, 1440p or the screen's own), the
frames a second the phone's screen can show (90, 120, 144) and the bitrate, which otherwise follows from the
two. A monitor made for the phone gets the same size and rate, so the game draws that many frames.

**Stats.** The *Stats* button of the top bar shows, once a second: the video format, whether it is HDR, its size
and what on the PC encodes it; the frames that were shown, the screen's rate and the bitrate; the round trip to
the PC, the time the phone takes to decode a frame, and how much later than the quickest one the slowest frame
came; and how the sound comes. A picture that stands still sends no frames, so a low number there is no fault.

**Mouse and keyboard.** Plugged into the phone or paired with it, they are the PC's. The mouse points at the
picture with Android's own pointer; when the game takes hold of the PC's pointer (to turn the view), the mouse
turns the view until the game lets go of it. That needs a jff and a jfremote that tell, with older ones it turns
the view in *Touch: camera*. Ctrl+Alt+Shift+Z swaps the two when a game gets it wrong. Keys go by their place on
the keyboard, the PC's layout decides what they type. Android keeps some for itself: its Windows/Cmd key
shortcuts, Alt+Tab, the volume keys.

**Bad Wi-Fi.** The video comes over UDP (`UdpVideo.kt`, `FrameAssembler.kt`), encrypted, to the same port as all
else. Spare packets stand in for the ones that get lost, more of them the more that is; what they cannot repair is
asked for again, and after a tenth of a second a keyframe is asked for and the picture goes on from there. Where UDP does not get
through, over Bluetooth and with an older jfremote, it comes over the websocket.

**Cursor.** The video of a window has no cursor in it. jfremote sends the PC's as a picture when it changes, and
the phone draws it: where the finger is in *Touch: pointer*, for three seconds after it was lifted, or as
Android's own pointer with a mouse. While the game shows none, or holds the pointer, there is none here either.

**Controllers.** One that has no axes for the D-pad, L2 and R2 and sends them as buttons works too, and so does
one whose Select and Start are Android's Back and Menu. A trigger that has both goes by its axis.
Up to four play together, each with a gamepad of its own on the PC: the first one used is player 1, the next
player 2, and a message says so. Who plays on the on-screen pad is a player too. It hides when a controller is used
first, and putting it away makes a controller that is left alone player 1. With several phones the PC gives out the
numbers over all of them. The PC's gamepad of a player goes away with
their controller and comes back with it.
The gyro (Android 12 and newer) and the touchpad go along, two fingers and its click. The PC then has a virtual
PlayStation controller for that player, with its button names in games; jfremote's README says what it needs, and
Settings has a switch. Without a mouse the pointer is captured for it, which is how Android tells where the
fingers are.

**Sound.** It comes as Opus, 160 kbit/s for stereo. Settings → *Sound in Gaming Mode* has 5.1 and 7.1 too, for
games from the library: jfremote gives the game a surround output of its own, and Android plays the channels on
what is connected (spatial audio headphones, a TV) or mixes them down. An older jfremote sends stereo PCM.

**Video format.** The app asks for H.265 or AV1 when the phone decodes it in hardware, and gets it when the
PC's graphics card can encode it, with a jff and a jfremote new enough. Anything else is H.264, also when a
decoder turns out not to work. Settings → *Video in Gaming Mode* picks one.

**HDR.** With Settings → *HDR in Gaming Mode* (only there on a phone that shows HDR10 and decodes it in
hardware) a game from the library gets a monitor on the PC that is HDR, as bright as the phone's screen, and
comes as 10-bit H.265 or AV1. The game has to support HDR and have it on in its own settings. If the PC can't
do it, or the phone's decoder fails, it is SDR as before. A Steam that is already running does not hand the
game what it needs, see jfremote's README for the launch options.

**On-screen pad.** With *Touch: sticks* the left stick is wherever the thumb lands on the left side, and
dragging on the right side is the right stick. Tap a side twice and hold for L3 or R3. A thumb that holds
L1, L2, R1 or R2 can slide off it and move the stick of its side while the button stays down, to aim while
shooting. The other touch modes keep the pad's buttons and a left stick in its corner. *Hide Pad* gives the
whole screen to the touch mode.

**Games.** Menu → *Games* lists the games installed on the PC, from Steam, Heroic, Lutris, Bottles, Faugus,
the Epic launcher and the applications menu, the running and last played ones first. Tap one and jfremote
starts it on a virtual monitor in the shape of the phone, and Gaming Mode shows its window in front: the
launcher first, then the game. The PC's own screen stays free. Leaving freezes the game (Settings has the
switch), and tapping it again continues it. Touching starts as *Touch: pointer*, for the launcher and the
menus; switch to *Touch: sticks* (or *camera*) in the game. It needs the menu permission, a jfremote with `/ws/play` and a
jff with `open-on`.

**Direct touch.** *Touch: direct*, in Gaming Mode's touch button and in View mode's bar, sends your
fingers to the window as real touches instead of moving the pointer: smooth two-finger scrolling, pinch,
and the app on the PC decides what is a tap, a drag or a long press. View mode remembers the choice. An
app gets at most two fingers, three belong to jff (sideways switches workspace, up opens the overview,
down closes it). There is no right click, and an app without touch support only gets the first finger, as
a mouse: use *Touch: mouse* (*Touch: pointer* in Gaming Mode) for those. *Pen* keeps drawing with the
mouse button. The button only shows when jfremote and jff support it (`ext_virtual_touch_v1`).

*Screen: PC / phone* in the top bar gives the game a screen of its own, fullscreen and in the shape of the
phone, and leaves the PC's monitor free. It is off until you switch it on, and remembered for each game. The
game changes resolution when it goes and comes back. *Touch: camera* needs a game that locks the pointer
there, because the PC's mouse stays on the real monitors; a gamepad always works.

**To phone.** *To phone* on a window card takes the window off the PC's screen and gives it one of its
own, the size and shape of the phone, with real touch: the PC is free for somebody else meanwhile. It goes
back to its monitor when you leave (or a few seconds after the connection is lost). The PC still has one
pointer and one keyboard focus, so touching here moves them. The text size is `PHONE_SCALE` in
`ViewModeScreen.kt`. It needs a jfremote with `phone_screen.py`, and is sharpest with a jff whose
`output-scale` works on virtual monitors.

**Auto-play.** *Auto* on a window card remembers the window (its app id and title, and the id it has
now), and from then on a window like it opens in Gaming Mode by itself the moment it starts on the PC,
while the app is open. Windows that are already open when the app starts, or when *Auto* is first
switched on, are left alone, and each window opens Gaming Mode once: leaving it does not bring you back.
Nothing happens while Gaming Mode or View mode is already open. The app watches the window list over a
socket of its own, without pictures, only while it is on screen and at least one window is marked.
Marked windows are listed (and can be removed) in Settings → *Auto-play windows*. A window whose title
keeps changing is only recognised while its app id and title still match what was saved.

## Dragging windows

The remote screen has a **Drag** key. Switched on, the PC gets the modifier key and the
left mouse button held down (jff `hold-key` and `click-hold`), so moving the pointer with the touch
area (or the air mouse) carries the window under it, like holding Super and dragging with a mouse.
Switch it off to drop the window. Taps do not click while it is on.

Settings → "Key held to drag windows" picks the modifier (Super, Alt, Ctrl or Shift); it has to be
the key your jff config uses for moving windows. The keys are let go when you switch off, leave the
remote screen, close the app or lose the connection, and the server lets go by itself when the
pointer has not moved for 30 seconds.
