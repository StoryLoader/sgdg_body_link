import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:sgdg_body_link/sgdg_body_link.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final at = DateTime(2026, 12, 24, 10);
  const ch = MethodChannel('sgdg_body_link');
  void answer(Object? Function(MethodCall) f) => TestDefaultBinaryMessengerBinding
      .instance.defaultBinaryMessenger
      .setMockMethodCallHandler(ch, (c) async => f(c));

  test('heart rate packet: 8 bit, 16 bit, skin contact, broken', () {
    expect(HeartBeat.parse([0x00, 132], at)!.bpm, 132);
    expect(HeartBeat.parse([0x00, 132], at)!.contact, isNull);
    expect(HeartBeat.parse([0x06, 98], at)!.contact, isTrue);
    expect(HeartBeat.parse([0x04, 98], at)!.contact, isFalse);
    expect(HeartBeat.parse([0x01, 0x8C, 0x00], at)!.bpm, 140);
    expect(HeartBeat.parse([0x10, 71, 0x20, 0x03], at)!.bpm, 71); // with RR intervals
    expect(HeartBeat.parse([0x01, 0x8C], at), isNull);
    // off the wrist: the link is alive but there is no value
    expect(HeartBeat.parse([0x00, 0], at)!.contact, isFalse);
    expect(HeartBeat.parse([0x00, 250], at)!.contact, isFalse);
    expect(HeartBeat.parse([0x00], at), isNull);
    expect(HeartBeat.parse([], at), isNull);
  });

  test('workouts: bad rows are dropped, newest first', () async {
    answer((c) => [
          {'id': 'a', 'start': 1000, 'end': 2000, 'type': 'hiking', 'source': 's', 'distanceM': 10.5, 'route': 'consent'},
          {'id': 'b', 'start': 5000, 'end': 9000, 'type': 'hiking', 'source': 's', 'avgBpm': 0, 'route': 'data'},
          {'id': '', 'start': 1, 'end': 2},
          {'id': 'c', 'start': 9, 'end': 3},
          'x',
        ]);
    final w = await BodyLink.workouts(at, at);
    expect(w.map((e) => e.id), ['b', 'a']);
    expect(w.first.avgBpm, isNull);
    expect(w.first.route, BodyRoute.ready);
    expect(w.last.route, BodyRoute.needsConsent);
    expect(w.last.distanceM, 10.5);
  });

  test('heart: sources stay apart, impossible values are dropped, sorted', () async {
    answer((c) => [
          {'source': 'a', 't': [30, 10, 20], 'b': [100, 90, 0]},
          {'source': 'b', 't': [5], 'b': [80]},
          {'source': 'c', 't': [], 'b': []},
        ]);
    final h = await BodyLink.heart(at, at);
    expect(h.length, 2);
    expect(h.first.times, [10, 30]);
    expect(h.first.bpms, [90, 100]);
  });

  test('latest: newest first, impossible values are dropped', () async {
    Object? asked;
    answer((c) {
      asked = c.arguments;
      return [
        {'source': 'a', 'time': 10, 'bpm': 70, 'device': 'samsung SM-L310'},
        {'source': 'b', 'time': 30, 'bpm': 81.6},
        {'source': 'c', 'time': 40, 'bpm': 0},
        'x',
      ];
    });
    final l = await BodyLink.latest(source: 'a');
    expect(asked, {'source': 'a'});
    expect(l.map((e) => (e.source, e.bpm, e.device)), [('b', 82, ''), ('a', 70, 'samsung SM-L310')]);
  });

  test('watches: null means the permission is missing', () async {
    answer((c) => c.arguments == true ? ['Galaxy Watch7 (AB12)'] : null);
    expect(await BodyLink.watches(), isNull);
    expect(await BodyLink.watches(ask: true), ['Galaxy Watch7 (AB12)']);
  });

  test('route: broken points are dropped', () async {
    answer((c) => [
          [20, 37.6, 126.9, 300.0],
          [10, 37.5, 126.8, null],
          [30, 0, 0, 1],
          [40, 95.0, 10.0, 1],
        ]);
    final r = await BodyLink.route('x');
    expect(r.map((p) => p.time), [10, 20]);
    expect(r.first.alt, isNull);
  });

  test('folder: answers, newest file first, nothing on phones without it', () async {
    answer((c) => switch (c.method) {
          'folder' => c.arguments == true ? 'missing' : 'ok',
          'folderFiles' => [
              {'id': 'a', 'name': 'a.gpx', 'size': 10, 'time': 5},
              {'id': 'b', 'name': 'b.gpx', 'size': 20, 'time': 9},
              {'name': 'no id'},
              'x',
            ],
          'readFile' => Uint8List.fromList([1, 2]),
          _ => null,
        });
    expect(await BodyLink.folder(), BodyFolder.ok);
    expect(await BodyLink.folder(ask: true), BodyFolder.missing);
    expect((await BodyLink.folderFiles()).map((f) => f.id), ['b', 'a']);
    expect(await BodyLink.readFile('a'), [1, 2]);
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(ch, null);
    expect(await BodyLink.folder(ask: true), BodyFolder.no);
    await BodyLink.dropFolder();
  });
}
