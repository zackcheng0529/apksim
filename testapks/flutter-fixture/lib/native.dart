// What crosses to Kotlin (android/app/src/main/kotlin): channels, platform views, external textures.
import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';

import 'main.dart';

const calls = MethodChannel('fixture/calls');
const ticks = EventChannel('fixture/ticks');

class ChannelsPage extends StatefulWidget {
  const ChannelsPage({super.key});
  @override
  State<ChannelsPage> createState() => _ChannelsPageState();
}

class _ChannelsPageState extends State<ChannelsPage> {
  final lines = <String>[];

  void note(String key, Object? value) {
    say('channels', key, value);
    if (mounted) setState(() => lines.add('$key: $value'));
  }

  @override
  void initState() {
    super.initState();
    run();
  }

  Future<void> run() async {
    calls.setMethodCallHandler((c) async => 'dart heard ${c.method}(${c.arguments})');
    // Every type the standard codec carries, there and back.
    final sent = <String, Object?>{
      'null': null,
      'bool': true,
      'int': 42,
      'long': 1 << 40,
      'double': 2.5,
      'string': 'é 漢 😀',
      'bytes': Uint8List.fromList([1, 2, 255]),
      'ints': Int32List.fromList([1, -2]),
      'doubles': Float64List.fromList([0.5, -1.5]),
      'list': [1, 'two', null],
      'map': {
        'a': 1,
        'b': [true],
      },
    };
    await attempt('echo', () async {
      final back = await calls.invokeMapMethod<String, Object?>('echo', sent);
      return mapEquals(back!.map((k, v) => MapEntry(k, '$v')), sent.map((k, v) => MapEntry(k, '$v')))
          ? 'same'
          : 'differs: $back';
    });
    await attempt('types', () => calls.invokeMethod<String>('types', sent));
    await attempt('error', () async {
      try {
        await calls.invokeMethod<void>('fail');
        return 'none';
      } on PlatformException catch (e) {
        return '${e.code} ${e.message} ${e.details}';
      }
    });
    await attempt('missing', () async {
      try {
        await calls.invokeMethod<void>('nothing');
        return 'none';
      } on MissingPluginException {
        return 'MissingPluginException';
      }
    });
    await attempt('background', () => const MethodChannel('fixture/background').invokeMethod<String>('thread'));
    await attempt('reverse', () => calls.invokeMethod<String>('callBack'));
    await attempt('events', () async => (await ticks.receiveBroadcastStream(5).toList()).join(','));
    note('done', true);
  }

  Future<void> attempt(String key, Future<Object?> Function() what) async {
    try {
      note(key, await what().timeout(const Duration(seconds: 5)));
    } catch (e) {
      note(key, 'failed: $e');
    }
  }

  @override
  Widget build(BuildContext context) =>
      ListView(padding: const EdgeInsets.all(8), children: [for (final l in lines) Text(l)]);
}

/// A TextView of Android's, 300x150 dp in one flat colour, with a Flutter square drawn over its corner.
class PlatformViewPage extends StatelessWidget {
  const PlatformViewPage({super.key, required this.hybrid});

  /// true: hybrid composition (the view is in the activity's hierarchy and Flutter draws into views around it);
  /// false: AndroidView (the view is drawn into a texture).
  final bool hybrid;
  static const type = 'fixture/textview';

  @override
  Widget build(BuildContext context) {
    final route = hybrid ? 'hybridview' : 'platformview';
    final params = {'route': route, 'color': hybrid ? 0xFFFF80AB : 0xFFB388FF};
    void created(int id) => say(route, 'created', id);
    final gestures = <Factory<OneSequenceGestureRecognizer>>{Factory(EagerGestureRecognizer.new)};
    final Widget view = hybrid
        ? PlatformViewLink(
            viewType: type,
            surfaceFactory: (_, controller) => AndroidViewSurface(
              controller: controller as AndroidViewController,
              gestureRecognizers: gestures,
              hitTestBehavior: PlatformViewHitTestBehavior.opaque,
            ),
            onCreatePlatformView: (p) =>
                PlatformViewsService.initExpensiveAndroidView(
                    id: p.id,
                    viewType: type,
                    layoutDirection: TextDirection.ltr,
                    creationParams: params,
                    creationParamsCodec: const StandardMessageCodec(),
                    onFocus: () => p.onFocusChanged(true),
                  )
                  ..addOnPlatformViewCreatedListener(p.onPlatformViewCreated)
                  ..addOnPlatformViewCreatedListener(created)
                  ..create(),
          )
        : AndroidView(
            viewType: type,
            layoutDirection: TextDirection.ltr,
            creationParams: params,
            creationParamsCodec: const StandardMessageCodec(),
            gestureRecognizers: gestures,
            onPlatformViewCreated: created,
          );
    return Align(
      alignment: Alignment.topCenter,
      child: Spot(
        route,
        child: SizedBox(
          width: 300,
          height: 150,
          child: Stack(
            children: [
              Positioned.fill(child: view),
              Positioned(right: 0, bottom: 0, child: Container(width: 50, height: 50, color: const Color(0xFF311B92))),
            ],
          ),
        ),
      ),
    );
  }
}

/// An android.webkit.WebView as the webview_flutter package shows one: a platform view drawn into a texture, with
/// hybrid composition as the fallback. Kotlin loads a page of its own (no network) and says what its clients hear.
class WebViewPage extends StatelessWidget {
  const WebViewPage({super.key});
  static const type = 'fixture/webview';

  @override
  Widget build(BuildContext context) {
    final gestures = <Factory<OneSequenceGestureRecognizer>>{Factory(EagerGestureRecognizer.new)};
    return Column(
      children: [
        const Padding(padding: EdgeInsets.all(8), child: Text('Flutter above the page')),
        Expanded(
          child: Spot(
            'webview',
            child: PlatformViewLink(
              viewType: type,
              surfaceFactory: (_, controller) => AndroidViewSurface(
                controller: controller as AndroidViewController,
                gestureRecognizers: gestures,
                hitTestBehavior: PlatformViewHitTestBehavior.opaque,
              ),
              onCreatePlatformView: (p) =>
                  PlatformViewsService.initSurfaceAndroidView(
                      id: p.id,
                      viewType: type,
                      layoutDirection: TextDirection.ltr,
                      creationParams: const {'route': 'webview'},
                      creationParamsCodec: const StandardMessageCodec(),
                      onFocus: () => p.onFocusChanged(true),
                    )
                    ..addOnPlatformViewCreatedListener(p.onPlatformViewCreated)
                    ..addOnPlatformViewCreatedListener((id) => say('webview', 'created', id))
                    ..create(),
            ),
          ),
        ),
      ],
    );
  }
}

/// A 300x200 dp external texture that Kotlin draws into: left half and right half flat, a bar that moves every frame.
class TexturePage extends StatefulWidget {
  const TexturePage({super.key, required this.kind});

  /// "surfacetexture" (createSurfaceTexture) or "producer" (createSurfaceProducer: an ImageReader from API 29).
  final String kind;
  @override
  State<TexturePage> createState() => _TexturePageState();
}

class _TexturePageState extends State<TexturePage> {
  int? id;

  @override
  void initState() {
    super.initState();
    calls.invokeMethod<int>('openTexture', widget.kind).then((v) {
      say('texture', 'open', '${widget.kind} $v');
      if (mounted) setState(() => id = v);
    }, onError: (Object e) => say('texture', 'open', 'failed: $e'));
  }

  @override
  void dispose() {
    unawaited(calls.invokeMethod<void>('closeTexture'));
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Align(
    alignment: Alignment.topCenter,
    child: SizedBox(width: 300, height: 200, child: id == null ? null : Texture(textureId: id!)),
  );
}
