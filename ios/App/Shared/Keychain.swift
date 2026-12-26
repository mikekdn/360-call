import Foundation
import Security

/// Passwords, link keys and this phone's own secret. They stay on this phone: out of backups to
/// other devices, and never in a log or an address.
enum Keychain {
    private static let service = "app.x6call.keys"

    private static func item(_ name: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: name]
    }

    static func read(_ name: String) -> String? { look(name).value }

    private static func look(_ name: String) -> (value: String?, outcome: OSStatus) {
        var question = item(name)
        question[kSecReturnData as String] = true
        question[kSecMatchLimit as String] = kSecMatchLimitOne
        var found: CFTypeRef?
        let outcome = SecItemCopyMatching(question as CFDictionary, &found)
        guard outcome == errSecSuccess, let data = found as? Data else { return (nil, outcome) }
        return (String(decoding: data, as: UTF8.self), outcome)
    }

    @discardableResult
    static func write(_ value: String, as name: String) -> Bool {
        remove(name)
        var made = item(name)
        made[kSecValueData as String] = Data(value.utf8)
        // Readable after the first unlock, so that looking for new messages works with the screen off.
        made[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(made as CFDictionary, nil) == errSecSuccess
    }

    static func remove(_ name: String) {
        SecItemDelete(item(name) as CFDictionary)
    }

    /// This phone's secret, made up once. The server turns it into the public mark that this
    /// phone's messages carry, and lets only the same secret change or delete them.
    static let deviceKey: String = {
        let (kept, outcome) = look("device")
        if let kept { return kept }
        var bytes = [UInt8](repeating: 0, count: 24)
        if SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) != errSecSuccess {
            bytes = bytes.map { _ in UInt8.random(in: 0...255) }
        }
        let made = bytes.map { String(format: "%02x", $0) }.joined()
        // Only when there is none yet. After any other trouble (a phone not unlocked since it was
        // switched on) the old one is still there, and is not to be overwritten.
        if outcome == errSecItemNotFound { write(made, as: "device") }
        return made
    }()
}
