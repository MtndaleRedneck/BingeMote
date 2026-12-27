## v1.23.0 - (date stamped at publish)

- The phone buttons now control whatever is playing on the PC, such as YouTube, Netflix or Spotify, whenever VLC isn't playing.
- Updated the parts the app is built with.

## v1.22.1 - (date stamped at publish)

- Keeps hosted playback controls tied to the current movie.

## v1.22.0 - (date stamped at publish)

Playback started from a phone now keeps its controls with that phone's app.

Pairs with BingeMote Android v1.28.0 - update both sides.

**Changed**
- New BingeMote icon for the window, tray and installer.

**Fixed**
- Controls from a finished or closed phone session are cleaned up instead of lingering.
- Subtitle requests are carried to the exact playback they were chosen for.

## v1.21.0 - (date stamped at publish)

**Added**
- A phone entry that can't connect now shows a Re-pair button: tap it for a fresh code, enter it in the app on that phone, and the new pairing replaces the old entry. Nothing changes until the phone pairs with the new code.

## v1.20.1 - (date stamped at publish)

- The Remove confirmation explains what happens to the phone and makes Cancel the default.

## v1.20.0 - (date stamped at publish)

**Changed**
- The helper window and its pop-ups match BingeMote's design.
- A VLC settings write that lost to a running VLC now retries when VLC closes.
- Canceling a pairing code while a phone is pairing can no longer leave a half-cleared state.

## v1.19.1 - (date stamped at publish)

- The Remove confirmation has rounded buttons and fits the app's design.
- Improved handling of mouse-button input and protected saved playback positions when they can't be read.
- Tightened checks on browser requests, and the helper now requires a verified checksum before installing an update.

## v1.19.0 - (date stamped at publish)

The pop-ups are sharp on scaled displays, and an update followed by opening BingeMote just works.

**Changed**
- Pop-ups no longer look blurry on scaled displays. They are smaller, show the BingeMote logo in the title bar, use standard Windows buttons, and put OK in the bottom-right corner.
- Opening BingeMote right after an update waits for the new copy to finish starting instead of saying an older copy is running.
- The update line now shows the download percentage, then an "Installing update" step before BingeMote closes and reopens.

## v1.18.0 - (date stamped at publish)

The orange buttons now have the soft shadow and press feel from BingeMote's design.

**Changed**
- The orange buttons lift with a soft shadow, shrink slightly with a darker tint when pressed, and settle back smoothly. One orange is used everywhere, including the volume pop-up.

## v1.17.0 - (date stamped at publish)

BingeMote's own pop-ups now match its dark look.

**Changed**
- The pop-ups for an older copy already running, a copy still closing, a failed start and a setup read failure use BingeMote's dark look instead of the plain Windows box, and come to the front.

## v1.16.0 - (date stamped at publish)

Playing a phone movie with VLC closed now waits longer for VLC to open and says why when it cannot start, and subtitles start off more reliably.

Pairs with BingeMote Android v1.24.0 - update both sides.

**Improved**
- The PC waits up to 20 seconds for VLC to open and answer, and tells the phone the reason if it does not.
- Phone-served movies start with subtitles off even when VLC is slow to open or the movie has only built-in subtitles.

## v1.15.3 - (date stamped at publish)

Playing a phone movie now opens VLC on the PC if it is closed, and a subtitle pick right after tapping play is no longer wiped.

Pairs with BingeMote Android v1.23.1 - update both sides.

**Fixed**
- Phone-served movies start VLC on the PC when it is not running.
- A subtitle pick in the first seconds of a phone-served movie stays.

## v1.15.2 - (date stamped at publish)

The Windows icon has rounder corners. The art is unchanged.

Pairs with BingeMote Android v1.23.0.

**Changed**
- Rounder corners on the desktop and installer icon.

## v1.15.1 - (date stamped at publish)

The desktop and installer icon now matches the phone's current BingeMote icon.

Pairs with BingeMote Android v1.23.0.

**Changed**
- Rebuilt the icon from the current artwork: the remote sits in its new place on the couch, matching the phone.

## v1.15.0 - December 3, 2026

Movies served from the phone now show the phone's saved name in VLC's title bar, and the phone can tell which item is playing without ever seeing the rest of the playlist.

Pairs with BingeMote Android v1.23.0 - update both sides.

**Changed**
- The play-stream hand-off passes the phone's saved file name to VLC, so the window title shows that name when the file has no embedded title of its own.
- The phone can now ask which item is playing and gets only an identifier for it, never the file path. The rest of the playlist and the media library stay on the PC.

## v1.13.0 - December 2, 2026

The PC now tells a connected phone when an update is waiting.

Pairs with BingeMote Android v1.21.0 - update both sides.

**Changed**
- The volume answer the phone already polls now also carries the waiting-update version, so the app can show its update note. No extra traffic, nothing to set up.

## v1.12.0 - December 1, 2026

This update resets pairings made by older app versions, and re-pairing is built into the phone list.

Pairs with BingeMote Android v1.20.0 - update both sides.

**Changed**
- Re-pairing a phone that the update knocked out replaces its old entry, whatever its name is. The phone keeps its spot in the list; you never get a duplicate entry or a "too many phones" error because of a dead one.
- A phone entry that can no longer connect shows a "New code" button. Tap it, enter the code in the app on that phone, done.
- The remove-a-phone confirmation is now one line.

**Re-pairing required**
- Every pairing made by app version 1.9.x or earlier stops working with this update and must be paired again. Pairings made by 1.10.x or 1.11.x before the pairing-key feature may also be marked for re-pairing if their last-use record is missing or unreadable. Use "New code" in the phone list.

## v1.11.0 - December 1, 2026

The helper now talks to your phone over an encrypted, pinned connection, and your VLC setup is kept safe across updates and untidy shutdowns.

Pairs with BingeMote Android v1.19.0 - update both sides.

**Changed**
- BingeMote no longer asks you to mark your Wi-Fi as Private and never changes your Windows network type. Setup adds firewall rules that let your phone connect, limited to your own subnet on some networks. VLC's web port now listens on this PC only, and the phone controls VLC through BingeMote over the pinned encrypted channel. Movies held on your phone are also sent encrypted. Your phone and PC must be on the same Wi-Fi; some guest or hotel Wi-Fi blocks device-to-device traffic and nothing here can change that.
- VLC's own firewall rules are no longer needed: VLC listens on this PC only, so setup creates none and removes the ones earlier BingeMote versions added. If you install VLC or move it after setup, no firewall step is needed.

## v1.9.1 - November 26, 2026

The "This is my home Wi-Fi" fix now shows up.

**Fixed**
- When Windows marks your Wi-Fi as public, BingeMote now notices and shows the "This is my home Wi-Fi" notice to switch it to private. Before, the check failed quietly, so the notice never appeared.

## v1.9.0 - November 24, 2026

Modernized foundations and reliability fixes for pairing, Wi-Fi permissions, and the dark look.

**Improved**
- Rebuilt on .NET 10 (the old target was out of support).
- Buttons and dialogs now match the phone app's dark palette and orange accent.
- The home-Wi-Fi permission check repairs an overly broad legacy entry by itself instead of failing pairing.

**Fixed**
- Wi-Fi permission validation accepts Windows line endings, which could fail the reservation check on real machines.
- Movies folder setting stays in step with the phone when it changes on either side.

## v1.8.0 - November 24, 2026

Phone-controlled subtitles for the movie that's playing, simpler phone pairing, and dark title bars.

**Added**
- Subtitles: load same-folder SRT files for the playing movie from the phone (with Android 1.13.0); Off and loaded-track controls stay available ([4d988e5](https://github.com/MtndaleRedneck/BingeMote/commit/4d988e54ad786d99238f8528543f58cc684b1a71))
- Pairing: new phones pair with a 4-digit code that never expires, created only from the Pair button ([c140601](https://github.com/MtndaleRedneck/BingeMote/commit/c1406010aaa9dc80b53c7bdfddfeac283503e6ed))

**Fixed**
- Dark title bars on BingeMote's own dialogs ([dfafde8](https://github.com/MtndaleRedneck/BingeMote/commit/dfafde84451e8ad736fa7a56faadb1de504d0c2b))
- Tray balloon and blocked-input notice fixes ([e8bf522](https://github.com/MtndaleRedneck/BingeMote/commit/e8bf5225c70ea993882331cc9e5704a74d48a61e), [2ed9511](https://github.com/MtndaleRedneck/BingeMote/commit/2ed95118edb53730e1e7d42e12caa6238c43d3b6))

## v1.7.14

- The Remove phone, notice and Wi-Fi dialogs now request dark title bars to match their dark contents.

## v1.7.3

- Smaller, sharper volume display with a subtle rounded pill and a clearer mute icon.

## v1.7.2

- While a video is loaded in VLC and VLC isn't minimized, the laptop stays awake - a paused movie no longer lets it fall asleep and lock. The screen can still turn off on its own, and closing the lid, the power button or Start > Sleep still sleeps it
- When the screen is off, the first press of any button on the phone only brings the screen back - the press itself does nothing, so nothing fires blind. The next press works as usual
- The keep-awake part can be turned off from the phone

## v1.7.1

- Updated app icon: the remote now sits on the couch.

## v1.7.0

- Sets up VLC's web remote by itself: the PC picks the password, writes VLC's settings (or finishes the moment VLC closes), and shares it with the phone at pairing
- Remembers each movie's place on disk and resumes it for movies started from the phone
- Held buttons let go if the phone's live connection goes quiet for 8 seconds - no stuck keys
- VLC's web remote listens behind its password, with its own Private-networks-only firewall rule
- Reports what firewall rules exist for VLC in Feedback (a list only, nothing changes)
- The VLC settings write retries on its own when VLC was open during setup

## v1.6.0

- Mouse input from the phone answers right away, with no more stutter on busy moves
- Quitting from the tray keeps it off until you open it again or restart the PC
- Off stays off when BingeMote is disabled in Windows Startup apps
- The pair screen asks for the phone's name first, greys Pair until it's typed, and says when a code has expired
- A movie tapped twice opens once, and a movie that won't start tells the phone
- Update downloads that stall now stop and let you try again instead of sitting on Downloading forever
- Updates can no longer be interrupted by the background restart check
- Writes VLC's web-remote settings for the phone, when the phone's setup asks
- The Feedback preview trims very long messages and always shows the version details that go with it

## v1.5.2

- New rounded look for the BingeMote window
- Restarts itself after a crash, and checks every few minutes that it is still running
- Quitting from the tray stays quit until you open it again
- More exact mouse moves from the phone
- Uninstalling removes the background restart task

## v1.5.1

- The phone can browse this PC's folders to pick the Movies folder - no VLC needed
- Pairing reads better at larger text sizes: bordered name box, note never clips
- Remove buttons fit their text - no more clipped labels
- Feedback & bugs: buttons fit their text, and the message box scrollbar goes dark
- Updates line keeps the version clear of the label at larger text sizes

## v1.5.0

- New squircle program icon, and Windows picks it up right after an update - no sign-out needed
- Updates install themselves now: one click, one Windows permission prompt, and BingeMote reopens on its own
- Update results get their own line in the window, and the window reads better at larger text sizes
- Closing the window just tucks it into the tray - no more balloon tip
- Updating from 1.4.0? This one still shows the setup screens - every update after is one click
- An update puts the desktop shortcut back if you removed it

## v1.4.0

- The Public Wi-Fi warning now sits in the window until fixed, re-checks every 30 seconds, and a home network is never buried by Not now
- Pairing is clearer: a first-run pointer to the phone app, tighter buttons, plainer code wording
- Updates: one click downloads the update and opens it - Windows still asks for permission
- Sharper program icon at the largest icon sizes

## v1.3.1

- New-look window: smaller, rounded, follows Windows dark mode
- Feedback & bugs: send a note straight from the window
- Updates section with a Check for updates button
- The movies folder is set only from the phone app's Settings
- New program icon

## v1.3.0

- The window lists your paired phones by name: remove one or all, and pair a new phone by typing its name and tapping Pair
- The tray menu is now just Show and Quit - pairing lives in the window
- If Windows treats your Wi-Fi as "Public" (which blocks the phone), a popup offers to mark it Private in one click, open Settings, or not ask again for that Wi-Fi
- Already-paired phones show as "Phone 1", "Phone 2" and so on

## v1.2.0

**BingeMote-PC** (the installer) installs it with a Start menu entry and an optional desktop shortcut. Once installed, the program is just called **BingeMote** - window, tray, Start menu, everything.

- Setup stops springing an admin prompt on first run: the installer asks for Windows permission once, during install, and adds the firewall rule itself. Uninstalling removes the rule too
- New name: the old "BingeMote Helper" is now just **BingeMote** - window, tray, Start menu and installer.
- Friendlier setup messages, and the Wi-Fi help now says plainly what to click when Windows calls your home network Public
- When BingeMote starts VLC for you, VLC's remote-control port listens only on the address your phone used - not on every network
- Pair more than one phone: each phone pairs with its own code, and pairing can be reset to forget every phone (in 1.2.0 these lived in the tray menu; from 1.3.0 they are in the window)
- The status window refreshes every second while it is open - a pairing code shows the moment it exists - and sleeps while tucked in the tray
- Movies without VLC running: BingeMote lists the folder and starts the movie in VLC itself

- The window is now a small settings app: status, the movies folder with the usual Windows folder picker, pairing controls, and Quit - and it follows Windows dark/light mode
- Opening the helper while it is already running brings its window up instead of doing nothing
- From 1.0.0 or 1.0.1: quit the old copy by hand first (right-click its tray icon, Quit)
- Pairing can be reset: forgets the phone and shows a fresh code
- Keeps a small log file (%LocalAppData%\BingeMoteHelper\helper.log) to help with setup problems

## v1.0.1

- The helper checks for updates too and tells you from the tray when a new version is out. Nothing installs without your OK.

## First release

- Listens for the paired phone and plays back mouse, scroll, zoom, keys and typing
- Windows system volume and mute
- One-time pairing code, Private-networks-only firewall rule, starts with Windows in the tray
