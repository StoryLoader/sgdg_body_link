import CoreBluetooth

/// The standard Bluetooth heart rate service. Reconnects by itself until `disconnect`.
final class HeartRadio: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {
  private let service = CBUUID(string: "180D")
  private let measurement = CBUUID(string: "2A37")
  private let send: ([String: Any]) -> Void
  private var central: CBCentralManager!
  private var device: CBPeripheral?
  private var wanted: UUID?
  private var wantScan = false
  private var allowWaiting: [(Bool) -> Void] = []
  private var scanEnd: DispatchWorkItem?

  init(send: @escaping ([String: Any]) -> Void) {
    self.send = send
    super.init()
    central = CBCentralManager(delegate: self, queue: .main, options: [CBCentralManagerOptionShowPowerAlertKey: false])
  }

  private var undecided: Bool {
    CBCentralManager.authorization == .notDetermined || central.state == .unknown || central.state == .resetting
  }

  private func state(_ v: String) { send(["e": "state", "v": v]) }

  func allow(_ done: @escaping (Bool) -> Void) {
    if undecided { return allowWaiting.append(done) }
    done(central.state != .unauthorized && central.state != .unsupported)
  }

  func scan() {
    wantScan = true
    guard central.state == .poweredOn else { return tell() }
    // Devices already connected to the phone by another app do not advertise, so list them too.
    for p in central.retrieveConnectedPeripherals(withServices: [service]) { found(p, name: p.name, rssi: 0) }
    central.scanForPeripherals(withServices: [service], options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
    scanEnd?.cancel()
    let end = DispatchWorkItem { [weak self] in self?.stopScan() }
    scanEnd = end
    DispatchQueue.main.asyncAfter(deadline: .now() + 30, execute: end)
  }

  func stopScan() {
    wantScan = false
    scanEnd?.cancel()
    if central.state == .poweredOn { central.stopScan() }
  }

  func connect(_ id: String) {
    stopScan()
    guard let uuid = UUID(uuidString: id) else { return state("off") }
    wanted = uuid
    open()
  }

  private func open() {
    guard let id = wanted else { return }
    guard central.state == .poweredOn else { return tell() }
    guard let p = central.retrievePeripherals(withIdentifiers: [id]).first else { return state("off") }
    if let old = device, old.identifier != p.identifier { central.cancelPeripheralConnection(old) }
    device = p
    p.delegate = self
    state("connecting")
    if p.state == .connected {
      p.discoverServices([service]) // still linked, but no readings: subscribe again
    } else {
      central.connect(p) // never times out: it waits until the watch is back
    }
  }

  func disconnect() {
    wanted = nil
    if let p = device { central.cancelPeripheralConnection(p) }
    device = nil
    state("off")
  }

  private func tell() {
    switch central.state {
    case .poweredOff: state("bluetoothOff")
    case .unauthorized: state("denied")
    case .unsupported: state("off")
    default: break
    }
  }

  private func found(_ p: CBPeripheral, name: String?, rssi: Int) {
    send(["e": "device", "id": p.identifier.uuidString, "name": name ?? p.name ?? "", "rssi": rssi])
  }

  func centralManagerDidUpdateState(_ c: CBCentralManager) {
    if undecided { return } // still waiting for the person to answer the permission alert
    let ok = c.state != .unauthorized && c.state != .unsupported
    let waiting = allowWaiting
    allowWaiting = []
    waiting.forEach { $0(ok) }
    if c.state == .poweredOn {
      if wantScan { scan() }
      if wanted != nil { open() }
    } else {
      tell()
    }
  }

  func centralManager(_ c: CBCentralManager, didDiscover p: CBPeripheral, advertisementData: [String: Any], rssi: NSNumber) {
    found(p, name: advertisementData[CBAdvertisementDataLocalNameKey] as? String, rssi: rssi.intValue)
  }

  func centralManager(_ c: CBCentralManager, didConnect p: CBPeripheral) { p.discoverServices([service]) }

  func centralManager(_ c: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?) { again(p) }

  func centralManager(_ c: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?) { again(p) }

  /// Broadcasting was switched off for a moment, or the reading failed: ask again later, never give up.
  private func later(_ p: CBPeripheral) {
    state("connecting")
    DispatchQueue.main.asyncAfter(deadline: .now() + 5) { [weak self] in
      guard let self = self, self.wanted == p.identifier, p.state == .connected else { return }
      p.discoverServices([self.service])
    }
  }

  private func again(_ p: CBPeripheral) {
    guard wanted == p.identifier else { return }
    state("connecting")
    DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) { [weak self] in
      guard let self = self, self.wanted == p.identifier, p.state == .disconnected else { return }
      self.open()
    }
  }

  /// The watch switched broadcasting on or off while it stayed connected.
  func peripheral(_ p: CBPeripheral, didModifyServices gone: [CBService]) {
    if wanted == p.identifier { p.discoverServices([service]) }
  }

  func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
    guard let s = p.services?.first(where: { $0.uuid == service }) else { return later(p) }
    p.discoverCharacteristics([measurement], for: s)
  }

  func peripheral(_ p: CBPeripheral, didDiscoverCharacteristicsFor s: CBService, error: Error?) {
    guard let c = s.characteristics?.first(where: { $0.uuid == measurement }) else { return later(p) }
    if c.isNotifying { p.setNotifyValue(false, for: c) } // the watch forgets the subscription when broadcasting restarts
    p.setNotifyValue(true, for: c)
  }

  func peripheral(_ p: CBPeripheral, didUpdateNotificationStateFor c: CBCharacteristic, error: Error?) {
    if c.isNotifying { state("connected") } else if error != nil { later(p) }
  }

  func peripheral(_ p: CBPeripheral, didUpdateValueFor c: CBCharacteristic, error: Error?) {
    guard c.uuid == measurement, let v = c.value else { return }
    send(["e": "beat", "v": v.map { Int($0) }])
  }
}
