## v1.31.1 - (date stamped at publish)

- Smaller download.

## v1.31.0 - (date stamped at publish)

- New setting: pause the movie when your phone rings. It needs the phone permission.
- New setting: keep your phone screen on.

## v1.30.0 - (date stamped at publish)

- Play, pause and skip now work with whatever is playing on your PC, not just VLC. Needs BingeMote PC 1.23.0.

## v1.29.0 - (date stamped at publish)

- A two-finger tap now right-clicks even if your fingers move a little.
- Updated the parts the app is built with.

## v1.28.2 - (date stamped at publish)

- Fixed blank playback notifications when there is nothing to control.
- With BingeMote PC 1.22.1 or later, playback uses one card. It comes back if swiped away while a movie is playing, and tapping it reopens the app.

## v1.28.1 - (date stamped at publish)

- Playback controls stay available after you swipe the app away while a movie from your phone keeps playing on your PC. The serving-only message no longer replaces them.

## v1.28.0 - (date stamped at publish)

Playback controls now stay with the app that started the movie, and BingeMote gets its new icon.

Pairs with BingeMote PC v1.22.0 - update both sides.

**Fixed**
- Starting a movie from BingeMote no longer brings up a second set of controls from another app, and the playing title stays the one BingeMote shows.
- Leaving the phone app or closing the PC app no longer leaves a stale controls card behind.
- A subtitle pick is carried to the exact playback it was chosen for.

**Changed**
- New BingeMote icon.
- The pairing tip on Your PC sits in its own card below Pair again.
- The playback controls card in the notification shade starts on for new setups; a saved choice is kept.

## v1.27.0 - (date stamped at publish)

This update makes pairing and reconnecting clearer.

**Added**
- A phone that can no longer connect shows "Needs re-pairing" with a Pair again button that keeps your settings until the new pairing is saved.

**Improved**
- The phone waits for the PC to answer before showing Connected.
- Settings puts Accent color first in Look & feel. Buttons still flash when tapped, but there's no separate switch for it.

**Fixed**
- Movie and subtitle choices from an old pairing no longer carry over to a new one.
- Reconnecting after a PC change is more reliable.

## v1.26.0 - (date stamped at publish)

- The playback controls card no longer shows twice in the notification shade when you leave and come back while a movie is playing.

## v1.25.4 - (date stamped at publish)

- The app reconnects more reliably after a PC or network change, and tells you when you actually need to pair again.
- The update pop-up no longer offers to skip a version.

## v1.25.3 - (date stamped at publish)

The PC / Phone switch at the top of Movies now shows a solid color on the side that is off, and gives a small vibration when you flip it.

## v1.25.2 - (date stamped at publish)

Dialogs, text fields, error text and tiles now match the shared design: rounded dialogs with an accent Update button, rounded text fields, a softer red for error text, and raised tiles.

## v1.25.1 - (date stamped at publish)

Text and label colors now match the shared design standard: secondary text is a touch lighter, and the labels on colored buttons and the selected Movies tab use the same dark ink on every accent color.

## v1.25.0 - (date stamped at publish)

Tapping a movie now shows a small spinner on it right away, so you know it is working.

Pairs with BingeMote PC v1.19.0 - update both sides.

**Improved**
- The movie you tapped shows a spinner while the PC opens VLC and starts the movie, then the app returns to its main screen. Other taps are ignored until then.

## v1.24.0 - (date stamped at publish)

When a movie from your phone will not start, the app now shows the PC's real reason instead of a generic message.

Pairs with BingeMote PC v1.16.0 - update both sides.

**Improved**
- The PC's reason is shown when it cannot start the stream, including when the PC app is too old to open VLC for you.
- The phone waits longer for the PC to start the stream.
- The shade control bar stays up while a movie is served from the phone, and comes back if it was swiped away.

## v1.23.1 - December 6, 2026

Movies played from your phone wait longer for the PC to start streaming instead of giving up early.

Pairs with BingeMote PC v1.15.3 - update both sides.

**Fixed** (needs the PC update installed too)
- Phone-served movies no longer fail when the PC is slow to start the stream.

## v1.23.0 - December 3, 2026

Movies played from your phone start cleanly: a subtitle pick in the first seconds survives, the title stays put, and the shade bar no longer vanishes while the player opens.

Pairs with BingeMote PC v1.15.0 - update both sides.

**Fixed** (needs the PC update installed too)
- Phone-served movies: picking subtitles right after tapping play no longer gets wiped as the stream starts.
- The now-playing card and shade bar show the movie's saved name from the start instead of a changing relay title (one connected phone).
- The shade bar no longer disappears while VLC opens the stream, and it re-syncs once the hand-off finishes.
- VLC's window title shows the phone's saved name for the file (a file's own embedded title still wins when it has one).

## v1.22.4 - (date stamped at publish)

The status-bar notification icon now has smooth, rounded signal arcs and a bigger, optically centered play button.

**Changed**
- The notification icon uses even, round-ended signal arcs, a larger play button that reaches the corners of the pill, and a play button shifted slightly right so it looks centered.

## v1.22.3 - (date stamped at publish)

The status-bar notification icon now has three signal waves, a larger pill and a larger, centered play button.

**Changed**
- The notification icon has a third wave, a bigger pill sitting lower, and a bigger play button.

## v1.22.2 - (date stamped at publish)

The status-bar notification icon is now a wireless play button, a bit bigger and perfectly centered.

**Changed**
- The notification icon is a simplified wireless play pill, a bit wider than before and centered in its space.

## v1.22.1 - (date stamped at publish)

The Movies path line now uses forward slashes on both tabs.

**Fixed**
- Movies: the PC tab path line used backslashes while the Phone tab used forward slashes. Both tabs now show forward slashes, like "Desktop/Movies".

## v1.22.0 - December 2, 2026

Shorter folder paths on the Movies screen, and the orange button top now follows the same rule as every other color.

**Improved**
- Movies: the path line is shorter and uses the same style on both tabs. On the PC tab it shows the last two folders ("Desktop\Movies"); on the Phone tab it shows the folder you picked ("-Movies"). Inside a folder, the sub-folders follow, joined with "\" on the PC tab and "/" on the Phone tab.

**Changed**
- The lighter top of the orange gradient is now the standard 20% lightening, the same as every other accent color. It is a very small shift.

## v1.21.0 - December 2, 2026

The Movies screen gets the Zephyr fixes, and the phone now tells you when the PC has an update waiting.

Pairs with BingeMote PC v1.13.0 - update both sides.

**Improved**
- Movies: the header, the list/grid toggle, and the current path stay pinned at the top while you scroll, and the path crumb shows the whole path from the root folder.
- While connected, the phone shows a note when a PC update is waiting, so you know to update the PC from the phone.

**Changed**
- The update banner on the Movies screen scrolls away with the list instead of covering it.
- Browsing that starts on the phone no longer shows a reconnect notice; the banner is for the PC's own tab only.

## v1.20.0 - December 1, 2026

The app no longer says everything is set up when it is not, and re-pairing after the update is a two-tap job.

**Fixed**
- Your PC only shows "Connected" when the PC actually answered just now. If the PC refuses this phone or the pairing was reset by the update, the screen says so and tells you how to fix it, instead of a green "Everything is set up".
- When the one-time setup grant is already used up, the app says setup did not finish and how to fix it, instead of asking you to "try again in a moment" forever.
- The security-key warning now says plainly: "This PC's security key changed".

**Note**
- Pairings from before this update need to be paired again. On the PC, tap "New code" next to your phone's name, then enter the code in the app. Your phone keeps its name and its place in the list.

## v1.19.0 - December 1, 2026

Phone and PC now talk over an encrypted connection, and pairing is locked to your PC's own key so another machine can't stand in for it.

**Improved**
- The after-pairing setup check now tells "couldn't verify yet, try again" apart from "PC not reachable", instead of mixing them up.
- Your saved pairing and VLC settings get stronger protection on both sides.

Phone and PC move to this together: if the PC is still on an old version, the app shows the update card.

## v1.17.1 - November 26, 2026

The Accent color card now has eight colors. Burnt orange and teal are gone, and if you had picked one, the app goes back to orange.

**Improved**
- The "Phone can't connect?" tip is shorter and the same in BingeMote and Zephyr.

**Fixed**
- The Home play and pause buttons are back to your accent color and the original triangle shape.

## v1.17.0 - November 26, 2026

Pick your accent color. Settings has a new Accent color card with orange as the default and nine more to choose from.

**Improved**
- Settings now lines up with the Home top bar.
- The Home play button is a clean white triangle.
- Pairing error messages are easier to read.

## v1.16.0 - November 26, 2026

Movies can now play a movie stored on your phone: pick a Phone folder in Settings and it streams to VLC on your PC over Wi-Fi. The top bar now matches on Home, Movies and Settings, and switching to PC no longer leaves the phone's list on screen while the PC loads.

## v1.15.2 - November 25, 2026

A small navigation fix.

**Fixed**
- Feedback, Your PC and pair again now open at the top every time. Going Back from Feedback to Settings still keeps your place in Settings.

## v1.15.0 - November 25, 2026

A handful of small fixes and visual touches.

**Improved**
- Pairing: the code box now carries the orange outline, and the "Step 2 of 2" label is gone.
- The Connected dot is green; the feedback arrow is a little more prominent.
- Settings keeps its place when you come back from a subpage; opening it fresh from Home still starts at the top.

**Fixed**
- Disconnected with nothing playing: the seek bar, times and play button reset to zero instead of keeping the last video's position.

## v1.14.0 - November 24, 2026

A full under-the-hood modernization: current foundations, a smaller app, and connection fixes.

**Improved**
- Rebuilt on current Android foundations (Kotlin 2.4.21, current libraries); unused code is now stripped, so the app is smaller.
- Movies: when the PC's movies folder changes, the phone follows the PC's setting instead of keeping its own stale copy.
- Movies and the reconnect banner refill by themselves once the PC answers again - no retry tap.
- Settings and subtitle sheets keep their place and state when revisited.

**Fixed**
- After a reconnect, Movies could push the phone's stale folder over the PC's choice.
- Connection and pairing handling on unstable Wi-Fi.

## v1.13.0 - November 23, 2026

The subtitles sheet now stays correct when the PC connection drops.

**Fixed**
- Subtitles sheet when the PC connection is lost or the helper stops answering: shows Off only, no stale errors ([2b5b443](https://github.com/MtndaleRedneck/BingeMote/commit/2b5b443fdf7e765df894a4297693762d8c02c7aa), [1bb2fb3](https://github.com/MtndaleRedneck/BingeMote/commit/1bb2fb31d342ee00e2854d1299293ee84a5afc2a))
- If a PC that answers fails the subtitle check, the sheet says it can't check right now and offers Retry; gone, older, and unpaired PCs stay quiet ([ce9af5e](https://github.com/MtndaleRedneck/BingeMote/commit/ce9af5ea7a09d20686dde205599f467c0056049a))
- Sheet section dividers now appear only when there is real content below them ([2b5b443](https://github.com/MtndaleRedneck/BingeMote/commit/2b5b443fdf7e765df894a4297693762d8c02c7aa))

## v1.12.14

- "You're up to date" appears beside the version number and hides after five seconds. Removed only the redundant Updates heading.

- Setup Cancel returns to Settings. Removed its bottom Back button; Android system Back still works.

- Pair-code entry appears after selecting a discovered PC or confirming a typed address. Discovery errors stay with PC selection.

- Removed manual VLC configuration and password-entry setup. Pairing handles setup; the manual PC-address option remains.

- The "Trying to reconnect" banner now reads "Both devices need to be on the same network", tightened slightly so it fits on one line.

## v1.12.2

- When the PC's screen is off, the first press of any button only brings the screen back - the press itself does nothing. The next press works as usual
- New setting: keep the PC awake while a video is loaded in VLC (on by default)

## v1.12.1

- Updated app icon: the remote now sits on the couch.

## v1.12.0

- Restores BingeMote's name and teal couch icon after the mistaken Zephyr update.
- Settings now labels Primary skip buttons and Secondary skip buttons. Each set uses the same interval forward and back.
- New or unset skip choices default to 10 seconds primary and 30 seconds secondary. Valid saved choices stay unchanged.
- Zephyr is a separate app and can be installed beside BingeMote.

## v1.11.1

- Mouse movement updates no longer get held and delivered in bunches on Wi-Fi - the cursor follows your finger more evenly
- The mouse sends updates up to twice as often, closer to a real trackpad

## v1.11.0

- Warnings about the PC now sit inside the orange banner - the second card that pushed the controls around is gone
- If the PC says this phone isn't paired anymore, the banner says to pair again instead of giving the wrong advice
- The banner waits a few seconds before warning about a quiet PC helper, so a brief hiccup stays silent (the volume buttons still switch to VLC right away)
- Mouse movement is sent as your finger moves instead of on a fixed timer

## v1.10.0

- Setup does VLC for you: pair with the PC and the web remote is set up on its own - nothing to find in VLC's settings
- If VLC ever refuses the password, the phone fetches the current one from the PC once; if that can't work it says so, and it never overwrites a password you changed on the PC
- Pick up where you left off: when a movie has a saved place, the phone asks Resume or Start over
- Lock-screen controls (off by default - turn them on in Settings): play/pause, your two skip buttons, and a bar that shows where you are
- Movies resume even from a VLC you opened by hand: BingeMote on the PC remembers each movie's place
- Mouse: one ordered line to the PC, so a swipe after a Wi-Fi hiccup lands whole; a stuck pointer after the app was away is gone; keyboard keys vibrate with your Feel setting; Send clears the box cleanly
- Volume answers right away, even while the PC is reconnecting
- If VLC is open during setup, phone control starts when VLC reopens - setup says so

## v1.9.0

- Drag the time bar and the play button becomes a cancel spot: let go on it to keep your place, let go anywhere else to jump there (Settings has two looks for it while we pick one)
- The bar unlocks faster (half a second), never locks again mid-drag, and an interrupted drag no longer jumps your place
- The time bar lives on top now, Movies folder sits above Skip buttons in Settings, and the reconnect switch is gone - it always just finds your PC
- Mouse: after a Wi-Fi hiccup your full swipe lands instead of being cut down
- The bar's thumb follows your finger anywhere, even off the bar, and the times show where you will land while you drag

## v1.8.0

- Buttons light up when you press them: white buttons flash orange, orange ones flash white
- The 30s skip ring flashes white now, and every ring keeps its number in its own color
- Volume buttons pop an extra sound wave, and the fullscreen corners stretch for a beat
- New setting: Button flash - "All buttons" or "Skip rings only"
- The "Hold a skip button to keep skipping" line is gone from the home screen
- The time bar moved below the skip buttons - and Settings can put it back on top (Seek bar position)
- Home screen rows space themselves evenly
- The 30s buttons are taller, and their rings now match the 5s rings exactly

## v1.7.0

- The mouse answers right away: moves, clicks and scrolls ride an always-open line to the PC
- Taps click when they should, long-press drag starts every time, and slow scrolling keeps its small steps
- After a Wi-Fi hiccup, a stalled swipe no longer lands as one big jump
- Typed words reach the PC as typed: autocorrect and suggestions work, and Enter is a real Enter
- The mouse screen finds the PC again on its own when the PC's address changes
- A drag lets go if you leave the app, and the seek bar drags right after hold-to-unlock without a jump back
- Movies open faster, folders sort Episode 2 before Episode 10, and a movie that won't start says so instead of nothing
- Pairing is easier: the PC asks for the phone's name first, pairs as soon as the last digit lands, and an expired code says so
- Setup can put the web remote into VLC for you

## v1.6.0

- Smoother mouse moves: the phone sends moves as you go, with no jump at the end of a flick
- Steadier connection: the line to the PC stays warm and reconnects on its own
- Keyboard: Enter, Backspace, Esc and Space sit on one row, even at large text sizes
- Cleaner screens and plainer words throughout
- Pointer speed goes from 0.5x to 2.0x in small steps

## v1.5.2

- Pick your Movies folder on the phone with VLC closed: browse the PC's drives and folders from Settings
- Movies quietly re-saves the folder on the PC if the PC lost it, then tries again
- Real reasons instead of "BingeMote PC is too old for this app."
- Fix Back getting stuck on the Movies screen when VLC is closed
- Left and Right click sink in like every other button
- Thinner 5-second skip rings, matching the 30-second rings
- New-look folder, subtitles, and pointer buttons, and bigger bottom-row buttons

## v1.5.1

- Bigger remote buttons: bottom row and the skip buttons
- New Subtitles icon: a cleaner speech bubble
- Keyboard: bolder arrows, a wider box, bold keys
- Settings: skip choices without the extra labels

## v1.5.0

- Icons only on the remote: volume, skip and bottom buttons lose their text labels
- Mouse moves into the bottom row next to Movies, Subtitles and Fullscreen
- Top bar keeps the full app name and a roomier, centered connection light
- New Subtitles and Fullscreen icons

## v1.4.0

- Clearer connection cards: they say exactly what's wrong (phone cut off, PC program off, or VLC closed) and point at the fix
- Keyboard: arrows sit in a cross, no Tab key

## v1.3.3

- Fix a crash opening Settings or Movies when a Movies folder was already set

## v1.3.2

- Movies is now all touch: no remote-control buttons on that screen
- Settings shows your Movies folder in a read-only box
- Your PC card is simpler
- Feedback & bugs sits above Updates in Settings

## v1.3.1

- The app always stays upright, and the top bar fits on every phone - the name shrinks before anything gets pushed off screen
- Setup has a Cancel button once your PC is paired, and every screen remembers where you scrolled to
- Mouse screen: the gesture guide sits centered on the pad, the pointer-speed panel sits clear of the scroll bar, and the keyboard is tidied up
- Skip buttons always spin back to upright, and the Movies folder card is cleaner
- New app icon

## v1.3.0

- See at a glance whether your PC is connected: a small pill in the top bar, and the now-playing card says when it's trying to reconnect
- Pointer speed is now a - / + stepper right on the mouse screen (gear button), and the gesture guide sits right on the touchpad
- Settings can check for updates when you tap, and a new Feedback screen sends a bug or idea as a GitHub issue or a private form
- Movies: Back goes up one folder first
- New launcher and in-app icon

## v1.2.0

- Movies now play even when VLC is closed: the PC program finds the movie and starts it for you (needs the BingeMote PC 1.2.0 download)
- Two phones can control the same PC - each phone pairs once with its own code from the BingeMote window on the PC
- The PC program is now just called BingeMote (the download is labeled BingeMote PC to tell it apart from this app), and setup text says what to look for

## v1.1.0

- The Movies tab is locked to your folder, rows respond to touch, and the d-pad scrolls the list; the folder picker in Settings browses the PC's folders with a Set button
- Volume buttons match the approved design: speaker with sound waves (one for down, three for up)
- The big play/pause button flips instantly on tap
- Skip buttons do a full spin per tap
- New pointer-speed slider in Settings
- Launcher icon: the couch no longer gets cut off, and no black corners on square-icon phones

## v1.0.1

- Setup is now a real step-by-step flow: one step on screen at a time, with Back working on every step
- The "helper is running" button actually moves to the next step
- If the phone paired before, setup offers to continue with that PC instead of forcing a new code, and "Start over" lets you re-pair anytime
- The pair screen explains how to get a fresh code from the helper's tray icon

## First release

- Remote for VLC on your PC: play, pause, fullscreen, seek, skips, volume, mute, subtitles
- Movies screen: browse a folder on your PC and play from the couch
- Mouse screen: touchpad, scroll strip, click buttons and a keyboard for your PC
- One-time pairing with the PC program
- Checks for app updates each time it opens; nothing installs without your OK

See the README for the PC setup.
