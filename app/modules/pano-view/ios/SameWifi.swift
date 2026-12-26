import Foundation
import Network

/// A piece of text on the wire between two phones: its length in two bytes, then its letters.
/// (What Java calls writeUTF, which is what the Android app speaks.)
enum Framed {
  static func pack(_ text: String) -> Data? {
    let letters = Data(text.utf8)
    guard letters.count <= 0xFFFF else { return nil }
    return Data([UInt8(letters.count >> 8), UInt8(letters.count & 0xFF)]) + letters
  }

  static func length(_ head: Data) -> Int { head.count == 2 ? Int(head[head.startIndex]) << 8 | Int(head[head.startIndex + 1]) : 0 }
}

/// Two phones on one Wi-Fi swapping what a call needs to begin, with no server.
enum SameWifi {
  struct Closed: Error {}

  /// This phone's address on the Wi-Fi it has joined, or on its own hotspot.
  static func address() -> String? {
    var first: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&first) == 0 else { return nil }
    defer { freeifaddrs(first) }
    var found: [String: String] = [:]
    var next = first
    while let one = next?.pointee {
      next = one.ifa_next
      guard let place = one.ifa_addr, place.pointee.sa_family == UInt8(AF_INET), one.ifa_flags & UInt32(IFF_UP) != 0 else { continue }
      var letters = [CChar](repeating: 0, count: Int(NI_MAXHOST))
      guard getnameinfo(place, socklen_t(place.pointee.sa_len), &letters, socklen_t(letters.count), nil, 0, NI_NUMERICHOST) == 0 else { continue }
      found[String(cString: one.ifa_name)] = String(cString: letters)
    }
    return found["en0"] ?? found["bridge100"]
  }

  static func open(_ line: NWConnection) async throws {
    let once = Once()
    try await withCheckedThrowingContinuation { (waiting: CheckedContinuation<Void, Error>) in
      line.stateUpdateHandler = { state in
        switch state {
        case .ready: if once.first() { waiting.resume() }
        case .failed(let error), .waiting(let error): if once.first() { line.cancel(); waiting.resume(throwing: error) }
        case .cancelled: if once.first() { waiting.resume(throwing: Closed()) }
        default: break
        }
      }
      line.start(queue: .global())
    }
  }

  static func read(_ line: NWConnection) async throws -> String {
    let length = Framed.length(try await take(line, 2))
    return length == 0 ? "" : String(decoding: try await take(line, length), as: UTF8.self)
  }

  private static func take(_ line: NWConnection, _ count: Int) async throws -> Data {
    try await withCheckedThrowingContinuation { waiting in
      line.receive(minimumIncompleteLength: count, maximumLength: count) { data, _, _, error in
        if let data, data.count == count { waiting.resume(returning: data) } else { waiting.resume(throwing: error ?? Closed()) }
      }
    }
  }

  static func write(_ text: String, to line: NWConnection) async throws {
    guard let packed = Framed.pack(text) else { throw Closed() }
    try await withCheckedThrowingContinuation { (waiting: CheckedContinuation<Void, Error>) in
      line.send(content: packed, completion: .contentProcessed { error in
        if let error { waiting.resume(throwing: error) } else { waiting.resume() }
      })
    }
  }

  /// Gives the line up if it has not finished within this many seconds.
  static func limit(_ line: NWConnection, _ seconds: Double) -> Task<Void, Never> {
    Task {
      try? await Task.sleep(nanoseconds: UInt64(seconds * 1e9))
      if !Task.isCancelled { line.cancel() }
    }
  }
}

/// Joining: reaches the phone whose code was scanned, and holds the line until the answer is made.
final class SameWifiGuest: @unchecked Sendable {
  private var line: NWConnection?

  /// Gives the host's offer.
  func open(_ address: String, _ port: Int, _ key: String) async throws -> String {
  guard let place = NWEndpoint.Port(rawValue: UInt16(clamping: port)) else { throw SameWifi.Closed() }
  let line = NWConnection(host: NWEndpoint.Host(address), port: place, using: .tcp)
  self.line = line
  _ = SameWifi.limit(line, 25)
  try await SameWifi.open(line)
  try await SameWifi.write(key, to: line)
  return try await SameWifi.read(line)
  }

  func answer(_ text: String) async throws {
  guard let line else { throw SameWifi.Closed() }
  try await SameWifi.write(text, to: line)
  close()
  }

  func close() { line?.cancel(); line = nil }
}

/// Hosting: waits for whoever has the code, gives them the offer and takes their answer.
final class SameWifiHost: Sendable {
  private let listener: NWListener
  let key = String(UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased().prefix(16))

  init(offer: String, answered: @escaping @Sendable (String) -> Void) throws {
    listener = try NWListener(using: .tcp)
    let key = key
    listener.newConnectionHandler = { line in
      Task {
        let until = SameWifi.limit(line, 25)
        defer { until.cancel(); line.cancel() }
        guard (try? await SameWifi.open(line)) != nil,
            // Anyone on the network can reach this; only who scanned the code has the key.
            let sent = try? await SameWifi.read(line), sent == key,
            (try? await SameWifi.write(offer, to: line)) != nil,
            let answer = try? await SameWifi.read(line), !answer.isEmpty else { return }
        answered(answer)
      }
    }
  }

  /// Begins, and gives the port it can be reached at.
  func start() async -> Int? {
    let once = Once()
    return await withCheckedContinuation { waiting in
      listener.stateUpdateHandler = { [listener] state in
        switch state {
        case .ready: if once.first() { waiting.resume(returning: listener.port.map { Int($0.rawValue) }) }
        case .failed, .cancelled, .waiting: if once.first() { waiting.resume(returning: nil) }
        default: break
        }
      }
      listener.start(queue: .global())
    }
  }

  func stop() { listener.cancel() }
}

/// Lets only the first of several answers through.
final class Once: @unchecked Sendable {
  private let lock = NSLock()
  private var used = false

  func first() -> Bool {
    lock.lock()
    defer { lock.unlock() }
    defer { used = true }
    return !used
  }
}
