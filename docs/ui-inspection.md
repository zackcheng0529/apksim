# UI inspection: the whole hierarchy, views and Compose

The `ui` control commands answer what Android Studio's Layout Inspector shows: every window, every view, and inside
each Compose host the tree of layout nodes with their modifiers and semantics, the composable each node came from
(name, file and line), how often each composable recomposed, the layout XML a view was inflated from, and the node
under a point. One tree, one id per node, JSON.

They are for a client that draws an inspector beside the running app (the Greenroom Mac app does), so the format on
this page is a contract: keys are added, never renamed or removed, and a client must ignore keys it does not know.

```bash
./apksim --control 7400 app.apk
python3 scripts/ctl.py @7400 ui tree               # the tree, as one line of JSON
python3 scripts/ctl.py @7400 ui tree /tmp/t.json   # the same into a file; the reply says where and how big
python3 scripts/ctl.py @7400 ui at 411 900         # the node at a screen point
python3 scripts/ctl.py @7400 ui node c1252         # everything about one node
adb shell apksim ui tree                           # the same commands over the adb device
```

`nodes` and `viewtree` stay what they are: `nodes` is the accessibility tree (what a test or an agent acts on),
`viewtree` an indented text dump of views. `ui tree` is the superset a tool reads.

## Commands

Every answer is one line. An answer that starts with `error:` is a message, anything else is one JSON object.

| Command | Answer |
|---|---|
| `ui` | The inspection's state: `rev`, the three switches, and what its snapshots cost (below) |
| `ui rev` | `{"rev":N}`: the revision of what is on screen. Cheap, answered without the app's main thread |
| `ui tree [all] [since=REV] [FILE]` | The tree. `since=REV`: `{"rev":REV,"unchanged":true}` when nothing changed since that revision. `all`: the views of windows that are not shown too. `FILE`: the tree goes into FILE (written beside it and renamed, so a reader never sees half of one; a name without spaces) and the answer is `{"rev","nodes","bytes","file"}` |
| `ui at X Y` | The node at a screen point, its path from the window, and the other nodes under the point |
| `ui node ID` | Everything about one node: a view (`v12`), a Compose layout node (`c345`), or what the tree has of a node a view publishes (`v12:7`) |
| `ui find SELECTOR [limit=N]` | The accessibility nodes that meet every `KEY=VALUE` (`text`, `textContains`, `desc`, `resId`/`testTag`, `role`, `clickable`, `enabled`, `field`, `visible`): `{"count","nodes"}`, each with the id `nodes tree ids` gives it, bounds, role and actions (docs/internals/control-commands.md) |
| `wait until SELECTOR [present\|absent] [timeout=MS]` | Waits in the instance until a node that meets the selector is there (or gone, with `absent`), checked after each frame, up to 60000 ms (default 5000): `ok MS` and the nodes, or `error: timed out after MS:` and the closest node, or what is still there (docs/internals/control-commands.md) |
| `ui names on\|off` | Composables' names and call sites. Reaches what is composed after the switch: `recreate` for the current screen |
| `ui recompositions on\|off\|reset` | Count compositions and skips per composable. Turns names on (a count belongs to a named call) |
| `ui attributes on\|off` | Record the attributes the layout XML set on each view inflated from now on (`ui node` shows them) |
| `ui stats reset` | Zero the cost counters in `ui` |

`--ui-inspect names,recompositions,attributes` at launch turns the switches on before the first screen, so that
nothing needs a `recreate`. Coordinates and bounds are screen pixels, as everywhere in the control channel.

Everything is **off and free by default**: an instance nobody asks pays nothing for these commands (one field
increment a frame for the revision; [Flutter apps](#flutter-and-other-views-with-nodes-of-their-own) are the exception once asked). `ui tree`, `ui at` and `ui node` work at once on any app, with no switch; only
names, counts and XML attributes need one, because the app has to record them as it composes or inflates.

## Following a screen: `rev` and `since`

`rev` is a counter that moves whenever what the tree would say may have changed: every frame the app draws, a window
or an activity that came or went, a recomposition while counts are on, a switch. It never goes back within a run and
starts again when the instance does.

A client that follows the screen keeps the last `rev` it has a tree for and polls:

```
ui tree since=1234   ->  {"rev":1234,"unchanged":true}       nothing to redraw
ui tree since=1234   ->  {"rev":1250,"frame":...,...}        the whole tree at revision 1250
```

There is no push channel and no diff, on purpose. A poll that finds nothing changed is answered by the control
thread from a counter, so polling a still screen costs the app nothing and a client can poll as fast as it draws. A
changed tree is sent whole: at 1,000 nodes it is about 140 KB and takes about 1 ms to write, less than a client
spends applying a diff, and a client never has to recover from a missed update. What is expensive to repeat, the
table of composable calls, is sent once: see `callsRev` below. A `since` larger than the instance's revision (a
client that outlived a restart) gets the whole tree.

How the snapshot stays out of the frame's way: the copy is taken on the app's main thread right **after** a frame
was drawn, in the time that frame left before the next vsync, and only once per revision however many clients ask.
The JSON is written on the control connection's thread. Reading composables' names (a walk over Compose's slot
table) is cut into slices of 1.5 ms a snapshot while the app is drawing; the tree says `"namesPending":true` until
every name has been read. Measured numbers are in [What it costs](#what-it-costs).

## The tree

`ui tree` on the test app's `apksim://inspect` screen, launched with `--ui-inspect names,recompositions`, after two
taps on its counter (a real answer is one line; here it is wrapped, and `"… N more"` stands for what was left out):

```json
{"rev":13,"frame":8,"display":{"width":822,"height":1782,"density":2},
    "activity":"dev.apksim.composeapp.InspectActivity","nodes":31,"compose":{"names":"on","recompositions":"on"},
    "windows":[
 {"id":"w1","type":"window","class":"com.android.internal.policy.DecorView","bounds":[0,0,822,1782],
     "visibility":"invisible","windowType":1,"title":"dev.apksim.composeapp/dev.apksim.composeapp.MainActivity",
     "activity":".MainActivity","state":"stopped"},
 {"id":"w2","type":"window","class":"com.android.internal.policy.DecorView","bounds":[0,0,822,1782],"windowType":1,
     "title":"dev.apksim.composeapp/dev.apksim.composeapp.InspectActivity","activity":".InspectActivity",
     "state":"resumed","accessible":true,"children":[
  {"id":"v2","type":"view","class":"com.android.internal.policy.DecorView","bounds":[0,0,822,1782],"a11y":"v2",
      "children":[
   {"id":"v3","type":"view","class":"android.widget.LinearLayout","bounds":[0,0,822,1782],"layout":"screen_simple",
       "a11y":"v3","children":[
    {"id":"v5","type":"view","class":"android.widget.FrameLayout","resId":"android:id/content","bounds":[0,0,822,
        1782],"layout":"screen_simple","a11y":"v5","children":[
     {"id":"v6","type":"view","class":"androidx.compose.ui.platform.ComposeView","bounds":[0,0,822,300],"a11y":"v6",
         "children":[
      {"id":"v7","type":"view","class":"androidx.compose.ui.platform.AndroidComposeView","bounds":[0,0,822,300],
          "focusable":true,"a11y":"v7","compose":{"source":"layout","callsRev":13,
          "calls":{"g20":{"name":"ReusableComposeNode","file":"Layout.kt","line":128,
          "pkg":"androidx.compose.ui.layout","inline":true,"parent":"g21"},"g21":{"name":"Layout",
          "file":"BasicText.kt","line":164,"pkg":"androidx.compose.foundation.text","inline":true,"parent":"g22"},
          "g22":{"name":"BasicText","file":"InspectActivity.kt","line":79,"pkg":"dev.apksim.composeapp",
          "scope":true,"parent":"g23"},"g23":{"name":"Counter","file":"InspectActivity.kt","line":68,
          "pkg":"dev.apksim.composeapp","scope":true,"parent":"g17"},"g17":{"name":"ReusableComposeNode",
          "file":"Layout.kt","line":85,"pkg":"androidx.compose.ui.layout","inline":true,"parent":"g18"},
          "g18":{"name":"Layout","file":"Row.kt","line":101,"pkg":"androidx.compose.foundation.layout",
          "inline":true,"parent":"g19"},"…":"50 more"},"counts":{"g22":[2,0],"g23":[2,0]}},"children":[
       {"id":"c216","type":"compose","bounds":[0,0,822,300],"modifiers":["AndroidComposeView$root$1$1",
           "FocusOwnerImpl$modifier$1","AndroidDragAndDropManager$modifier$1"],"semantics":{},"a11y":"v7",
           "children":[
        {"id":"c217","type":"compose","bounds":[0,0,822,300],"name":"Column","src":"InspectActivity.kt:65",
            "call":"g1","modifiers":["SystemInsetsPaddingModifierElement","BackgroundElement"],"semantics":{},
            "a11y":"c217","children":[
         {"id":"c218","type":"compose","bounds":[0,48,822,164],"name":"AndroidView","src":"InspectActivity.kt:66",
             "call":"g14","modifiers":["FillElement","FocusGroupPropertiesElement","FocusTargetElement",
             "FocusTargetPropertiesElement","FocusTargetInteropElement","NestedScrollElement",
             "AppendedSemanticsElement","PointerInteropFilter","DrawBehindElement","OnGloballyPositionedElement",
             "BringIntoViewElement"],"semantics":{"merges":true},"a11y":"c218","children":[
          {"id":"v8","type":"view","class":"androidx.compose.ui.viewinterop.ViewFactoryHolder","bounds":[0,48,822,
              164],"interop":true,"a11y":"v8","children":[
           {"id":"v9","type":"view","class":"android.widget.LinearLayout",
               "resId":"dev.apksim.composeapp:id/inspect_header","bounds":[0,48,822,164],"layout":"inspect_header",
               "a11y":"v9","children":[
            {"id":"v10","type":"view","class":"android.widget.TextView",
                "resId":"dev.apksim.composeapp:id/inspect_title","bounds":[16,56,201,94],"text":"Inspect header",
                "layout":"inspect_header","a11y":"v10"},
            {"id":"v11","type":"view","class":"android.widget.FrameLayout",
                "resId":"dev.apksim.composeapp:id/inspect_included","bounds":[16,98,254,131],
                "layout":"inspect_included","a11y":"v11","children":[
             {"id":"v12","type":"view","class":"android.widget.TextView",
                 "resId":"dev.apksim.composeapp:id/inspect_included_text","bounds":[16,98,254,131],
                 "text":"from inspect_included","desc":"included text","layout":"inspect_included","a11y":"v12"}
            ]},
            "… 1 more"
           ]}
          ]}
         ]},
         {"id":"c219","type":"compose","bounds":[0,164,822,244],"name":"Row","src":"InspectActivity.kt:67",
             "call":"g17","modifiers":["FillElement","SizeElement"],"children":[
          {"id":"c220","type":"compose","bounds":[0,164,144,229],"name":"BasicText","src":"InspectActivity.kt:79",
              "call":"g20","modifiers":["TestTagElement","ClickableElement","BackgroundElement","PaddingElement",
              "TextStringSimpleElement"],"semantics":{"testTag":"inspect_count","text":"Count 2","clickable":true,
              "merges":true},"a11y":"c220"}
         ]},
         "… 1 more"
        ]}
       ]},
       "… 1 more"
      ]}
     ]}
    ]},
    "… 1 more"
   ]},
   "… 1 more"
  ]}
 ]}
]}
```

Top level:

| Key | Meaning |
|---|---|
| `rev` | The revision this tree is of |
| `frame` | Frames the instance had drawn when it was taken |
| `display` | `width`, `height` in pixels and `density` (pixels per dp) |
| `activity` | The top activity's class |
| `nodes` | How many nodes the tree has, windows included |
| `compose.names` | `on`, `off` or `unavailable`; `namesNote` says how to turn them on or why they cannot be had |
| `compose.namesPending` | `true` while names are still being read: ask again (the revision moves by itself until they are complete) |
| `compose.recompositions` | `on`, `off` or `unavailable`; `recompositionsNote` when unavailable |
| `unavailable` | A list of sentences, each naming something this tree could not give and why (a minified build's layout nodes; a view whose own getter threw while it was read). Absent when nothing is missing |
| `windows` | The windows, bottom to top |

A node has only the keys that differ from a plain, visible, enabled node: a missing boolean is `false` (or `true`
for `enabled`), a missing `alpha` or `scale` is 1, a missing `visibility` is `visible`.

Every node:

| Key | Meaning |
|---|---|
| `id` | `w12` a window, `v12` a view, `c345` a Compose layout node, `v12:7` a node view `v12` publishes. Stable for as long as the node lives; see [Ids](#ids) |
| `type` | `window`, `view`, `compose` or `virtual` |
| `bounds` | `[left, top, right, bottom]` on the screen, in pixels, after every transform above the node |
| `children` | The nodes inside, in drawing order (the last is on top unless `z` says otherwise) |

A window (`type` `window`; its one child is its root view, which has the same number: `w12` holds `v12`):

| Key | Meaning |
|---|---|
| `class` | The root view's class |
| `windowType` | `WindowManager.LayoutParams.type`: 1 an activity, 2 a dialog, 1000-1999 a popup or other sub-window, 2005 a toast |
| `title` | The window's title |
| `activity`, `state` | For an activity's window: its short class name and `resumed`, `paused`, `stopped`... |
| `focused` | The window has window focus |
| `accessible` | The window is one `nodes` reports (the top windows a user can reach) |
| `visibility` | `invisible` or `gone` for a window that is not shown (a stopped activity's). Its views are left out unless `ui tree all` asks for them |

A view (`type` `view`):

| Key | Meaning |
|---|---|
| `class` | The view's class |
| `resId` | Its id's resource name, `package:id/name` |
| `layout` | The layout resource it was inflated from (entry name, as in `R.layout.NAME`); see [XML provenance](#xml-provenance) |
| `visibility` | `invisible` or `gone` |
| `alpha`, `translation` `[x, y]`, `scale` `[x, y]`, `rotation` (degrees), `elevation`, `z` (elevation plus translationZ) | The view's own transform properties |
| `clickable`, `longClickable`, `onClick` | `onClick`: a click listener is set (a view can be clickable without one) |
| `focusable`, `focused`, `enabled` (only `false`), `selected` |  |
| `text`, `hint`, `desc` | A TextView's text and hint, the content description. Text is cut at 300 characters (`ui node` has all of it); a password field's is `•••` and it has `password: true` |
| `interop` | The view is an `AndroidView`'s holder: its parent in the tree is the Compose layout node it sits in |
| `a11y` | The view's node in `nodes tree ids`; see [Joining to `nodes`](#joining-to-nodes) |
| `compose` | On a Compose host (`AndroidComposeView`): what its `compose` children are; see below |

A Compose layout node (`type` `compose`):

| Key | Meaning |
|---|---|
| `placed` | `false`: the node was measured but not placed (not on screen) |
| `attached` | `false`: the node is in the tree but out of the layout: an item a lazy list keeps for reuse, or one being disposed. It has no bounds (`[0,0,0,0]`) and no semantics, and neither have the nodes under it |
| `z` | Its `zIndex` among its siblings |
| `modifiers` | The classes of its modifier chain, outermost first (`PaddingElement`, `BackgroundElement`, `ClickableElement`...). Values: `ui node` |
| `semantics` | Present when the node has a semantics modifier. Any of `testTag`, `role`, `text`, `desc`, `stateDesc`, `toggle` (`On`, `Off`, `Indeterminate`), `paneTitle`, `selected`, `clickable`, `longClickable`, `enabled` (only `false`), `focused`, `editable`, `password`, `heading`, `scrollable`, `hidden`, `merges` (it merges its descendants' semantics: the unit accessibility and tests see), `clears` |
| `name`, `src` | With names on: the composable a developer would name this node by and its call site, `Text` and `Home.kt:120` |
| `call` | With names on: the id of the node's innermost call in the host's `calls` table (`g57`) |
| `a11y` | The node's id in `nodes tree ids`, when Compose publishes it to accessibility |

Bounds of a layout node are its layout bounds: the box its parent placed it in, modifiers included, mapped through
any `graphicsLayer` above it. They are not the accessibility bounds `nodes` reports, which Compose grows to the
minimum touch target for small clickable nodes.

Virtual nodes Compose inserts for its own bookkeeping are skipped (their children take their place), as Layout
Inspector does. An `AndroidView` appears as a `view` child of the layout node that holds it, and that view's
subtree goes on as views (which may hold further Compose hosts).

A node a view publishes to accessibility itself (`type` `virtual`), without being Compose's: a chart's bars, everything on a Flutter screen.
It has `bounds`, `semantics` (as above) and `a11y`, its own id; the view's nodes follow its child views.

### Flutter and other views with nodes of their own

A Flutter app is one view, which has Dart build the tree of what it shows only while accessibility is on. The first command that
reads the tree (`ui tree`, `at`, `find` or `node`, `nodes`, `tap-text`, `wait until`, `a11y`, `uiautomator dump`) while such a view is on the screen therefore **turns
accessibility on in the app and leaves it on** until the process ends, then waits for the first tree (3 s at most) before it answers. The log says so
(`[apksim] accessibility is on from here: ...`), and `screenreader status`. The app sees `AccessibilityManager.isEnabled()`
true, with no service and no touch exploration, as with `uiautomator` on a device; from then on it builds the tree with
each frame, so measure its frames in a run that asked for none. Nothing else turns it on: not a launch, `shot`, `settle`, `viewtree` or a recording.
The framework's views and Compose publish their nodes at all times, and an app of only those is never told. A view of the app's own (or a
library's) that overrides `getAccessibilityNodeProvider`, such as a chart, counts as Flutter's does: accessibility is turned on if it answers
null, and if it has no nodes the first query waits those 3 s, once for each such class. `wait until` waits within its own timeout instead, also for such a
view that is shown only later. A view that throws as it is asked is not waited for.

### The `compose` object of a host view

```json
"compose":{"source":"layout","callsRev":8898,"calls":{...},"counts":{"g23":[3,0]}}
```

| Key | Meaning |
|---|---|
| `source` | `layout`: the children are Compose's layout nodes. `accessibility`: Compose's classes could not be read (a minified build), and the children are the nodes Compose publishes to accessibility. `none`: neither |
| `note` | Why the source is not `layout` |
| `stale` | With `accessibility`: these nodes are from an earlier frame (reading them ran out of its time slice; the next snapshot goes on) |
| `calls` | With names on: every composable call around this host's layout nodes, by id |
| `callsRev` | The revision `calls` last changed at. **`calls` is left out when your `since` is at or after `callsRev`**: keep the table you have. It is some hundred bytes a call (500 KB for a 1,000-node screen), which is why it is not sent with every tree |
| `counts` | With counts on: `{"g23":[compositions, skips]}` for every call that composed or was skipped since counting began or was reset. A call not listed has not run again |

A call in `calls`:

| Key | Meaning |
|---|---|
| `name` | The composable function's name. Absent for a group that is not a named call (a `key`, a lambda's restart group); then `key` is the compiler's group key |
| `file`, `line` | Where the call is written (the call site, 1-based) |
| `pkg` | The package of that file |
| `inline` | The composable is an inline function (`Column`, `Box`): it has no recompose scope of its own |
| `scope` | The call has a recompose scope: it can recompose by itself, and counts can be attributed to it |
| `parent` | The call that contains this one. Follow `parent` from a node's `call` to walk outwards to the root; a subcomposition (a lazy list's item, `SubcomposeLayout`) continues at the call of the node that hosts it |

Which call names a node: among the calls between the node and the layout node around it, the innermost one written
outside the libraries (`androidx.`, `kotlin.`, `kotlinx.`, `com.google.accompanist.`): `Text` at `Home.kt:120`, not
the `Layout` inside `BasicText` inside it. A node inside a library's own composable (the `Box` inside
`FloatingActionButton`) takes the outermost call of its segment and that library file's line. The composable *tree*
that Layout Inspector draws is `calls` followed along `parent`; the layout node tree is what is on screen.

## Ids

- A view's number is given the first time the inspection sees the view and stays with that object until it is
  garbage. A view re-created by `recreate` or a configuration change is a new view with a new number.
- A window has its root view's number.
- A layout node's number is Compose's own `semanticsId` for it, which is also its accessibility node id. It stays
  the same while the node is in the composition. A node a lazy list reuses for another item gets a new one (Compose
  renews it on reuse), which is what a client wants: it is another item.
- A call's number is tied to the group in Compose's slot table and stays the same across recompositions and across
  the table being read again. A call that leaves the composition and comes back is a new call.
- Numbers are never given twice within a run. Nothing is promised across runs.

## Joining to `nodes`

`nodes tree ids` adds a ninth field to each `nodes tree` record: the id of the same node in `ui tree`.

| Field | Meaning |
|---|---|
| `v12` | The accessibility node of view `v12` (its `a11y` in `ui tree` is `v12` too) |
| `c345` | A node Compose publishes: layout node `c345` |
| `v12:7` | Virtual node 7 of another view's own accessibility provider (`type` `virtual` in `ui tree`) |

A Compose host's root layout node has `"a11y":"v21"`, the host view's node, because Compose publishes its root as
the view itself. A layout node without `a11y` is not in the accessibility tree (no semantics, or merged into an
ancestor that has `merges`).

## XML provenance

`layout` on a view is the layout resource whose XML has the view's tag: the framework records it at inflation
(`View.getSourceLayoutResId`), in every build, with nothing to turn on. A view from `<include layout="@layout/b"/>`
in `a.xml` says `b`, and so do the children of a `<merge>` root in `b`; the views written in `a.xml` say `a`. Views
made in code, and Compose hosts created by `setContent`, have no `layout`. `ui node` gives the full name,
`package:layout/name`.

Not available: the line in the XML, and which `<include>` chain led to a layout (the view says only the innermost
file). The framework keeps neither.

`ui attributes on` makes the framework also record, for each view inflated afterwards, the attributes its tag set.
`ui node` then has `attributes` (as written: `"layout_width":"wrap_content"`, `"text":"Inspect header"`,
`"id":"@package:id/inspect_title"`), `resolvedResources` (each resource a styled attribute resolved to, theme and
style defaults included, by resource name), and `style` when the tag had one.

## Details: `ui node ID`

A view:

```json
{"rev":13,"id":"v10","type":"view","class":"android.widget.TextView","classes":["android.view.View"],
    "resId":"dev.apksim.composeapp:id/inspect_title","layout":"dev.apksim.composeapp:layout/inspect_header",
    "bounds":[16,56,201,94],"frame":[16,8,201,46],"measured":[185,38],"padding":[0,0,0,0],"scroll":[0,0],
    "minimumSize":[0,0],"visibility":"visible","shown":true,"transform":{"alpha":1,"translation":[0,0,0],"scale":[1,
    1],"rotation":[0,0,0],"pivot":[92.5,19],"elevation":0},
    "layoutParams":{"class":"android.widget.LinearLayout$LayoutParams","width":"wrap_content",
    "height":"wrap_content","margins":[0,0,0,4],"gravity":"none"},"background":null,"foreground":null,
    "flags":{"clickable":false,"longClickable":false,"onClick":false,"contextClickable":false,"focusable":false,
    "focusableInTouchMode":false,"focused":false,"enabled":true,"selected":false,"activated":false,"pressed":false,
    "hovered":false,"laidOut":true,"attached":true,"layoutRequested":false,"dirty":false,"clipToOutline":false,
    "fitsSystemWindows":false,"hasOverlappingRendering":false,"importantForAccessibility":true,"keepScreenOn":false,
    "layoutDirection":"ltr","layerType":"none"},"text":{"text":"Inspect header","sizePx":28,"sizeSp":14,
    "color":"#ffffffff","style":"normal","weight":400,"gravity":"start|top","lines":1,"truncated":false,
    "lineSpacing":0,"lineSpacingMultiplier":1,"letterSpacing":0,"allCaps":false,"selectable":false,
    "editable":false},"attributes":{"textSize":"14.0sp","textColor":"#ffffffff",
    "id":"@dev.apksim.composeapp:id/inspect_title","layout_width":"wrap_content","layout_height":"wrap_content",
    "layout_marginBottom":"2.0dip","text":"Inspect header"},
    "resolvedResources":{"android:dimen/config_scrollbarSize":"4.0dip",
    "android:drawable/scrollbar_handle_material":"res/drawable/scrollbar_handle_material.xml",
    "dev.apksim.composeapp:id/inspect_title":"false","android:dimen/handwriting_bounds_offset_left":"10.0dip",
    "android:dimen/handwriting_bounds_offset_top":"40.0dip",
    "android:dimen/handwriting_bounds_offset_right":"10.0dip",
    "android:dimen/handwriting_bounds_offset_bottom":"40.0dip"},"attributeSources":{}}
```

`classes` is the superclass chain up to `View`. `frame` is the view's box in its parent, `bounds` on the screen.
`layoutParams` has the params' class, `width`/`height` (`match_parent`, `wrap_content` or pixels), `margins`
`[left, top, right, bottom]` and whatever else that params class declares in public fields (`gravity`, `weight`,
rules...). `background` and `foreground` summarise the drawable (class, a colour as `#aarrggbb`, corner radii,
stroke, the bitmap's size...) or are `null`. `text` on a TextView has the text attributes (sizes in px and sp,
colour, style and weight, gravity, lines, ellipsize, spacing). `attributes`: see above.

A Compose layout node:

```json
{"rev":13,"id":"c220","type":"compose","bounds":[0,164,144,229],"size":[144,65],"placed":true,"attached":true,
    "host":"v7","measurePolicy":"androidx.compose.foundation.text.EmptyMeasurePolicy",
    "modifiers":[{"name":"TestTagElement","class":"androidx.compose.ui.platform.TestTagElement","bounds":[0,164,144,
    229],"inspectorName":"testTag","values":{"tag":"inspect_count"}},{"name":"ClickableElement",
    "class":"androidx.compose.foundation.ClickableElement","bounds":[0,164,144,229],"inspectorName":"clickable",
    "values":{"enabled":"true","onClick":"λ dev.apksim.composeapp.InspectActivityKt$$ExternalSyntheticLambda6",
    "onClickLabel":"null","role":"null","interactionSource":"null","indicationNodeFactory":"null"}},
    {"name":"BackgroundElement","class":"androidx.compose.foundation.BackgroundElement","bounds":[0,164,144,229],
    "inspectorName":"background","value":"Color(0.18039216, 0.49019608, 0.19607843, 1.0, sRGB IEC61966-2.1)",
    "values":{"color":"Color(0.18039216, 0.49019608, 0.19607843, 1.0, sRGB IEC61966-2.1)",
    "shape":"RectangleShape"}},{"name":"PaddingElement","class":"androidx.compose.foundation.layout.PaddingElement",
    "bounds":[0,164,144,229],"inspectorName":"padding","values":{"horizontal":"12.0.dp","vertical":"8.0.dp"}},
    {"name":"TextStringSimpleElement","class":"androidx.compose.foundation.text.modifiers.TextStringSimpleElement",
    "bounds":[24,180,120,213],"inspectorName":"TextStringSimpleElement"}],"semantics":{"testTag":"inspect_count",
    "text":"Count 2","clickable":true,"merges":true},"semanticsProperties":{"SetTextSubstitution":"action",
    "OnClick":"action","ShowTextSubstitution":"action","GetTextLayoutResult":"action",
    "ClearTextSubstitution":"action","Focused":"false","TestTag":"inspect_count","Shape":"RectangleShape",
    "Text":"[Count 2]","RequestFocus":"action"},"calls":[{"id":"g17","name":"ReusableComposeNode",
    "file":"Layout.kt","line":85,"pkg":"androidx.compose.ui.layout","inline":true},{"id":"g23","name":"Counter",
    "file":"InspectActivity.kt","line":68,"pkg":"dev.apksim.composeapp","compositions":2,"skips":0},{"id":"g22",
    "name":"BasicText","file":"InspectActivity.kt","line":79,"pkg":"dev.apksim.composeapp","compositions":2,
    "skips":0},{"id":"g21","name":"Layout","file":"BasicText.kt","line":164,
    "pkg":"androidx.compose.foundation.text","inline":true},{"id":"g20","name":"ReusableComposeNode",
    "file":"Layout.kt","line":128,"pkg":"androidx.compose.ui.layout","inline":true}],"name":"BasicText",
    "src":"InspectActivity.kt:79","parametersOf":"BasicText","parameters":[{"name":"text","value":"Count 2"},
    {"name":"modifier","value":"[androidx.compose.ui.platform.TestTagElement@301b3724, androidx.compose.foundati…"},
    {"name":"style","value":"TextStyle(color=Color(0.0, 0.0, 0.0, 0.0, None), brush=null, alpha=NaN, fontSize…"},
    {"name":"onTextLayout","value":"null"},{"name":"overflow","type":"androidx.compose.ui.text.style.TextOverflow",
    "value":"1"},{"name":"softWrap","value":"true"},{"name":"maxLines","value":"2147483647"},{"name":"minLines",
    "value":"1"},{"name":"color","value":"null"},{"name":"autoSize","value":"null"}]}
```

`modifiers` has, for each modifier in the chain, its class, the box of that modifier's own layer (so the padding
a `PaddingElement` adds is the difference to the next one), and, where the modifier describes itself to Compose's
inspector (`InspectableValue`), `inspectorName` and its `value` or `values`. `semanticsProperties` is every
semantics property by name, actions as `"action"` (with their label when they have one). `calls` is the chain of
calls around the node, outermost first, each with `compositions` and `skips` when counts are on.
`parametersOf` and `parameters` are the arguments of the innermost call that has a recompose scope, read from the
scope's captured values: `name`, `value` (as text; a lambda as `λ Class`), and `type` where the compiler recorded
one. `parametersNote` says why when there are none (an inline composable has no captured arguments; a composable
that never recomposed alone may have none either).

## Hit test: `ui at X Y`

```json
{"rev":13,"point":[72,196],"id":"c220","path":["w2","v2","v3","v5","v6","v7","c216","c217","c219","c220"],
    "node":{"id":"c220","type":"compose","bounds":[0,164,144,229],"name":"BasicText","src":"InspectActivity.kt:79",
    "call":"g20","modifiers":["TestTagElement","ClickableElement","BackgroundElement","PaddingElement",
    "TextStringSimpleElement"],"semantics":{"testTag":"inspect_count","text":"Count 2","clickable":true,
    "merges":true},"a11y":"c220"}}
```

`id` is the frontmost deepest node whose bounds contain the point, `path` its ancestors from the window down,
`node` the node as the tree has it (without children), `others` the further nodes under the point, front to back,
each with its path. Windows are tried top to bottom; a window with nothing at the point (a popup's margin) lets the
one below answer. Front to back means: higher `z` first, then the later child. Nodes that are not shown or not
placed do not count, and a view group that draws nothing and takes no click (a full-size container laid over the
content) is passed over when something else is under the point. `"id":null` when nothing is there.

## Recomposition counts

```
ui recompositions on      count from now (turns names on; `recreate` for a screen composed before)
ui recompositions reset   zero every count
ui recompositions off     stop counting
```

A composition is one run of a composable's body that Compose reports to its observer (in practice the
recompositions: what a call's first composition did is usually before its host was counted); a skip is one time
Compose came to the call and did not run it because its inputs had not changed. Counts are per call (per place in the composition, as Layout
Inspector's are), kept in the host's `counts` by call id, and a node's `call` and the calls' `parent` links tie them
to the tree. A host on screen at `ui recompositions on` is counted from then, a host that appears later (a new
screen) from its first frames (within 16 frames), so its very first composition is usually not in the counts.
Counting uses Compose's own
`CompositionObserver` (Compose runtime 1.9 and later; before that, `"recompositions":"unavailable"`). Off, nothing
is registered with Compose and nothing is counted.

## Minified builds

Nothing fails; the tree says what it could not get.

| | Debug or unminified | R8 (minified) |
|---|---|---|
| Windows, views, bounds, text, `layout`, `ui node` of a view, hit test | yes | yes (the app's own view classes have their obfuscated names) |
| Compose layout nodes, modifiers, `ui node` of a layout node | yes | no: `"source":"accessibility"`, and each host's children are the nodes Compose publishes to accessibility (bounds are accessibility bounds; `semantics` has `text`, `desc`, `role` as a class name, `clickable`...), with the same ids as `nodes tree ids`. `unavailable` says so |
| Composables' names, call sites, `calls` | yes, after `ui names on` | no: R8 strips source information. `ui names on` answers `{"names":"unavailable","note":...}` |
| Recomposition counts | yes | no: `"recompositions":"unavailable"` |
| XML attributes | yes | yes |

An app with no Compose has `names` `unavailable` and loses nothing else. Reads of Compose's internals are by
reflection, resolved once per app and checked: a class or member that is not there turns that part off with a
sentence in `unavailable` (or a host's `note`), and an exception while reading one host is caught there and reported
the same way: that snapshot has the host's accessibility nodes, and the next one tries the layout nodes again (five
failures in a row end the trying). The app's own code is never called except for views' getters and, in `ui node`,
`toString` of the values shown.

## What it costs

Measured on an M-series Mac, headless, release build with the AOT cache, the test app, with
`python3 scripts/drive.py PORT frames fps` and `ui` before and after 8 s windows, three interleaved rounds each of
no client and a client polling `ui tree since=REV` ten times a second:

| Screen | Client | Frame interval p50 / p95 / p99 (ms) | Longest interval (ms) | Snapshot, main thread: average (longest), ms | A tree |
|---|---|---|---|---|---|
| Shader tab: 66 nodes, a full-screen shader at 120 fps | none | 8.1-8.2 / 9.5-10.4 / 10.0-11.6 | 12-25 | | |
| | 10 Hz | 8.1-8.2 / 9.9-10.1 / 11.0-11.5 | 17-19 (41 once: the run's first snapshot) | 0.26-0.28 (0.9; 40 for the first) | 10 KB |
| `apksim://inspect?spin=1`: 1,048 nodes, an animation that only draws | none | 8.1-8.2 / 9.6-9.9 / 10.6-11.1 | 12-22 | | |
| | 10 Hz | 8.1 / 9.8-10.1 / 11.0 | 11-19 | 0.9-1.2 (4.7) | 141 KB |
| The same with `&tick=1` (a recomposition every frame), names and counts on | none | 8.1-8.2 / 9.7-10.3 / 10.8-11.7 | 12-18 | | |
| | 10 Hz | 8.1-8.2 / 9.7-10.0 / 10.5-11.0 | 12-17 | 0.9-1.7 (2.0 in most rounds; 6 to 12 a few times) | 213 KB |
| | 30 Hz | 8.2 / 9.8-10.0 / 10.6-10.9 | 12-14 | 0.9-1.0 (3.1) | 211 KB |
| The R8 build of the same screen (770 accessibility nodes) | none | 8.1-8.2 / 10.0-10.3 / 10.8-11.2 | 12-14 | | |
| | 10 Hz | 8.2 / 10.4-10.6 / 11.5-11.7 | 13 (80 once: a host's first read) | 4.4-5.4 (7.1; 80 for the first) | 95 KB |

Every row ran at 119.5 to 120.0 frames a second (118.6 in the round with the 80 ms read). The machine was busy with
other work during the runs (load average 6 to 8), which is where the spread between rounds of the same row comes
from: the rows with and without a client are within it of each other. Three things do cost a frame, once each:

- **The first snapshot of a run** is slow (15 to 45 ms; the code has not been compiled yet). Ask for a tree once
  when attaching, before following an animation.
- **A new screen** of 1,000 nodes: its first snapshot reads every node afresh (3 to 8 ms), at the moment the app's
  own frames are long. Opening that screen eight times, the longest frame interval was 11 to 21 ms with no client
  and 15 to 31 ms with a 10 Hz client; p95 and p99 were the same. A snapshot is put off, up to three frames, when
  the frame just drawn took more than 3.5 ms (`captures.putOff` counts them).
- **A minified app's Compose host** is read through accessibility in one go the first time (13 ms for 770 nodes
  once warm), then in 1.5 ms slices while the app draws, the tree showing the last complete read as `stale`.

`ui` reports the cost itself:

```json
{"rev":13,"names":"on","recompositions":"on","attributes":"on","captures":{"count":1,"afterAFrame":0,"putOff":0,"lastUs":19057,"avgUs":19057,"maxUs":19057,"lastJsonUs":885,"avgWaitUs":139,"nodes":31}}
```

`captures.count` snapshots were taken, `afterAFrame` of them in the slack after a drawn frame (the rest on a still
screen), `putOff` times one let a long frame pass first, `avgUs`/`maxUs`/`lastUs` the main-thread time of a snapshot, `lastJsonUs` the control thread's time to write
one, `avgWaitUs` how long a request waited for its frame, `nodes` the last tree's size.

What a client should also know:

- A snapshot's main-thread time grows with the node count: about 1 µs a node. It is taken after the frame, so it
  fits wherever the app's own frame leaves that much of the 8.3 ms: at 1,000 nodes, about 1 ms. An app whose frames
  already use nearly the whole interval will see a refresh push the next frame late; poll less often there.
- With names on, the first snapshots of a newly composed screen read its calls in 1.5 ms slices
  (`namesPending`); a 1,000-node screen is named within about ten polls.
- The inspection being off costs a field write a frame. With counts on, each composable that runs costs one call
  through the observer (about 0.2 µs).

## Not done

- No push or subscribe channel and no diffs (see [Following a screen](#following-a-screen-rev-and-since) for why).
- No subtree request: `ui tree` is always the whole tree.
- Minified Compose is not read structurally. Its layout nodes could be found by shape rather than by name, but a
  wrong guess would show a wrong tree; the accessibility nodes are right by construction.
- A mapping file is not used: obfuscated class names (views, modifiers) are given as they are.
- A view's XML line number and its `<include>` chain (the framework keeps neither).
- Why a composable recomposed (which argument changed): counts and skips only.
- Not in test runs (`--instrument`), which have no control loop, and not in `apksim serve` tabs.
