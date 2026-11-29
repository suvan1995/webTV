# Web TV (Android TV / Google TV)

Asks for a website address on first launch, then opens that site fullscreen like an app every time.

## Build the APK
- Automatic: every push to `main` builds the APK on GitHub. Open the repo's **Actions** tab, pick the latest
  "Build APK" run and download the APK under **Artifacts** (it comes as a .zip containing the .apk).
  You can also start a build by hand with **Run workflow**.
- Android Studio: open this folder, let Gradle sync, then Build > Build Bundle(s) / APK(s) > Build APK(s).

All builds are signed with `app/webtv-release.jks`, so a new APK installs over the old one as an update
(and keeps your logins). Keep this repository private.

## Install on the TV
- Enable Developer options + network debugging on the TV, then:
  adb connect <TV-IP>:5555
  adb install -r WebTV-<number>.apk
- Or copy the APK to a USB stick / Send Files to TV and open it with a file manager.

## Remote controls
- Arrow keys: jump to the nearest link/button in that direction (blue focus ring); scrolls when nothing is left
- OK: select. On a text field it opens a large typing box (Search / Submit / Done)
- Back: previous page; on the first page it opens the menu
- Play/Pause, Fast-forward, Rewind: control the video; Channel +/- or Page Up/Down: scroll
- Fullscreen video: OK = play/pause, Left/Right = seek 10 s, Down (or Up) = move between the player's own buttons
  (quality, subtitles, next, exit fullscreen...) with OK to press them; Back returns to the video
- Hold OK (about a second), anywhere: open the menu
- MENU (or hold OK): app menu — Shields, websites, navigation, text size...
- Play/Pause twice quickly: switch between jumping between buttons and the pointer
- Pointer: hold an arrow to speed up, it snaps onto nearby buttons, push against an edge to scroll,
  and it hides itself after a few seconds
- Menu > Navigation: Smart focus (default) / Cursor / Native

## Menu extras
- **Websites**: keep several sites and switch between them (add / remove from the same list). Each site
  reopens on the page you were last on; "Go to home page" jumps back to its start page.
- **Navigation** mode (Smart focus / Cursor / Native) is remembered per website.
- **Desktop version of this site**: for sites that show a cramped phone layout.
- **Text size**: 85% to 175%.
- The TV's screensaver works normally; the screen only stays awake while a video is playing.
- A thin blue bar at the top shows page loading. On sites that draw their own TV focus highlight,
  the app's blue ring steps aside.

## Remote navigation on any site
- **TV version of this site** (menu): asks the site for its smart-TV interface (YouTube opens youtube.com/tv,
  built for remotes) and lets the site handle the remote's keys itself.
- Sites that already move their own highlight with arrow keys are detected and given the arrows.
- Rows / carousels: Right at the end of a visible row presses the row's "next" arrow and keeps going.
- Scrolling boxes inside a page (side menus, chat, comments) scroll too; sliders move with Left/Right.
- Channel +/- jumps a screen and puts the highlight on the first item there.
- Cursor mode (menu > Navigation) remains the fallback that works on any site, like a mouse.

## Shields (built-in ad blocker)
Works like Brave Shields and uses the same default filter lists Brave ships:
EasyList, EasyPrivacy, uBlock Origin (filters, badware, privacy, unbreak, quick fixes),
Peter Lowe's list, Brave's own lists, plus uBlock's cookie-notice list.

- Blocks ad and tracker requests (network rules, including `$third-party`, `$domain=`, `$important`, `$redirect` and the rest of the usual options)
- Hides site pop-ups too: sign-in nags, "open in app" banners, newsletter and notification prompts
  (EasyList + uBlock annoyance lists; switch off in Shields if a site needs them)
- Back closes a site pop-up that is still open before leaving the page; while one is open the blue
  focus ring stays inside it so its buttons are easy to reach
- Removes floating ad boxes the lists miss (fake "Allow / Cancel" notification prompts, casino and bonus
  banners, ad frames from other sites), and Back removes an ad box instead of pressing its buttons
- Pop-unders: a new window only opens for the link you actually selected, the same site, or a sign-in page
- Hides leftover ad boxes (cosmetic rules, `:has-text()`, `:upward()` and other uBlock procedural rules)
- Runs uBlock-style scriptlets (`##+js(...)`) that defeat anti-adblock walls and strip YouTube video ads, with an auto-skip safety net for YouTube
- Blocks pop-up ads, warns before opening known scam/malware sites, strips click-tracking parameters (fbclid, gclid, utm_...) from links
- Brave-style privacy: fingerprinting protection (canvas / WebGL / audio noise per site and session, randomized
  CPU count), HTTPS upgrade with automatic fallback, tracking-redirect skipping ("debouncing"), AMP pages
  replaced by the publisher's page, Global Privacy Control signal; optional cross-site cookie blocking
- Menu > Shields : blocked counts, turn Shields down for one site, turn blocking off everywhere, hide cookie pop-ups on/off, update lists now
- Lists are bundled in `app/src/main/assets/filters` and refresh themselves from the internet every 3 days

Code: `app/src/main/java/com/example/webtv/adblock/` (engine + Android glue) and `app/src/main/assets/adblock.js` (page side).

## Staying signed in
- You stay signed in to websites until you sign out on the site. Cookies (including session cookies) are written to disk whenever the app is paused or a page finishes loading, so the TV killing the app in the background no longer logs you out.
- "Remember me / Keep me signed in" boxes on login forms are ticked automatically, so sites hand out long-lived logins.
- When you sign in, the app offers to save the password (stored encrypted with the Android Keystore) and fills it in next time. Menu > Saved passwords to view or delete them.
- Sign-in pop-ups (e.g. "Sign in with Google") open as a proper window; press Back to close it.
- Menu > Sign out of all websites clears every login at once.
