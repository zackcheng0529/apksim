# Several apps at once

Running several APKs together, as Android does: each app in a process of its own, a small system process
that owns the screen, the home screen, recents and input, and a broker for the calls between apps (intents, results,
bound services, broadcasts, providers). Phases 1 to 4 are done (`apksim os`, below, activities, bound services, broadcasts and content providers across
apps); windows (split screen, picture-in-picture, the notification shade) are still to come. It keeps what makes apksim fast: a one-APK launch does not change, and each
app's process is a pre-booted JVM (a standby), so opening an app costs a warm launch, not a cold one.

Why processes and not several apps in one JVM: apksim loads the Android framework once, from the app class loader, so
the startup cache can hold it, and Robolectric keeps one Application and one main looper per JVM. Separate processes
also keep a crash to one app and a macOS sandbox per app.

## Using it

```bash
apksim os APP.apk OTHER.apk ...      # Mac only
```

One window opens on a home screen that looks and works like a Pixel's: the date at the top left with the weather under
it, the first four apps in the dock (no labels there), the rest on a four-column grid above it, a search pill under the
dock, Android's status icons and the gesture handle. Click an icon to open the app: it starts in an apksim instance of its own, from the
standby pool (the shell keeps one standby per app it was given, two at least and four at most, unless
`APKSIM_STANDBYS` says otherwise), and its screen grows out of the icon. Each app keeps running when you leave it, as
on a device.

Navigation is Android's gesture navigation, with the mouse or trackpad as the finger (`--nav buttons`, or Device > 3-Button
Navigation, for Back, Home and Recents as buttons instead):

| On the device | In the window |
|---|---|
| Home | swipe up from the gesture bar at the bottom, or Device > Home (Shift-Cmd-H) |
| Recents | swipe up from the gesture bar and hold, or Device > Recents (Shift-Cmd-R) |
| Previous app | swipe right along the gesture bar; left goes back to the one you came from |
| Back | swipe in from the left or right edge (an arrow follows; let go once it turns to the accent color), Esc, or Device > Back (Cmd-[) |
| All apps | swipe up on the home screen (or scroll up on it), click the search pill, or Device > All Apps (Shift-Cmd-A); type to filter |
| Close the drawer | pull the list down from its top, scroll up past its top, or Back |
| Close an app | swipe its card up in recents; "Clear all", past the oldest card, closes every one |
| Open an app from recents | click its card, or pull it down |
| Screenshot | "Screenshot" under recents' cards: the middle card's app, as a PNG in `STATE/screenshots` |
| Notifications and quick settings | pull down from the status bar (over an app, home, the drawer or recents), or swipe down anywhere on home; push it back up, Back, or click below its content to close it |
| Open a notification | click it in the shade, or its heads-up banner; swipe it sideways to dismiss it; "Clear all" dismisses every one that is not ongoing |
| Move an app's icon | press and hold it on home, then drag it to another place or onto the dock (an icon there trades places with it), or onto "Remove" at the top; press and hold one in the drawer to carry it onto home |
| An icon's menu | press and hold, and let go without moving: Remove, Add to Home screen, Close app, Open |

A window dragged up from the gesture bar follows the pointer and shrinks to a card over recents' backdrop, with the
apps before and after it beside it; where it is let go decides: up goes home (the window shrinks into its icon), a
rest on the way opens recents at once, sideways brings the neighbor in, and a short drag settles back. Recents keeps
its order for 2.5 s after a switch along the bar, or until the new app is touched, so a swipe the other way returns,
as on a device. A touch that goes down within 20 dp of a side edge goes to the app too: once it moves inward it
becomes Back and the app's touch is cancelled (`touch cancel`, as SystemUI's edge monitor takes a touch over), and
when it moves up or down first it stays the app's, so lists scroll along the edge. Recents' row comes to rest on a
card, and a trackpad's scroll moves it. The drawer closes from a scroll or drag only when it starts with the list at
its top, and a trackpad's momentum never opens or closes it: a scroll that brought the list back to the top went on
into closing it.

Back is predictive, as on Android 14 and later: when the swipe starts the shell asks the app where Back would go
(`backgesture start`, below). If Back would leave the app (its last activity, with no callback of its own), the window
shrinks under the finger with home showing around it, or the app that opened it behind it, and goes into its icon
when let go past the arrow's threshold; short of it, it comes back. If the app takes Back itself, it gets the swipe's
progress: an app opted in to platform back gets onBackStarted, onBackProgressed and onBackInvoked or onBackCancelled
on its OnBackAnimationCallback, and an androidx app that is not (most apps: their Back still arrives as KEYCODE_BACK)
gets the same through its OnBackPressedDispatcher, so Compose's PredictiveBackHandler, Navigation's predictive pop and
Material's sheets animate as on a device. An activity under the top one (the system's cross-activity animation) is not
previewed: the arrow alone shows.

With three-button navigation (`--nav buttons`, or Device > 3-Button Navigation while it runs, which every running app
follows: `bars nav buttons`) the bar is 48 dp, as a Pixel's, with Back, Home and Recents; two quick presses of Recents
switch to the previous app, and in recents Recents opens the middle card. The side edges are the app's then, and the
apps get the 48 dp inset and Settings.Secure `navigation_mode` 0 (2 with gestures).

The notification shade shows the time and date, six quick settings tiles and every app's notifications, newest first:
each with its small icon in a disc of its color, the app's name and its age, title, text, progress bar and actions
(a click on an action sends it). A notification from a high-importance channel (or with a full-screen intent) pops up
over the screen for five seconds as a heads-up; the status bar shows each app's small icon after the clock. The tiles
act on every running app and every app started later (as launch options): Internet (`network wifi on|off`), Mobile
data (`network cellular`), Bluetooth (`bluetooth`), Airplane mode (all three off, back as they were after), Dark
theme (`appearance dark|light`, and the shell's own theme; apps start in the shell's theme), Do Not Disturb (no
heads-up banners). Airplane mode and Do Not Disturb have status bar icons, and Wi-Fi's goes while it is off. How: an
instance the shell starts gets `notifications watch` and then prints `[apksim] system: notifications` when what it
shows changes; the shell reads them with `notifications shell` and opens, acts on and dismisses them by key
(`dev.apksim.Notifications`). An app targeting 33 and later shows none until it has POST_NOTIFICATIONS, as on a
device.

Home's layout is the shell's: each app has a slot (one of the dock's four, or a cell of the four by four grid above
it) or none (the drawer only). An app the shell has not placed before takes the first free slot, the dock's first, as a
Pixel adds a newly installed app to home. Places are kept in `STATE/cache/shell/home.plist`, by APK path (and which copy
of an APK given twice), for the next start. An app has one place: dragging it in from the drawer moves it there.

The weather under the date is an icon and the temperature in the Mac's unit (°F or °C), from MET Norway's free forecast
(api.met.no) for the principal city of the Mac's time zone (from /usr/share/zoneinfo/zone.tab), or the place
`--weather LAT,LON` names; `--weather off` turns it off. Only those coordinates are sent, with apksim's name and
repository as the User-Agent, as MET Norway asks; it is read at most every 30 minutes and cached in
`STATE/cache/shell/weather.plist`, and without an answer (offline) there is no line.

If Back was to leave the app (the app's answer) but the app handled it after all, its task not moved back within about a
second, the window comes back. The app's answer counts an Activity whose class overrides onBackPressed (a
confirm-to-exit) and a dialog over the activity as handling Back themselves, so neither is previewed as leaving.

An app sent to the background gets what Android sends (onPause, onStop, `onTrimMemory(UI_HIDDEN)`: the instance's
`home` command) and draws nothing until it comes back; switching to it is a `resume`, not a launch. Recents shows each
app's last frame, its icon above the card. The same APK given twice runs twice, each instance on its own data slot.

The shell draws the status bar, the navigation bar, home, the drawer, recents and the shade itself, and nothing in it is
Google's: the text is Roboto (the runtime's own copy), the status icons (Wi-Fi fan, signal triangle, upright
battery), the navigation buttons, the tiles' and the weather's icons, the search glass and the back arrow are shapes
drawn in the shell, and the wallpaper is drawn there too
(overlapping discs; `--wallpaper IMAGE` shows a picture of yours instead). The shell's surfaces (the drawer's sheet,
the search pill, recents' buttons and scrim, the back arrow) are tinted from the wallpaper's hue, as Material You
tints a Pixel's launcher, light or dark as the Mac is (`--theme light|dark` to choose; it follows the Mac when it
changes). The clock follows the Mac's 12 or 24 hours, without AM or PM. The handle is dark over a
light screen and light over a dark one, read from what the app's last frame shows under it, as a Pixel samples the
region behind its handle; the status icons are dark when the app asks for light bars (APPEARANCE_LIGHT_STATUS_BARS,
windowLightStatusBar) and also when it asks for none over a light screen, which a device would show white on white
(apps targeting 35 and later are drawn behind the bars); over home they follow the wallpaper, and over the drawer and
recents the theme. The frame is read four times a second at most, 128 pixels a
bar, from the surface the shell holds. The apps run headless and their screens reach the window as shared IOSurfaces (docs/shared-surfaces.md),
shown as plain layers: no copy and no GPU work in the shell. Each app's icon and label are read from its running
instance (`appicon`) and cached in `STATE/cache/shell` by the APK's path (read again when the APK is newer), so an
app never opened yet shows its initial until then. The drawer lists every app by name and scrolls when they do not
fit; home holds twenty (four in the dock, sixteen above it). An app that hides its system bars still has the shell's
drawn over it: immersive mode is not followed yet. Not done: home pages past the first, folders and widgets, the
shade's second stage (more tiles, a brightness slider) and grouped or expandable notifications, a notification's
reply field, three-button navigation's side bar in landscape (the shell is portrait), and the cross-activity back
preview.

`--control PORT|auto` gives the shell a command port of its own (one-line answers, coordinates in device pixels):
`state` (with `shade=open|closed`), `open NAME|N`, `home`, `recents`, `drawer`, `back`, `close NAME`, `tap X Y`,
`swipe X1 Y1 X2 Y2 [MS] [HOLD_MS]` (the pointer held still for HOLD_MS before it lifts), `drag X1 Y1 X2 Y2 [PRESS_MS]
[MS]` (held still for PRESS_MS, 700 by default, before it moves: a long press), `nav gestures|buttons`, `shade
[open|close|toggle]`, `qs [TILE on|off|toggle]` (wifi, bluetooth, data, airplane, dark, dnd), `notes` (the
notifications the shell shows), `slots` (each app's place on home), `weather [set CELSIUS SYMBOL]`, `wheel X Y DELTA` (a scroll, as an instance's: the
front app's, or the shell's own on home, the drawer and recents), `type TEXT`, `key NAME`, `fps NAME` (frames from that app last second), `shown NAME` (frames of its
current instance put in the window), `shot FILE.png`, `film DIR MS` (the window as shown, about every 8 ms, for MS ms,
into DIR; DIR/done when it is finished), `quit`. As an instance's port does, it closes a connection whose first line
is an HTTP request (`METHOD TARGET HTTP/N`) unanswered: a page in a browser can POST to a loopback port, and the lines
of its body ran as commands (`shot` wrote a file from a `curl` POST). The port is off unless asked for and has no
token option yet. The shell ends its apps when it quits or gets SIGTERM, SIGINT or SIGHUP, one that is still starting
too (apps are spawned with every signal at its default: they inherited the shell's ignored SIGTERM, and the client of
an app caught mid-start outlived the shell); a shell that crashes or is killed with SIGKILL leaves them running. Each app
also keeps its own `--control` port (`state` lists it), so scripts/drive.py works on it as on any instance.
`scripts/multiapp-check.sh` (Mac, by hand) checks the whole flow.

### Across apps

Each app's PackageManager shows the other apps its manifest's `<queries>` make visible (all of them below target 30,
or with `QUERY_ALL_PACKAGES`), as Android 11's package visibility does. An intent that resolves to another app's
exported activity, explicit or implicit, opens that app: its activity slides in over the one that started it, and when
it finishes, or Back leaves its last activity, the first app slides back. A result (startActivityForResult, the
Activity Result APIs) comes back to the requester, and RESULT_CANCELED when the other app ends without answering. An
activity that is not exported is refused (by the app that has it too, whatever the sender says): a request is answered
RESULT_CANCELED, where a device would throw SecurityException. Only the app a request went to can answer it.
A request to pick a file or a photo opens another app that has a filter for it; the Mac's file panel is for one nothing else answers.
Leaving the other app, or switching through a third app, while a request is still pending does not deliver a result:
the request stays open until that app answers or ends. The requester then gets exactly one callback, and another
switch does not deliver it again. `scripts/crossapp-check.py` checks this on the headless protocol path (it stands in
for the shell, homes and resumes the instances, and visits a third instance as the unrelated app).
`scripts/multiapp-check.sh` checks the same scenarios on the macOS shell.

How it works: the shell tells each instance about the others (`system peer APK`); an instance prints an intent for
another app on its output (`[apksim] system: start ID INTENT APK`, the intent as base64 of its Parcel), the shell opens
that app and hands it over (`system deliver TOKEN INTENT`), and the answer goes back the same way (`[apksim] system:
result TOKEN CODE DATA`, then `system result ID CODE DATA`). `dev.apksim.SystemLink` is the instance's side;
`scripts/crossapp-check.py` stands in for the shell in CI. Extras must be classes both apps have, as on a device (a
Parcelable of the caller's own is not one).

`system peer` reaches an instance only once it takes commands, which is after its Application.onCreate and its first
activity's. An app that looks for a companion app at startup (`getPackageInfo`, a bind in onCreate) found none: on a
device the other app was installed before the process started. So a system names the other apps at the launch too,
`--peer OTHER.apk` for each (`-Dapksim.peer.N`; `InstallState.launchPeers` before Application.onCreate), and `apksim
os` does. `system peer` stays, for an app added later (an app already known keeps the components its
PackageManager was given, also when its APK has changed since). `scripts/crossapp-check.py`
starts the test app with it and reads what its Application.onCreate saw.

Not done yet: `getCallingPackage()` in the other app, task flags
(`NEW_TASK`, `CLEAR_TOP`) across apps, and a for-result activity the other app hands on with `FORWARD_RESULT`.

### Services across apps

`bindService` with an intent for another app's exported service (explicit, or by its filters with the package set, as
Android 5 and later require) binds it in that app, which the shell starts in the background if it is not running (it
stays off recents and its window stays hidden). The connection gets `onServiceConnected` with a binder that calls into
the other app: AIDL works unchanged, return values, strings and the other Parcel types, one-way calls, and binders in
either direction, so a callback the caller hands over is called back from the other app, and a binder handed back to
the app that owns it comes back as the same object. Calls arrive on binder threads in the receiving app, never on its
main thread; one-way calls to one app run one at a time in order. When the service's app ends, the connection gets
`onServiceDisconnected` then `onBindingDied`, and `linkToDeath` recipients are told; a call on a dead binder throws
DeadObjectException. A service that is not exported is refused with SecurityException, as on a device, and never
reaches the system; an implicit intent with neither a component nor a package throws IllegalArgumentException ("Service
Intent must be explicit"); and an app binds only the services of apps its package visibility shows, as a device's
AppsFilter makes the others unresolvable.

An app with no launcher activity (a companion app of services alone) starts with `--no-activity`: its process, its
Application and its providers, and no activity, as a device starts a process for a bind. It stays until it is told to
quit, where an app whose last activity finished ends after a second. A system starts such an app that way for a bind,
a provider or a broadcast; `apksim os` does not yet (it starts every app on its launcher activity).

How it works: the bind goes through the shell (`[apksim] system: bind ID INTENT APK`; `system bind TOKEN INTENT` to
the service's app, which binds its own service as any bind and answers `[apksim] system: bound TOKEN ENDPOINT HANDLE`;
`system bound ID ENDPOINT HANDLE` to the client; `unbind` and `unbound` the same way), and the calls do not: each app
that hands a binder out serves it from a loopback socket of its own (`RemoteBinders`), and the other app holds a proxy
that sends each transaction's Parcel there and waits for the reply, as a BinderProxy does through the kernel. An
endpoint takes only connections that open with its random key (ENDPOINT is "PORT:KEY", which only the system hands
on), caps each frame, and reads Serializable values through a filter of JDK value classes. Robolectric's
Parcel holds typed Java values, not bytes, so a Parcel is carried value by value, each binder in it as its app's
endpoint and handle. `RemoteServices` is the binding's side. Measured in CI: 10,000 calls of a two-int AIDL method
took 94 us each on CI's x86 Linux runner and 184 us on its arm64 one, both in Docker (`scripts/crossapp-check.py`
prints the mean and fails over 1 ms; a device's binder takes tens of microseconds). The Mac's number is in the shell's
check (`scripts/multiapp-check.sh`).

A ParcelFileDescriptor crosses too, as an argument or a return value (an AIDL method that opens a file for its
caller): the other app gets a working descriptor for the same file, in the same mode, at the same offset, and a
descriptor returned with PARCELABLE_WRITE_RETURN_VALUE is closed in the app that returned it, as on a device.
`RemoteFds` marks the Parcel item Robolectric's ParcelFileDescriptor writes (a number only its own app can turn back
into a file) with the file's path, mode and offset, and the other app opens the file again by path. That works because
every app's sandbox may read the other apps' files, and Robolectric's pipes are files. Unlike a device, the two
descriptors' offsets move apart after the hand-over, and a file deleted while open cannot cross (the call fails).

Each side of a binder connection says who it is when it connects (its uid, pid and package), so a call runs in the
receiving app with the caller's identity: `Binder.getCallingUid()` and `getCallingPid()` on the binder thread answer
the other app's, and that app's PackageManager names the package behind the uid (`getNameForUid`,
`getPackagesForUid`). An app's uid is Robolectric's random one from 10000 to 19999, fixed for its process. The bind's
flags reach the service's app (they travel in the intent and are taken out before onBind sees it), so a bind without
BIND_AUTO_CREATE waits there for the service to be created, as on a device; the service's app is still started for it.

Not done yet: a bare file descriptor in a Parcel (`Parcel.writeFileDescriptor`; Robolectric's Parcel holds one as its
number, so the other app is told of none: `readFileDescriptor` is null) and a ParcelFileDescriptor made from one
(`fromFd`, `adoptFd`, `dup(FileDescriptor)`), which the other app gets but cannot read, and a service's binders released when no other app holds them (an
app keeps each binder it handed out until it ends).

### Broadcasts across apps

A broadcast an app sends (sendBroadcast, sendOrderedBroadcast, sendBroadcastAsUser) reaches the other apps too: an
explicit one (setPackage, setComponent) the app it names, which is started in the background if it is not running, and
an implicit one every other app that runs, as only running processes' receivers get implicit broadcasts on a device.
The receiving app picks its receivers as the device's broadcast queue does: one registered with RECEIVER_EXPORTED (or
with neither flag, below target 34), and an exported manifest receiver only for an explicit broadcast from target 26
on. The sender's receiverPermission must be held by the receiving app, and a receiver's broadcastPermission by the
sender, as its manifest asks for it. `getSentFromPackage()` and `getSentFromUid()` name the sender. Actions under
`android.` stay in the app that sends them: they are the system's, and each instance sends its own (time, battery,
connectivity); a launch's `--broadcast` and `am broadcast` in an instance's adb shell stay in that instance too. An
ordered broadcast reaches the other apps as a plain one, its result made by the sender's own receivers only. Not done:
package visibility for an explicit broadcast (one for an app the sender cannot see is delivered, where a device drops
it), and sticky broadcasts, sendBroadcastWithMultiplePermissions and sendOrderedBroadcast with options, which stay in
the sending app.

How it works: `[apksim] system: broadcast INTENT APK` (APK "-": every other running app) to the shell, then `system
broadcast INTENT` to each app it is for (`dev.apksim.RemoteBroadcasts`); the sender's package, uid and permission
travel as extras that the receiving side takes out.

### Content providers across apps

An app's ContentResolver reaches another app's provider by its authority: query (a Cursor of any column types, as a
MatrixCursor holding every row), insert, bulkInsert, update, delete, getType, call, applyBatch, and the file opens
(openInputStream, openOutputStream, openFileDescriptor, openAssetFileDescriptor; the file crosses as a
ParcelFileDescriptor does, above). The provider's app is started in the background on first use, and the caller's
thread waits for it, as acquireProvider waits on a device: the main thread too. The provider's methods run on binder
threads with the caller's identity, so `getCallingPackage()` and `Binder.getCallingUid()` name the other app. Each call
is checked as ContentProvider's Transport checks it: an exported provider admits a caller that holds its read or write
permission (as the caller's manifest asks for it), and any provider with grantUriPermissions admits one that holds a
grant for the URI; anything else is a SecurityException in the caller. A provider that is neither exported nor
grantUriPermissions is refused outright (SecurityException), and a provider of an app the caller cannot see (package
visibility) is unknown to it (a query answers null) unless it was granted one of its URIs.

URI grants: an intent with FLAG_GRANT_READ_URI_PERMISSION or FLAG_GRANT_WRITE_URI_PERMISSION leaving an app (an
activity, an explicit broadcast) grants the app it goes to the intent's data and ClipData URIs that belong to the
sender's own providers (EXTRA_STREAM is moved into the ClipData first, with a read grant for ACTION_SEND, as
startActivity does), and FLAG_GRANT_PREFIX_URI_PERMISSION the URIs under them. `Context.grantUriPermission` and
`revokeUriPermission` do the same by hand. Only a provider with grantUriPermissions can be granted: a grant of
another's URI throws SecurityException (`grantUriPermission`) or is not made (an intent's flags), as on a device. So a FileProvider share works: the receiving app opens the URI and reads
the file.

How it works: a provider's binder is asked for as a bind of a made-up component (`[apksim] system: provider ID
INTENT APK`, then `system bind TOKEN INTENT` to the provider's app, which answers `bound` with a binder for that
provider), and the calls go straight between the apps over the binder connection (`dev.apksim.RemoteProviders`). The
shell answers `provider` on a connection of its own: the waiting thread may be the main thread, and a command on the
connection that carries input would wait for it first. Not done: ContentObservers across apps (notifyChange reaches only
the provider app's own observers), grants handed on by an app that holds one (only the provider's own app grants),
persistable grants kept across a restart, a provider's `<grant-uri-permission>` paths (any URI of a provider with
grantUriPermissions can be granted), signature permissions (an app holds what its manifest asks for), and a Cursor
read a window at a time (the whole result crosses at once).

## Phases

Each phase is a set of pull requests that ships on its own and ends with a check CI can run.

1. **Processes and measurements (done).** A pool of standbys (`APKSIM_STANDBYS=N`, docs/internals/launch.md "Warm
   launches"): several apps opened together each launch warm, each in a JVM of its own, where before the second one
   in a row launched cold. `scripts/standby-pool-check.sh` (CI) holds it. The memory of several idle apps is below.
   The shared-surface frame hand-off the system process will composite was phase 1's other half (docs/shared-surfaces.md).
2. **System shell (done).** `apksim os A.apk B.apk ...`: the system process with the window, a compositor of the apps'
   shared surfaces, a built-in home screen that looks like the Pixel launcher (dock, search pill, all-apps drawer,
   recents cards, wallpaper-tinted surfaces, moving icons, the weather), Android's gesture navigation (home, recents,
   quick switch along the bar, predictive Back from the edges) or three buttons, the notification shade with quick
   settings and heads-up notifications, input routing; apps run headless and hand over their frames as
   shared surfaces. No cross-app calls yet. Check: two test APKs, switching between them, 120 fps on the Shader tab while the other app idles.
3. **Package registry and cross-app activities (done).** Each app's PackageManager sees the others (filtered by
   `<queries>`), an intent for another app goes to the system (`Host.updateActivityStack`, `SystemLink`), and results
   come back (`ActivityResults`). Check: the peer fixture answers `startActivityForResult` from the test app
   (`scripts/crossapp-check.py` in CI, `scripts/multiapp-check.sh` with the shell on a Mac). `adb install` into the
   system's registry is not done: each instance takes only its own app's builds and instrumentation APKs (`Packages`).
4. **Binder transport (done).** Cross-app `bindService` through generic binder proxies over loopback sockets
   between the processes, binder threads, `linkToDeath` (done: "Services across apps" above; `scripts/crossapp-check.py`
   binds the peer fixture's AIDL service, calls it with a callback and a one-way call, times 10,000 calls and ends the
   peer), file descriptors, the caller's identity, broadcasts, content providers and URI grants (the same check: the
   test app uses the peer's provider and pings its receiver with a URI of its own it grants).
5. **Windows and the rest.** Split screen, picture-in-picture, overlays, low-memory kills, and
   a bridge for stand-in packages that are not APKs.

## Measured (phase 1)

On an Apple Silicon Mac, 2026-12-02, the test app headless, memory pressure normal (level 1), load average 4 to 6.

Three launches started together, first frame in ms (two rounds each; "warm" means handed to a standby):

| | app 1 | app 2 | app 3 |
|---|---|---|---|
| one standby (the default) | 378, 359 warm | 1454, 1374 cold | 1289, 1219 cold |
| `APKSIM_STANDBYS=3` | 492, 419 warm | 484, 404 warm | 488, 387 warm |

The slowest of the three goes from ~1.3-1.45 s to ~0.4-0.49 s. Three warm launches at once take 390-490 ms each against
~260 ms for one alone: they share the processor. A single launch is unchanged (`bench.py 5`, interleaved with main
twice: warm medians 258 and 268 ms against 259 and 282, cold 1046 and 1043 against 1081 and 1039).

Memory (`footprint`, phys_footprint, at least 10 s after each first frame, so after the idle heap trim):

| | each | total |
|---|---|---|
| 3 idle apps | 207, 202, 204 MB | 613 MB |
| 5 idle apps | 210, 209, 208, 205, 197 MB | 1,029 MB |
| one waiting standby | 152-153 MB | |
| a pool of 3 waiting | 154, 155, 155 MB | 464 MB |

So an idle app costs ~205 MB and five cost about a gigabyte; a pool of three holds ~310 MB more than the default while
nothing runs. These were measured before 0.90.0 and 0.92.0 cut idle memory: now a warm idle test app is ~69 MB and a
waiting standby ~44 MB (`bench.py --mem`, 0.92.0), so a pool of three holds ~90 MB more than the default.

## What a pool costs

Each waiting standby is a booted JVM, ~44 MB on the Mac while it waits since 0.92.0 (~155 MB when measured above), so
the default stays one. A standby gives
way when memory runs short (`Footprint.memoryShort`) and quits after an hour unused, as a lone one does. A pool fills one
standby at a time (each starts the next once it is ready), so its first fill never boots two together. A refill after
several launches taken together can: each instance starts one a second after its first frame.
