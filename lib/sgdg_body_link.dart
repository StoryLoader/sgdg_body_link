import 'dart:async';

import 'package:flutter/services.dart';

/// Whether the health store can be used on this phone.
enum BodyStore {
  /// Ready to ask for permission or read.
  ready,

  /// Health Connect has to be installed or updated first (Android 13 and below).
  needsUpdate,

  /// Not available on this phone.
  none,
}

/// One workout found in the health store. Times are UTC milliseconds.
class BodyWorkout {
  const BodyWorkout({
    required this.id,
    required this.start,
    required this.end,
    required this.type,
    required this.source,
    this.title = '',
    this.device = '',
    this.distanceM,
    this.kcal,
    this.gainM,
    this.avgBpm,
    this.maxBpm,
    this.route = BodyRoute.none,
  });

  final String id;
  final int start;
  final int end;

  /// hiking · walking · running · other
  final String type;

  /// Package name (Android) or bundle id (iOS) of the app that wrote it.
  final String source;
  final String title;
  final String device;
  final double? distanceM;
  final double? kcal;
  final double? gainM;
  final int? avgBpm;
  final int? maxBpm;
  final BodyRoute route;

  static BodyWorkout? fromMap(Object? raw) {
    if (raw is! Map) return null;
    final id = raw['id'], start = raw['start'], end = raw['end'];
    if (id is! String || id.isEmpty || start is! num || end is! num) return null;
    if (end <= start) return null;
    double? d(Object? v) => v is num && v.isFinite ? v.toDouble() : null;
    int? i(Object? v) => v is num && v.isFinite && v > 0 ? v.round() : null;
    return BodyWorkout(
      id: id,
      start: start.toInt(),
      end: end.toInt(),
      type: '${raw['type'] ?? 'other'}',
      source: '${raw['source'] ?? ''}',
      title: '${raw['title'] ?? ''}',
      device: '${raw['device'] ?? ''}',
      distanceM: d(raw['distanceM']),
      kcal: d(raw['kcal']),
      gainM: d(raw['gainM']),
      avgBpm: i(raw['avgBpm']),
      maxBpm: i(raw['maxBpm']),
      route: switch (raw['route']) {
        'data' => BodyRoute.ready,
        'consent' => BodyRoute.needsConsent,
        _ => BodyRoute.none,
      },
    );
  }
}

/// ready: can be read now · needsConsent: the person is asked for this one workout · none: no route.
enum BodyRoute { ready, needsConsent, none }

/// ok: a folder was chosen · no: not chosen · missing: Samsung Health has not saved a route on this phone yet.
enum BodyFolder { ok, no, missing }

/// A route file in the chosen folder. [time] is when it was saved (UTC milliseconds, 0 when unknown).
class BodyFile {
  const BodyFile(this.id, this.name, this.size, this.time);
  final String id;
  final String name;
  final int size;
  final int time;
}

/// Heart rate samples of one source app, sorted by time.
class BodyHeart {
  const BodyHeart(this.source, this.times, this.bpms);
  final String source;
  final List<int> times;
  final List<int> bpms;
  int get length => times.length;
}

/// The newest heart rate reading of one app and the watch it came from ([device] is empty when the app does not say).
class BodyLatest {
  const BodyLatest(this.source, this.time, this.bpm, this.device);
  final String source;
  final int time;
  final int bpm;
  final String device;
}

/// One point of a route. Altitude may be missing.
class BodyPoint {
  const BodyPoint(this.time, this.lat, this.lng, this.alt);
  final int time;
  final double lat;
  final double lng;
  final double? alt;
}

/// Read-only access to Health Connect / Apple Health.
class BodyLink {
  BodyLink._();
  static const MethodChannel _ch = MethodChannel('sgdg_body_link');

  static Future<BodyStore> status() async {
    try {
      return switch (await _ch.invokeMethod<String>('status')) {
        'ready' => BodyStore.ready,
        'update' => BodyStore.needsUpdate,
        _ => BodyStore.none,
      };
    } on MissingPluginException {
      return BodyStore.none;
    } on PlatformException {
      return BodyStore.none;
    }
  }

  /// Android: true when workouts and heart rate are both allowed.
  /// iOS never tells whether reading was allowed — true means "already asked".
  static Future<bool> granted() async =>
      await _ch.invokeMethod<bool>('granted') ?? false;

  /// Shows the system permission screen. Returns [granted] afterwards.
  static Future<bool> request() async =>
      await _ch.invokeMethod<bool>('request') ?? false;

  /// Opens Samsung Health (Android). False when it is not installed.
  static Future<bool> openSamsungHealth() async =>
      await _ch.invokeMethod<bool>('openSamsungHealth') ?? false;

  /// Opens the Health Connect page for this app, or its store page when an update is needed.
  static Future<bool> openStore() async =>
      await _ch.invokeMethod<bool>('openStore') ?? false;

  /// Android: shows this app in the share list for GPX/TCX files (off by default). False elsewhere.
  static Future<bool> acceptFiles(bool on) async {
    try {
      return await _ch.invokeMethod<bool>('acceptFiles', on) ?? false;
    } on MissingPluginException {
      return false;
    } on PlatformException {
      return false;
    }
  }

  /// Path of a file that was shared to this app and not taken yet; null when there is none.
  static Future<String?> takeFile() async {
    try {
      return await _ch.invokeMethod<String>('takeFile');
    } on MissingPluginException {
      return null;
    } on PlatformException {
      return null;
    }
  }

  /// Android: read access to the folder where Samsung Health saves its routes. [ask] shows the system folder screen
  /// when no folder was chosen yet. Always [BodyFolder.no] elsewhere.
  static Future<BodyFolder> folder({bool ask = false}) async {
    try {
      return switch (await _ch.invokeMethod<String>('folder', ask)) {
        'ok' => BodyFolder.ok,
        'missing' => BodyFolder.missing,
        _ => BodyFolder.no,
      };
    } on MissingPluginException {
      return BodyFolder.no;
    } on PlatformException {
      return BodyFolder.no;
    }
  }

  /// Gives the folder back.
  static Future<void> dropFolder() async {
    try {
      await _ch.invokeMethod<bool>('dropFolder');
    } on MissingPluginException {
      return;
    } on PlatformException {
      return;
    }
  }

  /// GPX/TCX files in that folder, newest first.
  static Future<List<BodyFile>> folderFiles() async {
    final raw = await _ch.invokeMethod<List<Object?>>('folderFiles');
    return [
      for (final e in raw ?? const [])
        if (e is Map && e['id'] is String)
          BodyFile(e['id'] as String, '${e['name'] ?? ''}',
              e['size'] is int ? e['size'] as int : 0, e['time'] is int ? e['time'] as int : 0),
    ]..sort((a, b) => b.time.compareTo(a.time));
  }

  static Future<Uint8List?> readFile(String id) =>
      _ch.invokeMethod<Uint8List>('readFile', {'id': id});

  static Future<List<BodyWorkout>> workouts(DateTime from, DateTime to) async {
    final raw = await _ch.invokeMethod<List<Object?>>('workouts', _span(from, to));
    return [for (final e in raw ?? const []) BodyWorkout.fromMap(e)]
        .whereType<BodyWorkout>()
        .toList()
      ..sort((a, b) => b.start.compareTo(a.start));
  }

  /// Heart rate between two times, grouped by the app that wrote it. Sources are never mixed.
  static Future<List<BodyHeart>> heart(DateTime from, DateTime to) async {
    final raw = await _ch.invokeMethod<List<Object?>>('heart', _span(from, to));
    final out = <BodyHeart>[];
    for (final e in raw ?? const []) {
      if (e is! Map || e['t'] is! List || e['b'] is! List) continue;
      final t = (e['t'] as List).whereType<num>().toList();
      final b = (e['b'] as List).whereType<num>().toList();
      final n = t.length < b.length ? t.length : b.length;
      final pairs = [for (var i = 0; i < n; i++) (t[i].toInt(), b[i].round())]
        ..removeWhere((p) => p.$2 < 30 || p.$2 > 240)
        ..sort((a, b) => a.$1.compareTo(b.$1));
      if (pairs.isEmpty) continue;
      out.add(BodyHeart('${e['source'] ?? ''}', [for (final p in pairs) p.$1],
          [for (final p in pairs) p.$2]));
    }
    return out;
  }

  /// The newest heart rate of the last 7 days, one per app, newest first. [source] looks at that app only.
  static Future<List<BodyLatest>> latest({String source = ''}) async {
    final raw = await _ch.invokeMethod<List<Object?>>('latest', {'source': source});
    final out = <BodyLatest>[];
    for (final e in raw ?? const []) {
      if (e is! Map) continue;
      final t = e['time'], b = e['bpm'];
      if (t is! num || b is! num || b < 30 || b > 240) continue;
      out.add(BodyLatest('${e['source'] ?? ''}', t.toInt(), b.round(), '${e['device'] ?? ''}'));
    }
    return out..sort((a, b) => b.time.compareTo(a.time));
  }

  /// Android: names of the watches paired with this phone, connected ones first. Null when the Bluetooth permission is
  /// missing ([ask] shows the system question). Empty elsewhere.
  static Future<List<String>?> watches({bool ask = false}) async {
    final raw = await _ch.invokeMethod<List<Object?>>('watches', ask);
    return raw == null ? null : [for (final e in raw) '$e'];
  }

  /// The route of one workout; empty when there is none or the person said no.
  /// On Android this may show a permission sheet, so call it from a tap.
  static Future<List<BodyPoint>> route(String id) async {
    final raw = await _ch.invokeMethod<List<Object?>>('route', {'id': id});
    final out = <BodyPoint>[];
    for (final e in raw ?? const []) {
      if (e is! List || e.length < 3) continue;
      final t = e[0], la = e[1], ln = e[2], al = e.length > 3 ? e[3] : null;
      if (t is! num || la is! num || ln is! num) continue;
      if (la.abs() > 90 || ln.abs() > 180 || (la == 0 && ln == 0)) continue;
      out.add(BodyPoint(t.toInt(), la.toDouble(), ln.toDouble(),
          al is num && al.isFinite ? al.toDouble() : null));
    }
    out.sort((a, b) => a.time.compareTo(b.time));
    return out;
  }

  static Map<String, int> _span(DateTime a, DateTime b) =>
      {'from': a.millisecondsSinceEpoch, 'to': b.millisecondsSinceEpoch};
}

/// A nearby device that is broadcasting heart rate.
class HeartDevice {
  const HeartDevice(this.id, this.name, this.rssi);
  final String id;
  final String name;
  final int rssi;
}

/// One heart rate notification.
class HeartBeat {
  const HeartBeat(this.bpm, this.contact, this.at);
  final int bpm;

  /// false when the sensor says it is not touching the skin; null when it does not tell.
  final bool? contact;
  final DateTime at;

  /// Bluetooth "Heart Rate Measurement" (0x2A37). Null for broken packets.
  /// A sensor that is off the wrist may keep sending 0; that is still a live link, so it comes back as "no contact".
  static HeartBeat? parse(List<int> bytes, DateTime at) {
    if (bytes.length < 2) return null;
    final flags = bytes[0];
    final int bpm;
    if (flags & 0x01 == 0) {
      bpm = bytes[1];
    } else {
      if (bytes.length < 3) return null;
      bpm = bytes[1] | (bytes[2] << 8);
    }
    if (bpm < 30 || bpm > 240) return HeartBeat(0, false, at);
    final contact = flags & 0x04 == 0 ? null : flags & 0x02 != 0;
    return HeartBeat(bpm, contact, at);
  }
}

enum HeartState { off, connecting, connected, bluetoothOff, denied }

/// Live heart rate over Bluetooth. One device at a time; it reconnects by itself until [disconnect].
class HeartSensor {
  HeartSensor._() {
    _events.receiveBroadcastStream().listen(_onEvent, onError: (Object _) {});
  }
  static final HeartSensor instance = HeartSensor._();
  static const MethodChannel _ch = MethodChannel('sgdg_body_link/ble');
  static const EventChannel _events = EventChannel('sgdg_body_link/ble_events');

  final _beats = StreamController<HeartBeat>.broadcast();
  final _states = StreamController<HeartState>.broadcast();
  final _found = StreamController<List<HeartDevice>>.broadcast();
  final Map<String, HeartDevice> _seen = {};
  HeartState _state = HeartState.off;

  Stream<HeartBeat> get beats => _beats.stream;
  Stream<HeartState> get states => _states.stream;

  /// Devices found since [scan] started, strongest first.
  Stream<List<HeartDevice>> get found => _found.stream;
  HeartState get state => _state;

  /// Asks for the Bluetooth permission when needed. False when it was refused.
  Future<bool> allow() async => await _ch.invokeMethod<bool>('allow') ?? false;

  Future<void> scan() {
    _seen.clear();
    _found.add(const []);
    return _ch.invokeMethod<void>('scan');
  }

  Future<void> stopScan() => _ch.invokeMethod<void>('stopScan');

  Future<void> connect(String id) =>
      _ch.invokeMethod<void>('connect', {'id': id});

  Future<void> disconnect() => _ch.invokeMethod<void>('disconnect');

  void _onEvent(Object? e) {
    if (e is! Map) return;
    switch (e['e']) {
      case 'beat':
        final raw = e['v'];
        if (raw is! List) return;
        final beat = HeartBeat.parse(raw.cast<int>(), DateTime.now());
        if (beat != null) _beats.add(beat);
      case 'device':
        final id = e['id'];
        if (id is! String) return;
        final name = '${e['name'] ?? ''}'.trim();
        final old = _seen[id];
        _seen[id] = HeartDevice(id, name.isEmpty ? old?.name ?? '' : name,
            e['rssi'] is int ? e['rssi'] as int : -100);
        _found.add(_seen.values.toList()
          ..sort((a, b) => b.rssi.compareTo(a.rssi)));
      case 'state':
        _state = HeartState.values.firstWhere((s) => s.name == e['v'],
            orElse: () => HeartState.off);
        _states.add(_state);
    }
  }
}
