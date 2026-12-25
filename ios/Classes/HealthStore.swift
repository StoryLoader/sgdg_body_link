import CoreLocation
import HealthKit

/// HealthKit answers on its own queues and its handlers are @Sendable, so what they fill in lives in a reference.
private final class Box<Value> {
  var value: Value
  init(_ value: Value) { self.value = value }
}

/// Heart rate values by source app, inside [from, to] milliseconds.
private final class Beats {
  private let from: Int64
  private let to: Int64
  private var times: [String: [Int64]] = [:]
  private var bpms: [String: [Double]] = [:]

  init(from: Int64, to: Int64) {
    self.from = from
    self.to = to
  }

  /// Equal values in a row are stored as one with a length: repeat it every 30 seconds up to its end.
  /// Longer than 10 minutes it is an app's average for the whole workout, so only its start counts.
  func add(_ source: String, _ start: Int64, _ end: Int64, _ bpm: Double) {
    let long = end - start
    var at = Array(stride(from: start, to: max(end, start + 1), by: 30_000))
    if long > 600_000 { at = [start] } else if long >= 2000 { at.append(end) }
    for t in at where t >= from && t <= to {
      times[source, default: []].append(t)
      bpms[source, default: []].append(bpm)
    }
  }

  var isEmpty: Bool { times.isEmpty }
  var rows: [[String: Any]] {
    times.map { ["source": $0.key, "t": $0.value, "b": bpms[$0.key] ?? []] as [String: Any] }
  }
}

/// Reads Apple Health. HealthKit never says whether reading was refused: refused data simply looks empty.
final class HealthStore {
  private let store = HKHealthStore()
  private let bpm = HKUnit.count().unitDivided(by: .minute())

  var available: Bool { HKHealthStore.isHealthDataAvailable() }

  private var types: Set<HKObjectType> {
    var all: Set<HKObjectType> = [HKObjectType.workoutType(), HKSeriesType.workoutRoute()]
    let ids: [HKQuantityTypeIdentifier] = [.heartRate, .activeEnergyBurned, .distanceWalkingRunning]
    for id in ids {
      if let type = HKObjectType.quantityType(forIdentifier: id) { all.insert(type) }
    }
    return all
  }

  private func ms(_ date: Date) -> Int64 { Int64((date.timeIntervalSince1970 * 1000).rounded()) }

  func asked(_ done: @escaping (Any?) -> Void) {
    guard available else { return done(false) }
    store.getRequestStatusForAuthorization(toShare: [], read: types) { status, _ in done(status == .unnecessary) }
  }

  func request(_ done: @escaping (Any?) -> Void) {
    guard available else { return done(false) }
    store.requestAuthorization(toShare: [], read: types) { ok, _ in done(ok) }
  }

  func workouts(from: Date, to: Date, done: @escaping (Any?) -> Void) {
    guard available else { return done([]) }
    let range = HKQuery.predicateForSamples(withStart: from, end: to, options: .strictStartDate)
    let newest = NSSortDescriptor(key: HKSampleSortIdentifierStartDate, ascending: false)
    store.execute(HKSampleQuery(sampleType: .workoutType(), predicate: range, limit: 200, sortDescriptors: [newest]) {
      [weak self] _, samples, _ in
      guard let self = self else { return done([]) }
      let found = (samples as? [HKWorkout]) ?? []
      let group = DispatchGroup()
      let lock = NSLock()
      let rows = Box([[String: Any]](repeating: [:], count: found.count))
      for (i, w) in found.enumerated() {
        group.enter()
        self.row(w) { row in
          lock.lock()
          rows.value[i] = row
          lock.unlock()
          group.leave()
        }
      }
      group.notify(queue: .global()) { done(rows.value) }
    })
  }

  private func row(_ w: HKWorkout, _ done: @escaping ([String: Any]) -> Void) {
    var row: [String: Any] = [
      "id": w.uuid.uuidString, "start": ms(w.startDate), "end": ms(w.endDate),
      "source": w.sourceRevision.source.bundleIdentifier, "title": "",
      "device": w.device?.model ?? w.sourceRevision.productType ?? w.sourceRevision.source.name,
    ]
    switch w.workoutActivityType {
    case .hiking: row["type"] = "hiking"
    case .walking: row["type"] = "walking"
    case .running: row["type"] = "running"
    case .climbing, .other: row["type"] = "workout" // apps without a hiking type use these for mountaineering
    default: row["type"] = "other"
    }
    if let v = w.totalDistance?.doubleValue(for: .meter()) { row["distanceM"] = v }
    if let v = w.totalEnergyBurned?.doubleValue(for: .kilocalorie()) { row["kcal"] = v }
    if let v = w.metadata?[HKMetadataKeyElevationAscended] as? HKQuantity { row["gainM"] = v.doubleValue(for: .meter()) }
    let out = Box(row)
    let group = DispatchGroup()
    let lock = NSLock()
    group.enter()
    routes(of: w) { found in
      lock.lock()
      out.value["route"] = found.isEmpty ? "none" : "data"
      lock.unlock()
      group.leave()
    }
    if let heart = HKQuantityType.quantityType(forIdentifier: .heartRate) {
      group.enter()
      let range = HKQuery.predicateForSamples(withStart: w.startDate, end: w.endDate, options: [])
      let mine = HKQuery.predicateForObjects(from: [w.sourceRevision.source])
      let both = NSCompoundPredicate(andPredicateWithSubpredicates: [range, mine])
      store.execute(HKStatisticsQuery(quantityType: heart, quantitySamplePredicate: both,
                                      options: [.discreteAverage, .discreteMax]) { [bpm] _, stats, _ in
        lock.lock()
        if let v = stats?.averageQuantity()?.doubleValue(for: bpm) { out.value["avgBpm"] = v }
        if let v = stats?.maximumQuantity()?.doubleValue(for: bpm) { out.value["maxBpm"] = v }
        lock.unlock()
        group.leave()
      })
    }
    group.notify(queue: .global()) { done(out.value) }
  }

  /// The newest reading of each app in the last 7 days. [source] is the beginning of a bundle id.
  func latest(source: String, done: @escaping (Any?) -> Void) {
    guard available, let type = HKQuantityType.quantityType(forIdentifier: .heartRate) else { return done([]) }
    let range = HKQuery.predicateForSamples(withStart: Date(timeIntervalSinceNow: -7 * 24 * 3600), end: nil, options: [])
    let newest = NSSortDescriptor(key: HKSampleSortIdentifierEndDate, ascending: false)
    let unit = bpm
    let ms = self.ms
    store.execute(HKSampleQuery(sampleType: type, predicate: range, limit: 200, sortDescriptors: [newest]) { _, samples, _ in
      var seen = Set<String>()
      var rows = [[String: Any]]()
      for s in (samples as? [HKQuantitySample]) ?? [] {
        let from = s.sourceRevision.source
        guard source.isEmpty || from.bundleIdentifier.hasPrefix(source), seen.insert(from.bundleIdentifier).inserted else { continue }
        // Apple Watch writes under the name the person gave it ("Kim's Apple Watch"); other apps write their own name.
        let apple = from.bundleIdentifier.hasPrefix("com.apple.health")
        let name = apple ? ((s.sourceRevision.productType ?? "").hasPrefix("Watch") ? from.name : "") : (s.device?.model ?? "")
        rows.append(["source": from.bundleIdentifier, "time": ms(s.endDate), "bpm": s.quantity.doubleValue(for: unit), "device": name])
      }
      done(rows)
    })
  }

  func heart(from: Date, to: Date, done: @escaping (Any?) -> Void) {
    guard available, let type = HKQuantityType.quantityType(forIdentifier: .heartRate) else { return done([]) }
    // Not .strictStartDate: a sample can hold many values and start before the hike.
    let range = HKQuery.predicateForSamples(withStart: from, end: to, options: [])
    let oldest = NSSortDescriptor(key: HKSampleSortIdentifierStartDate, ascending: true)
    let unit = bpm
    let ms = self.ms
    let beats = Beats(from: ms(from), to: ms(to))
    store.execute(HKSampleQuery(sampleType: type, predicate: range, limit: 260000, sortDescriptors: [oldest]) {
      [weak self] _, samples, _ in
      let found = (samples as? [HKQuantitySample]) ?? []
      for s in found {
        beats.add(s.sourceRevision.source.bundleIdentifier, ms(s.startDate), ms(s.endDate), s.quantity.doubleValue(for: unit))
      }
      guard let self = self, found.contains(where: { $0.count > 1 }) else { return done(beats.rows) }
      self.unpack(type, range, Beats(from: ms(from), to: ms(to)), else: beats, done)
    })
  }

  /// HealthKit packs the heart rate of older workouts into a few samples that hold many values each. This reads every
  /// value. If that fails, the plain samples (their averages) are used.
  private func unpack(_ type: HKQuantityType, _ range: NSPredicate, _ beats: Beats, else plain: Beats,
                      _ done: @escaping (Any?) -> Void) {
    let unit = bpm
    let ms = self.ms
    let finished = Box(false)
    let query = HKQuantitySeriesSampleQuery(quantityType: type, predicate: range) { _, quantity, span, sample, last, error in
      if finished.value { return }
      if let quantity = quantity, let span = span, let sample = sample {
        beats.add(sample.sourceRevision.source.bundleIdentifier, ms(span.start), ms(span.end), quantity.doubleValue(for: unit))
      }
      guard last || error != nil else { return }
      finished.value = true
      done(error == nil && !beats.isEmpty ? beats.rows : plain.rows)
    }
    query.includeSample = true
    store.execute(query)
  }

  private func routes(of workout: HKWorkout, _ done: @escaping ([HKWorkoutRoute]) -> Void) {
    let mine = HKQuery.predicateForObjects(from: workout)
    store.execute(HKSampleQuery(sampleType: HKSeriesType.workoutRoute(), predicate: mine,
                                limit: HKObjectQueryNoLimit, sortDescriptors: nil) { _, samples, _ in
      done((samples as? [HKWorkoutRoute]) ?? [])
    })
  }

  func route(id: String, done: @escaping (Any?) -> Void) {
    guard available, let uuid = UUID(uuidString: id) else { return done([]) }
    let one = HKQuery.predicateForObject(with: uuid)
    store.execute(HKSampleQuery(sampleType: .workoutType(), predicate: one, limit: 1, sortDescriptors: nil) {
      [weak self] _, samples, _ in
      guard let self = self, let workout = samples?.first as? HKWorkout else { return done([]) }
      self.routes(of: workout) { found in
        let group = DispatchGroup()
        let lock = NSLock()
        let points = Box([[Any]]())
        for route in found {
          group.enter()
          let left = Box(false)
          self.store.execute(HKWorkoutRouteQuery(route: route) { [ms = self.ms] _, locations, finished, error in
            lock.lock()
            for l in locations ?? [] where l.horizontalAccuracy >= 0 {
              points.value.append([ms(l.timestamp), l.coordinate.latitude, l.coordinate.longitude,
                                   l.verticalAccuracy >= 0 ? l.altitude : NSNull()])
            }
            // The handler runs many times; leave the group exactly once.
            let last = (finished || error != nil) && !left.value
            if last { left.value = true }
            lock.unlock()
            if last { group.leave() }
          })
        }
        group.notify(queue: .global()) { done(points.value) }
      }
    })
  }
}
