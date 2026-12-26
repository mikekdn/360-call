import Foundation

/// Where a server is. From anywhere it has a proper name and one https address. On the home
/// network it is a number such as 192.168.1.50 (or a bare computer name), reached over plain http.
public struct ServerAddress: Hashable, Codable, Sendable {
    /// Scheme, host and port, with no slash at the end.
    public let site: String

    /// The port the page server listens on at home.
    public static let homePort = 8080

    /// False on the home network, which has no https.
    public var isSecure: Bool { site.hasPrefix("https://") }

    /// What to show a person: the address without its scheme.
    public var shown: String { site.components(separatedBy: "://").last ?? site }

    /// Takes what someone typed ("call.example.org", "192.168.1.50") or a whole web address.
    public init?(_ typed: String) {
        let text = typed.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, !text.contains(" ") else { return nil }
        let hasScheme = text.contains("://")
        guard let parts = URLComponents(string: hasScheme ? text : "https://" + text),
              let scheme = parts.scheme?.lowercased(), scheme == "https" || scheme == "http",
              let host = parts.host?.lowercased(), !host.isEmpty,
              host.allSatisfy({ $0.isLetter || $0.isNumber || "-._:[]".contains($0) }),
              parts.user == nil, parts.password == nil
        else { return nil }
        let site: String
        if Self.isPublic(host) {
            // A public name is always reached over https, whatever was typed.
            let port = scheme == "https" ? parts.port : nil
            site = "https://" + host + (port.map { $0 == 443 ? "" : ":\($0)" } ?? "")
        } else if hasScheme && scheme == "https" {
            site = "https://" + host + (parts.port.map { ":\($0)" } ?? "")
        } else {
            site = "http://" + host + ":\(parts.port ?? Self.homePort)"
        }
        // Everything the app asks for starts with this, so it has to be a real address.
        guard URL(string: site)?.host != nil else { return nil }
        self.site = site
    }

    /// True for a public name; false for a home-network number or computer name.
    public static func isPublic(_ host: String) -> Bool {
        host.contains(".") && !host.hasSuffix(".local")
            && !host.allSatisfy { $0.isNumber || $0 == "." } && !host.contains(":")
    }
}

/// A shared link: https://SERVER/call/#k=<room id>.<link key>. Older ones name the room and carry
/// the bare key: https://SERVER/call/?room=x6#k=<key>.
public struct RoomLink: Equatable, Sendable {
    public let server: ServerAddress
    public let room: String?
    public let key: String

    public enum Reading: Equatable, Sendable {
        case room(RoomLink)
        /// The developer's download page, which opens no room.
        case developerPage
        case notALink
    }

    /// Finds a room's link in what was pasted, which may have other words around it.
    public static func read(_ text: String) -> Reading {
        for word in text.components(separatedBy: .whitespacesAndNewlines) {
            guard word.hasPrefix("https://") || word.hasPrefix("http://"),
                  let parts = URLComponents(string: word), let server = ServerAddress(word) else { continue }
            if parts.path.hasSuffix("/kit") { return .developerPage }
            let named = parts.queryItems?.first { $0.name == "room" }?.value
            var fragment = URLComponents()
            fragment.percentEncodedQuery = parts.percentEncodedFragment
            let key = fragment.queryItems?.first { $0.name == "k" }?.value ?? ""
            let room = named.flatMap { $0.isEmpty ? nil : $0 }
            // On the home network a link carries no key, only the room's name.
            guard !key.isEmpty || (room != nil && !server.isSecure) else { continue }
            return .room(RoomLink(server: server, room: room, key: key))
        }
        return .notALink
    }

    /// The link to give someone else. The key is the room's link key, never its password.
    public static func share(server: ServerAddress, room: String, linkKey: String) -> String {
        let path = server.isSecure ? "/call/" : "/"
        if linkKey.isEmpty { return server.site + path + "?room=" + encoded(room) }
        return server.site + path + "#k=" + encoded(linkKey)
    }
}

/// Percent-encodes everything but letters, digits and - _ . ~ (the server reads "+" as a space).
func encoded(_ text: String) -> String {
    let plain = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.~")
    return text.addingPercentEncoding(withAllowedCharacters: plain) ?? ""
}
