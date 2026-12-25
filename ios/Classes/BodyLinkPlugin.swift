import Flutter
import UIKit

public class BodyLinkPlugin: NSObject, FlutterPlugin, FlutterStreamHandler {
  private let store = HealthStore()
  private var sink: FlutterEventSink?
  // Created on first use: making a central manager is what shows the Bluetooth permission alert.
  private lazy var radio = HeartRadio { [weak self] event in self?.sink?(event) }

  public static func register(with registrar: FlutterPluginRegistrar) {
    let plugin = BodyLinkPlugin()
    let health = FlutterMethodChannel(name: "sgdg_body_link", binaryMessenger: registrar.messenger())
    health.setMethodCallHandler { [weak plugin] call, result in plugin?.onHealth(call, result) }
    let ble = FlutterMethodChannel(name: "sgdg_body_link/ble", binaryMessenger: registrar.messenger())
    ble.setMethodCallHandler { [weak plugin] call, result in plugin?.onBle(call, result) }
    FlutterEventChannel(name: "sgdg_body_link/ble_events", binaryMessenger: registrar.messenger())
      .setStreamHandler(plugin)
    // Channels keep the plugin only weakly; publishing it keeps it for the life of the engine.
    registrar.publish(plugin)
  }

  public func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink) -> FlutterError? {
    sink = events
    return nil
  }

  public func onCancel(withArguments arguments: Any?) -> FlutterError? {
    sink = nil
    return nil
  }

  private func onHealth(_ call: FlutterMethodCall, _ result: @escaping FlutterResult) {
    let args = call.arguments as? [String: Any] ?? [:]
    // HealthKit answers on its own queue; Flutter wants the main one.
    let reply: (Any?) -> Void = { value in DispatchQueue.main.async { result(value) } }
    switch call.method {
    case "status": result(store.available ? "ready" : "none")
    case "openSamsungHealth": result(false)
    case "openStore":
      guard let url = URL(string: "x-apple-health://") else { return result(false) }
      UIApplication.shared.open(url) { ok in result(ok) }
    case "granted": store.asked(reply)
    case "request": store.request(reply)
    case "workouts": store.workouts(from: date(args["from"]), to: date(args["to"]), done: reply)
    case "heart": store.heart(from: date(args["from"]), to: date(args["to"]), done: reply)
    case "latest": store.latest(source: args["source"] as? String ?? "", done: reply)
    case "watches": result([String]())
    case "route": store.route(id: args["id"] as? String ?? "", done: reply)
    default: result(FlutterMethodNotImplemented)
    }
  }

  private func onBle(_ call: FlutterMethodCall, _ result: @escaping FlutterResult) {
    switch call.method {
    case "allow": radio.allow { ok in result(ok) }
    case "scan": radio.scan(); result(nil)
    case "stopScan": radio.stopScan(); result(nil)
    case "connect":
      radio.connect((call.arguments as? [String: Any])?["id"] as? String ?? "")
      result(nil)
    case "disconnect": radio.disconnect(); result(nil)
    default: result(FlutterMethodNotImplemented)
    }
  }

  private func date(_ ms: Any?) -> Date {
    Date(timeIntervalSince1970: ((ms as? NSNumber)?.doubleValue ?? 0) / 1000)
  }
}
