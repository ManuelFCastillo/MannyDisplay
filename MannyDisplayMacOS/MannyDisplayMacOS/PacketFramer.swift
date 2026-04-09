//
//  PacketFramer.swift
//  MannyDisplayMacOS
//

import Foundation

/// MDSP wire format: magic `MDSP`, version, type, 4-byte big-endian length, payload.
enum PacketFramer {
    static let wireVersion: UInt8 = 1

    enum PacketType: UInt8 {
        case codecConfig = 0x01
        case videoFrame = 0x02
        case resize = 0x03
    }

    /// Big-endian width + height (matches Android `submitResize`).
    static func resizePayload(width: Int, height: Int) -> Data {
        precondition(width > 0 && height > 0 && width <= 8192 && height <= 8192)
        var d = Data()
        var w = UInt32(clamping: width).bigEndian
        var h = UInt32(clamping: height).bigEndian
        withUnsafeBytes(of: &w) { d.append(contentsOf: $0) }
        withUnsafeBytes(of: &h) { d.append(contentsOf: $0) }
        return d
    }

    static func packet(type: PacketType, payload: Data) -> Data {
        var data = Data([0x4D, 0x44, 0x53, 0x50])
        data.append(wireVersion)
        data.append(type.rawValue)
        var len = UInt32(payload.count).bigEndian
        data.append(Data(bytes: &len, count: 4))
        data.append(payload)
        return data
    }
}
