import Foundation

enum PDMessage: UInt8 {
    case video = 1, hello, mode, ping, pong, recover, report, bye, nack
    case pairStart = 14, pairCommit, pairKey, pairReveal, pairConfirm, pairDone, pairAbort
    case touch = 28
    case fastHello = 44, fastAck, fastTouch
}

enum PDWire {
    static let magic: UInt32 = 0x53444B50 // "PKDS", little-endian on the wire
    static let port: UInt16 = 47200
    static let version: UInt32 = 3
    static let payload = 1200
    static let sealOverhead = 24

    static func header(_ type: PDMessage, flags: UInt8, session: UInt16) -> Data {
        var w = PDWriter()
        w.u32(magic); w.u8(type.rawValue); w.u8(flags); w.u16(session)
        return w.data
    }

    static func packet(_ type: PDMessage, flags: UInt8 = 0, session: UInt16, body: Data = Data()) -> Data {
        header(type, flags: flags, session: session) + body
    }

    static func uptimeNanoseconds() -> UInt64 { DispatchTime.now().uptimeNanoseconds }
}

struct PDWriter {
    private(set) var data = Data()
    mutating func u8(_ value: UInt8) { data.append(value) }
    mutating func u16(_ value: UInt16) {
        data.append(UInt8(truncatingIfNeeded: value))
        data.append(UInt8(truncatingIfNeeded: value >> 8))
    }
    mutating func u32(_ value: UInt32) {
        for shift in stride(from: 0, through: 24, by: 8) { data.append(UInt8(truncatingIfNeeded: value >> shift)) }
    }
    mutating func u64(_ value: UInt64) {
        for shift in stride(from: 0, through: 56, by: 8) { data.append(UInt8(truncatingIfNeeded: value >> shift)) }
    }
    mutating func bytes(_ value: Data) { data.append(value) }
    mutating func fixedUTF8(_ value: String, length: Int) {
        var bytes = Array(value.utf8.prefix(length))
        while let last = bytes.last, last & 0xC0 == 0x80 { bytes.removeLast() }
        data.append(contentsOf: bytes)
        if bytes.count < length { data.append(contentsOf: repeatElement(0, count: length - bytes.count)) }
    }
}

extension Data {
    func pdU8(_ offset: Int) -> UInt8 {
        guard offset >= 0, offset < count else { return 0 }
        return self[index(startIndex, offsetBy: offset)]
    }

    func pdU16(_ offset: Int) -> UInt16 {
        UInt16(pdU8(offset)) | (UInt16(pdU8(offset + 1)) << 8)
    }

    func pdU32(_ offset: Int) -> UInt32 {
        UInt32(pdU8(offset)) |
        (UInt32(pdU8(offset + 1)) << 8) |
        (UInt32(pdU8(offset + 2)) << 16) |
        (UInt32(pdU8(offset + 3)) << 24)
    }

    func pdU64(_ offset: Int) -> UInt64 {
        UInt64(pdU32(offset)) | (UInt64(pdU32(offset + 4)) << 32)
    }

    func pdSlice(_ range: Range<Int>) -> Data {
        guard range.lowerBound >= 0, range.upperBound <= count, range.lowerBound <= range.upperBound else { return Data() }
        return subdata(in: index(startIndex, offsetBy: range.lowerBound)..<index(startIndex, offsetBy: range.upperBound))
    }
}
