// apksim's Flutter regression app: one route per feature, each opened by a deep link (flutterfixture://app/counter), by
// FlutterActivity's own "route" extra (/counter) or from the list on the first screen. What a route sees it prints as
// "fixture ROUTE KEY=VALUE" (I/flutter in the log), and every route starts with a band in a colour of its own, so
// scripts/flutter-check.py can tell what ran from what was drawn. No packages, and no network but for the https
// route, which asks the address it is given.
import 'dart:ui' as ui;

import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';

import 'graphics.dart';
import 'input.dart';
import 'native.dart';
import 'system.dart';

/// Every line the check reads.
void say(String route, String key, Object? value) {
  // ignore: avoid_print
  print('fixture $route $key=$value');
}

typedef Page = ({String name, Color band, Widget Function(Map<String, String> args) build});

/// The routes. scripts/flutter-check.py reads the names and the bands' colours out of this table.
final List<Page> pages = [
  (name: 'counter', band: const Color(0xFF5E35B1), build: (_) => const CounterPage()),
  (name: 'list', band: const Color(0xFF00897B), build: (_) => const ListPage()),
  (name: 'text', band: const Color(0xFFC0CA33), build: (_) => const TextPage()),
  (name: 'animation', band: const Color(0xFFF4511E), build: (_) => const AnimationPage()),
  (name: 'dialog', band: const Color(0xFF3949AB), build: (_) => const DialogPage()),
  (name: 'channels', band: const Color(0xFF6D4C41), build: (_) => const ChannelsPage()),
  (name: 'platformview', band: const Color(0xFF00ACC1), build: (_) => const PlatformViewPage(hybrid: false)),
  (name: 'hybridview', band: const Color(0xFF7CB342), build: (_) => const PlatformViewPage(hybrid: true)),
  (name: 'webview', band: const Color(0xFF5D4037), build: (_) => const WebViewPage()),
  (name: 'texture', band: const Color(0xFFD81B60), build: (a) => TexturePage(kind: a['kind'] ?? 'surfacetexture')),
  (name: 'semantics', band: const Color(0xFF8E24AA), build: (_) => const SemanticsPage()),
  (name: 'images', band: const Color(0xFF1E88E5), build: (_) => const ImagesPage()),
  (name: 'glyphs', band: const Color(0xFF546E7A), build: (_) => const GlyphsPage()),
  (name: 'shader', band: const Color(0xFFFFB300), build: (_) => const ShaderPage()),
  (name: 'lifecycle', band: const Color(0xFF43A047), build: (_) => const LifecyclePage()),
  (name: 'files', band: const Color(0xFF795548), build: (_) => const FilesPage()),
  (name: 'isolate', band: const Color(0xFF9E9D24), build: (_) => const IsolatePage()),
  (name: 'metrics', band: const Color(0xFFE53935), build: (_) => const MetricsPage()),
  (name: 'clipboard', band: const Color(0xFF039BE5), build: (_) => const ClipboardPage()),
  (name: 'https', band: const Color(0xFF00796B), build: (a) => HttpsPage(url: a['url'] ?? '')),
];

const Color homeBand = Color(0xFF263238);

void main() {
  final binding = WidgetsFlutterBinding.ensureInitialized();
  // Kept for the process: the lifecycle route shows it, whichever route was open when a state came.
  AppLifecycleListener(onStateChange: LifecyclePage.heard);
  binding.addPostFrameCallback((_) => say('app', 'firstFrame', 'built'));
  binding.waitUntilFirstFrameRasterized.then((_) => say('app', 'firstFrame', 'rasterized'));
  binding.addSemanticsEnabledListener(() => say('app', 'semantics', binding.semanticsEnabled));
  // The engine's own times: a frame whose Dart half or raster half took far too long, and, once a second at most, how
  // old its vsync was when Dart began on it (a few ms; more means the vsync's clock is not the engine's).
  var saidOverhead = 0;
  binding.addTimingsCallback((all) {
    for (final t in all) {
      final build = t.buildDuration.inMilliseconds, raster = t.rasterDuration.inMilliseconds;
      if (build >= 100 || raster >= 100)
        say('app', 'slowFrame', '${t.frameNumber} build ${build}ms raster ${raster}ms');
    }
    final now = DateTime.now().millisecondsSinceEpoch;
    if (now - saidOverhead < 1000) return;
    saidOverhead = now;
    say('app', 'vsyncOverhead', '${all.last.vsyncOverhead.inMilliseconds}ms');
  });
  say('app', 'semantics', binding.semanticsEnabled);
  say('app', 'initialRoute', binding.platformDispatcher.defaultRouteName);
  runApp(const FixtureApp());
}

class FixtureApp extends StatelessWidget {
  const FixtureApp({super.key});

  /// "flutterfixture://app/counter?x=1" (the intent's data) and "/counter?x=1" (a pushed route) are the same page.
  static Route<void>? route(String? name) {
    final uri = Uri.parse(name ?? '/');
    final segments = uri.pathSegments.where((s) => s.isNotEmpty);
    final wanted = segments.isEmpty ? '' : segments.first;
    for (final p in pages) {
      if (p.name == wanted) {
        return MaterialPageRoute<void>(
          settings: RouteSettings(name: '/$wanted'),
          builder: (_) => Framed(title: p.name, band: p.band, child: p.build(uri.queryParameters)),
        );
      }
    }
    if (wanted.isNotEmpty) say('app', 'unknownRoute', name);
    return MaterialPageRoute<void>(
      settings: const RouteSettings(name: '/'),
      builder: (_) => const HomePage(),
    );
  }

  @override
  Widget build(BuildContext context) => MaterialApp(
    title: 'Flutter fixture',
    debugShowCheckedModeBanner: false,
    theme: ThemeData(colorSchemeSeed: homeBand, scaffoldBackgroundColor: Colors.white),
    navigatorObservers: [_Shown()],
    onGenerateRoute: (s) => route(s.name),
    onGenerateInitialRoutes: (name) {
      final asked = route(name)!;
      return [if (asked.settings.name != '/') route('/')!, asked];
    },
  );
}

class _Shown extends NavigatorObserver {
  /// "settled" when the page's transition is over, with the real time it took (300 to 450 ms on a device).
  void _whenSettled(Route<dynamic>? moving, AnimationStatus end, String? name) {
    final clock = Stopwatch()..start();
    void look(Duration _) {
      final animation = moving is ModalRoute ? moving.animation : null;
      if (animation == null || animation.status == end) return say('app', 'settled', '$name 0ms');
      late final AnimationStatusListener heard;
      heard = (status) {
        if (status != end) return;
        animation.removeStatusListener(heard);
        say('app', 'settled', '$name ${clock.elapsedMilliseconds}ms');
      };
      animation.addStatusListener(heard);
    }

    // Asked in the second frame: a pushed page is laid out offstage for one, with an animation that says "completed".
    WidgetsBinding.instance
      ..addPostFrameCallback((_) => WidgetsBinding.instance.addPostFrameCallback(look))
      ..scheduleFrame();
  }

  @override
  void didPush(Route<dynamic> route, Route<dynamic>? previousRoute) {
    say('app', 'shown', route.settings.name);
    _whenSettled(route, AnimationStatus.completed, route.settings.name);
  }

  @override
  void didPop(Route<dynamic> route, Route<dynamic>? previousRoute) {
    say('app', 'back', previousRoute?.settings.name);
    _whenSettled(route, AnimationStatus.dismissed, previousRoute?.settings.name);
  }
}

/// Says where its child's centre is, in the window's pixels, whenever that changes (once a transition is over): "fixture spot NAME=X,Y". The check
/// taps there, so it needs neither the accessibility tree (a case of its own) nor coordinates that move with a theme.
class Spot extends StatefulWidget {
  const Spot(this.name, {super.key, required this.child});
  final String name;
  final Widget child;
  @override
  State<Spot> createState() => _SpotState();
}

class _SpotState extends State<Spot> {
  String last = '';

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addPostFrameCallback(look);
  }

  void look(Duration _) {
    if (!mounted) return;
    final route = ModalRoute.of(context);
    final moving = [route?.animation, route?.secondaryAnimation].any((a) => a?.isAnimating ?? false);
    final box = context.findRenderObject() as RenderBox?;
    if (!moving && box != null && box.hasSize && box.attached) {
      final at = box.localToGlobal(box.size.center(Offset.zero)) * View.of(context).devicePixelRatio;
      final now = '${at.dx.round()},${at.dy.round()}';
      if (now != last) say('spot', widget.name, last = now);
    }
    WidgetsBinding.instance.addPostFrameCallback(look); // asks for no frame of its own
  }

  @override
  Widget build(BuildContext context) => widget.child;
}

/// A page under its band. The band is 24 dp high and as wide as the window.
class Framed extends StatelessWidget {
  const Framed({super.key, required this.title, required this.band, required this.child});
  final String title;
  final Color band;
  final Widget child;

  @override
  Widget build(BuildContext context) => Scaffold(
    body: SafeArea(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Container(height: 24, color: band),
          Padding(
            padding: const EdgeInsets.all(8),
            child: Text('route: $title', style: const TextStyle(fontSize: 18)),
          ),
          Expanded(child: child),
        ],
      ),
    ),
  );
}

class HomePage extends StatelessWidget {
  const HomePage({super.key});

  @override
  Widget build(BuildContext context) {
    MediaQuery.of(context); // said again when the window's metrics arrive, after the first build
    final view = View.of(context);
    say('app', 'display', '${view.display.refreshRate.round()}Hz dpr ${view.devicePixelRatio}');
    return Framed(
      title: 'home',
      band: homeBand,
      child: ListView(
        children: [
          for (final p in pages)
            ListTile(
              dense: true,
              title: Spot('home.${p.name}', child: Text(p.name)),
              onTap: () => Navigator.pushNamed(context, '/${p.name}'),
            ),
        ],
      ),
    );
  }
}

class CounterPage extends StatefulWidget {
  const CounterPage({super.key});
  @override
  State<CounterPage> createState() => _CounterPageState();
}

class _CounterPageState extends State<CounterPage> {
  int count = 0;

  @override
  Widget build(BuildContext context) => Stack(
    children: [
      Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text('count: $count', style: const TextStyle(fontSize: 28)),
          // One 40 dp square a tap, so the picture holds the count too.
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              for (var i = 0; i < count; i++) Container(width: 40, height: 40, color: const Color(0xFFFF00AA)),
            ],
          ),
        ],
      ),
      Positioned(
        right: 24,
        bottom: 24,
        child: Spot(
          'add',
          child: FloatingActionButton(
            tooltip: 'Add one',
            onPressed: () => setState(() => say('counter', 'count', ++count)),
            child: const Icon(Icons.add),
          ),
        ),
      ),
    ],
  );
}

/// The frames the engine asked for while something moved: how many, and the time from one to the next.
class FrameLog {
  FrameLog(this.route);
  final String route;
  final List<int> _at = [];
  static final Set<FrameLog> _running = {};
  static bool _hooked = false;

  void start() {
    _at.clear();
    _running.add(this);
    if (!_hooked) {
      _hooked = true;
      SchedulerBinding.instance.addPersistentFrameCallback((_) {
        final t = SchedulerBinding.instance.currentSystemFrameTimeStamp.inMicroseconds;
        for (final l in _running) {
          l._at.add(t);
        }
      });
    }
  }

  void stop() {
    if (!_running.remove(this) || _at.length < 2) return;
    final gaps = [for (var i = 1; i < _at.length; i++) _at[i] - _at[i - 1]]..sort();
    final seconds = (_at.last - _at.first) / 1e6;
    say(
      route,
      'frames',
      '${_at.length} in ${seconds.toStringAsFixed(2)}s median ${gaps[gaps.length ~/ 2]}us p90 ${gaps[gaps.length * 9 ~/ 10]}us max ${gaps.last}us, display ${ui.PlatformDispatcher.instance.displays.first.refreshRate.round()}Hz',
    );
  }
}

class ListPage extends StatefulWidget {
  const ListPage({super.key});
  @override
  State<ListPage> createState() => _ListPageState();
}

class _ListPageState extends State<ListPage> {
  final log = FrameLog('list');

  @override
  Widget build(BuildContext context) => NotificationListener<ScrollNotification>(
    onNotification: (n) {
      if (n is ScrollStartNotification) {
        say('list', 'scrollStart', n.metrics.pixels.round());
        log.start();
      } else if (n is ScrollEndNotification) {
        log.stop();
        say('list', 'offset', n.metrics.pixels.round());
      }
      return false;
    },
    child: ListView.builder(
      itemCount: 1000,
      itemExtent: 64,
      itemBuilder: (_, i) => Container(
        color: i.isEven ? const Color(0xFFE0F2F1) : const Color(0xFFFFF3E0),
        padding: const EdgeInsets.symmetric(horizontal: 16),
        child: Row(
          children: [
            Container(width: 40, height: 40, color: Color(0xFF000000 | (i * 2654435 & 0xFFFFFF))),
            const SizedBox(width: 16),
            Text('Row $i'),
          ],
        ),
      ),
    ),
  );
}

class AnimationPage extends StatefulWidget {
  const AnimationPage({super.key});
  @override
  State<AnimationPage> createState() => _AnimationPageState();
}

/// Never at rest: a square goes round and a counter counts frames. Its FrameLog line comes every second.
class _AnimationPageState extends State<AnimationPage> with SingleTickerProviderStateMixin {
  late final Ticker ticker;
  final log = FrameLog('animation');
  int frames = 0, seconds = 0;
  double turn = 0;

  @override
  void initState() {
    super.initState();
    log.start();
    ticker = createTicker((t) {
      if (t.inSeconds != seconds) {
        seconds = t.inSeconds;
        log.stop();
        log.start();
      }
      setState(() {
        frames++;
        turn = t.inMicroseconds / 2e6 * 2 * 3.14159265;
      });
    })..start();
  }

  @override
  void dispose() {
    log.stop();
    ticker.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Column(
    children: [
      Text('frames: $frames', style: const TextStyle(fontSize: 28)),
      const SizedBox(height: 80),
      Transform.translate(
        offset: ui.Offset.fromDirection(turn, 60),
        child: Container(width: 80, height: 80, color: const Color(0xFFFF6600)),
      ),
    ],
  );
}

class DialogPage extends StatelessWidget {
  const DialogPage({super.key});

  @override
  Widget build(BuildContext context) => Column(
    children: [
      Spot(
        'openDialog',
        child: FilledButton(
          onPressed: () async {
            say('dialog', 'opened', 'dialog');
            final answer = await showDialog<String>(
              context: context,
              builder: (c) => AlertDialog(
                title: const Text('Keep it?'),
                content: Container(height: 100, color: const Color(0xFF00C853)),
                actions: [
                  TextButton(onPressed: () => Navigator.pop(c, 'no'), child: const Text('No')),
                  Spot(
                    'yes',
                    child: TextButton(onPressed: () => Navigator.pop(c, 'yes'), child: const Text('Yes')),
                  ),
                ],
              ),
            );
            say('dialog', 'dialogAnswer', answer);
          },
          child: const Text('Open dialog'),
        ),
      ),
      const SizedBox(height: 16),
      Spot(
        'openSheet',
        child: FilledButton(
          onPressed: () async {
            say('dialog', 'opened', 'sheet');
            final answer = await showModalBottomSheet<String>(
              context: context,
              builder: (c) => SizedBox(
                height: 300,
                width: double.infinity,
                child: Column(
                  mainAxisAlignment: MainAxisAlignment.center,
                  children: [
                    Container(height: 100, width: 200, color: const Color(0xFFAA00FF)),
                    TextButton(onPressed: () => Navigator.pop(c, 'done'), child: const Text('Done')),
                  ],
                ),
              ),
            );
            say('dialog', 'sheetAnswer', answer);
          },
          child: const Text('Open sheet'),
        ),
      ),
    ],
  );
}
