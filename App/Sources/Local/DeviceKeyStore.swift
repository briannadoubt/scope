import Foundation
import Security

protocol DeviceKeyStoring: Sendable {
    func save(_ secret: Data, as name: String) throws
    func load(_ name: String) throws -> Data?
    func delete(_ name: String) throws
}

/// In the Keychain, on this device only: never in iCloud Keychain, and not moved to
/// another device by a backup. A removed device could otherwise get back in.
struct KeychainDeviceKeys: DeviceKeyStoring {
    private func item(_ name: String) -> [CFString: Any] {
        [
            kSecClass: kSecClassGenericPassword,
            kSecAttrService: "com.briannadoubt.scope.board-keys",
            kSecAttrAccount: name,
            kSecAttrSynchronizable: false,
            kSecUseDataProtectionKeychain: true,
        ]
    }

    func save(_ secret: Data, as name: String) throws {
        var new = item(name)
        new[kSecValueData] = secret
        new[kSecAttrAccessible] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        try check(SecItemAdd(new as CFDictionary, nil))
    }

    func load(_ name: String) throws -> Data? {
        var query = item(name)
        query[kSecReturnData] = true
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        try check(status)
        return result as? Data
    }

    func delete(_ name: String) throws {
        let status = SecItemDelete(item(name) as CFDictionary)
        if status != errSecItemNotFound { try check(status) }
    }

    private func check(_ status: OSStatus) throws {
        if status != errSecSuccess { throw KeychainError.unexpectedStatus(status) }
    }
}
