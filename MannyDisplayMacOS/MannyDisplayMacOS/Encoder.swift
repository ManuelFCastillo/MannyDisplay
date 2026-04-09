//
//  Encoder.swift
//  MannyDisplayMacOS
//

import CoreMedia
import CoreVideo
import Foundation
import VideoToolbox

// Explicit BT.709-style tagging so decoders (e.g. Android) don’t guess BT.601 and tint green/gray.
private let kManny709Primaries = kCVImageBufferColorPrimaries_ITU_R_709_2
private let kManny709Transfer = kCVImageBufferTransferFunction_ITU_R_709_2
private let kManny709Matrix = kCVImageBufferYCbCrMatrix_ITU_R_709_2

/// H.264 profile for VideoToolbox (screen capture only).
enum H264EncoderProfile: String, CaseIterable, Identifiable {
    case baseline
    case main
    case high

    var id: String { rawValue }

    var label: String {
        switch self {
        case .baseline: return "Baseline"
        case .main: return "Main"
        case .high: return "High"
        }
    }

    var detail: String {
        switch self {
        case .baseline: return "Simplest stream; try if tablets show glitches on High."
        case .main: return "Good balance for many devices."
        case .high: return "Default; best compression, some SW decoders struggle."
        }
    }

    var vtProfileLevel: CFString {
        switch self {
        case .baseline: return kVTProfileLevel_H264_Baseline_AutoLevel
        case .main: return kVTProfileLevel_H264_Main_AutoLevel
        case .high: return kVTProfileLevel_H264_High_AutoLevel
        }
    }
}

/// Tunable VTCompressionSession parameters (Mac UI → [StreamSession] → [H264Encoder]).
struct H264EncoderSettings {
    var averageBitRate: Int
    var maxKeyFrameInterval: Int
    var profileLevel: CFString
    var allowFrameReordering: Bool

    static let `default` = H264EncoderSettings(
        averageBitRate: 6_000_000,
        maxKeyFrameInterval: 30,
        profileLevel: kVTProfileLevel_H264_High_AutoLevel,
        allowFrameReordering: false
    )
}

/// Real-time H.264 encoder; delivers Annex-B NAL aggregates per frame and format descriptions on changes.
final class H264Encoder: @unchecked Sendable {
    private var session: VTCompressionSession?
    private let width: Int
    private let height: Int
    private let settings: H264EncoderSettings
    private let lock = NSLock()
    /// Next encode emits an IDR (session start + new TCP viewers).
    private var forceIdrOnNextFrame = false
    private var lastReportedTcpClientCount = 0

    /// Annex-B frame data, format description (if present for this sample), keyframe flag.
    var onEncoded: ((Data, CMFormatDescription?, Bool) -> Void)?

    init(width: Int, height: Int, settings: H264EncoderSettings = .default) {
        self.width = width
        self.height = height
        self.settings = settings
    }

    func prepare() throws {
        lock.lock()
        defer { lock.unlock() }
        guard session == nil else { return }
        var s: VTCompressionSession?
        let attrs: [String: Any] = [
            kCVPixelBufferPixelFormatTypeKey as String: Int(kCVPixelFormatType_32BGRA),
            kCVPixelBufferWidthKey as String: width,
            kCVPixelBufferHeightKey as String: height,
            kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any](),
        ]
            var err = VTCompressionSessionCreate(
                allocator: kCFAllocatorDefault,
                width: Int32(width),
                height: Int32(height),
                codecType: kCMVideoCodecType_H264,
                encoderSpecification: nil,
                imageBufferAttributes: attrs as CFDictionary,
                compressedDataAllocator: nil,
                outputCallback: nil,
                refcon: nil,
                compressionSessionOut: &s
            )
        guard err == noErr, let newSession = s else {
            throw EncoderError.sessionCreateFailed(err)
        }
        VTSessionSetProperty(newSession, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(newSession, key: kVTCompressionPropertyKey_ProfileLevel, value: settings.profileLevel)
        VTSessionSetProperty(
            newSession,
            key: kVTCompressionPropertyKey_AllowFrameReordering,
            value: settings.allowFrameReordering ? kCFBooleanTrue : kCFBooleanFalse
        )
        let gop = max(1, min(settings.maxKeyFrameInterval, 600))
        VTSessionSetProperty(newSession, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: gop as CFNumber)
        let br = max(200_000, min(settings.averageBitRate, 100_000_000))
        VTSessionSetProperty(newSession, key: kVTCompressionPropertyKey_AverageBitRate, value: br as CFNumber)
        VTSessionSetProperty(newSession, key: kVTCompressionPropertyKey_ColorPrimaries, value: kManny709Primaries)
        VTSessionSetProperty(newSession, key: kVTCompressionPropertyKey_TransferFunction, value: kManny709Transfer)
        VTSessionSetProperty(newSession, key: kVTCompressionPropertyKey_YCbCrMatrix, value: kManny709Matrix)
        err = VTCompressionSessionPrepareToEncodeFrames(newSession)
        guard err == noErr else {
            VTCompressionSessionInvalidate(newSession)
            throw EncoderError.prepareFailed(err)
        }
        session = newSession
        forceIdrOnNextFrame = true
    }

    /// Call when the TCP viewer count increases so new tablets get an IDR soon after SPS/PPS.
    func noteTcpClientCount(_ count: Int) {
        lock.lock()
        defer { lock.unlock() }
        if count > lastReportedTcpClientCount {
            forceIdrOnNextFrame = true
        }
        lastReportedTcpClientCount = count
    }

    func encode(imageBuffer: CVPixelBuffer, presentationTimeStamp: CMTime) {
        lock.lock()
        let sess = session
        let forceIdr = forceIdrOnNextFrame
        if forceIdr {
            forceIdrOnNextFrame = false
        }
        lock.unlock()
        guard let sess else { return }
        Self.applyEncodeColorTags(to: imageBuffer)
        let frameProps: CFDictionary? = forceIdr
            ? [kVTEncodeFrameOptionKey_ForceKeyFrame: kCFBooleanTrue] as CFDictionary
            : nil
        VTCompressionSessionEncodeFrame(
            sess,
            imageBuffer: imageBuffer,
            presentationTimeStamp: presentationTimeStamp,
            duration: .invalid,
            frameProperties: frameProps,
            infoFlagsOut: nil
        ) { [weak self] status, infoFlags, sampleBuffer in
            guard let self, status == noErr, let sampleBuffer else { return }
            let format = CMSampleBufferGetFormatDescription(sampleBuffer)
            let isKeyframe = Self.isKeyframeFlag(infoFlags)
            let annexB = Self.annexB(from: sampleBuffer) ?? Data()
            self.onEncoded?(annexB, format, isKeyframe)
        }
    }

    /// ScreenCaptureKit buffers are often untagged; without primaries/matrix/range on the buffer, VT’s RGB→YUV path
    /// can disagree with what Android decoders assume from a sparse SPS.
    private static func applyEncodeColorTags(to imageBuffer: CVPixelBuffer) {
        CVBufferSetAttachment(imageBuffer, kCVImageBufferColorPrimariesKey, kManny709Primaries, .shouldPropagate)
        CVBufferSetAttachment(imageBuffer, kCVImageBufferTransferFunctionKey, kManny709Transfer, .shouldPropagate)
        CVBufferSetAttachment(imageBuffer, kCVImageBufferYCbCrMatrixKey, kManny709Matrix, .shouldPropagate)
    }

    func flush() {
        lock.lock()
        let sess = session
        lock.unlock()
        guard let sess else { return }
        VTCompressionSessionCompleteFrames(sess, untilPresentationTimeStamp: .positiveInfinity)
    }

    func invalidate() {
        lock.lock()
        let sess = session
        session = nil
        lock.unlock()
        if let sess {
            VTCompressionSessionInvalidate(sess)
        }
    }

    /// MDSP / `csd` style: repeated **4-byte big-endian length + RBSP** for SPS, PPS, … → Annex-B (`00 00 00 01` + NAL) for a raw `.h264` elementary stream.
    static func annexBParameterPrefix(fromCodecConfigPayload payload: Data) -> Data? {
        var out = Data()
        var o = 0
        while o + 4 <= payload.count {
            let lenBE = payload.withUnsafeBytes { raw in
                raw.loadUnaligned(fromByteOffset: o, as: UInt32.self)
            }
            let n = Int(lenBE.bigEndian)
            o += 4
            guard n > 0, o + n <= payload.count else { break }
            out.append(contentsOf: [0x00, 0x00, 0x00, 0x01])
            out.append(payload[o..<(o + n)])
            o += n
        }
        return out.isEmpty ? nil : out
    }

    /// Best-effort codec config for MDSP `0x01`: tries format (parameter sets + `avcC` atom), then Annex-B on keyframes.
    static func h264CodecConfig(from format: CMFormatDescription?, annexB: Data, isKeyframe: Bool) -> Data? {
        if let format, let c = h264CodecConfigFromFormatDescription(format) {
            return c
        }
        if isKeyframe, !annexB.isEmpty, let c = h264CodecConfigFromAnnexB(annexB) {
            return c
        }
        return nil
    }

    /// Parameter sets API, then `SampleDescriptionExtensionAtoms` / `avcC` (typical for VideoToolbox H.264).
    static func h264CodecConfigFromFormatDescription(_ format: CMFormatDescription) -> Data? {
        if let c = h264CodecConfigAVCC(from: format) {
            return c
        }
        let atoms: [AnyHashable: Any]? = {
            if let a = CMFormatDescriptionGetExtension(
                format,
                extensionKey: kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms
            ) as? [AnyHashable: Any] {
                return a
            }
            if let ex = CMFormatDescriptionGetExtensions(format) as? [String: Any],
               let nested = ex["SampleDescriptionExtensionAtoms"] as? [AnyHashable: Any] {
                return nested
            }
            return nil
        }()
        guard let atoms else {
            return nil
        }
        for (key, value) in atoms {
            let name: String = {
                if let s = key as? String { return s }
                if let n = key as? NSString { return n as String }
                return String(describing: key)
            }()
            guard name == "avcC" else { continue }
            if let d = value as? Data {
                return parseAvcCDecoderConfigToAVCCSPSPPS(d)
            }
            if let d = value as? NSData {
                return parseAvcCDecoderConfigToAVCCSPSPPS(d as Data)
            }
        }
        return nil
    }

    /// Parses ISO/IEC 14496-15 `AVCDecoderConfigurationRecord` into 4-byte length-prefixed SPS + PPS (Android-friendly).
    private static func parseAvcCDecoderConfigToAVCCSPSPPS(_ avcC: Data) -> Data? {
        guard avcC.count >= 7 else { return nil }
        let numSPS = Int(avcC[5] & 0x1F)
        guard numSPS >= 1 else { return nil }
        var idx = 6
        var spsNALs: [Data] = []
        for _ in 0..<numSPS {
            guard idx + 2 <= avcC.count else { return nil }
            let len = Int(avcC[idx]) << 8 | Int(avcC[idx + 1])
            idx += 2
            guard len > 0, idx + len <= avcC.count else { return nil }
            spsNALs.append(avcC.subdata(in: idx..<(idx + len)))
            idx += len
        }
        guard idx < avcC.count else { return nil }
        let numPPS = Int(avcC[idx])
        idx += 1
        guard numPPS >= 1 else { return nil }
        var ppsNALs: [Data] = []
        for _ in 0..<numPPS {
            guard idx + 2 <= avcC.count else { return nil }
            let len = Int(avcC[idx]) << 8 | Int(avcC[idx + 1])
            idx += 2
            guard len > 0, idx + len <= avcC.count else { return nil }
            ppsNALs.append(avcC.subdata(in: idx..<(idx + len)))
            idx += len
        }
        guard let sps = spsNALs.first, let pps = ppsNALs.first else { return nil }
        var out = Data()
        for nal in [sps, pps] {
            var lenBE = UInt32(nal.count).bigEndian
            out.append(Data(bytes: &lenBE, count: 4))
            out.append(nal)
        }
        return out
    }

    /// When `CMFormatDescription` has no parameter sets (common with VT callbacks), parse Annex-B keyframes for SPS/PPS.
    static func h264CodecConfigFromAnnexB(_ annexB: Data) -> Data? {
        let nals = nalUnitsFromAnnexB(annexB)
        var sps: Data?
        var pps: Data?
        for nal in nals {
            guard !nal.isEmpty else { continue }
            let t = Int(nal[0] & 0x1F)
            if t == 7 { sps = nal }
            if t == 8 { pps = nal }
        }
        guard let sps, let pps else { return nil }
        var out = Data()
        for nal in [sps, pps] {
            var len = UInt32(nal.count).bigEndian
            out.append(Data(bytes: &len, count: 4))
            out.append(nal)
        }
        return out
    }

    /// RBSP-only NAL bodies; each slice ends at the next start code (not including it). The previous version
    /// used “next NAL first byte” as the end index, which left the following `00 00 01` inside the prior NAL.
    private static func nalUnitsFromAnnexB(_ data: Data) -> [Data] {
        let bytes = [UInt8](data)
        var startCodeBegins: [Int] = []
        var headerLens: [Int] = []
        var i = 0
        while i + 3 < bytes.count {
            if bytes[i] == 0, bytes[i + 1] == 0 {
                let scLen: Int
                if bytes[i + 2] == 1 {
                    scLen = 3
                } else if i + 4 < bytes.count, bytes[i + 2] == 0, bytes[i + 3] == 1 {
                    scLen = 4
                } else {
                    i += 1
                    continue
                }
                startCodeBegins.append(i)
                headerLens.append(scLen)
                i += scLen
                continue
            }
            i += 1
        }
        if startCodeBegins.isEmpty { return [] }
        var out: [Data] = []
        for idx in startCodeBegins.indices {
            let bodyStart = startCodeBegins[idx] + headerLens[idx]
            let bodyEnd = idx + 1 < startCodeBegins.count ? startCodeBegins[idx + 1] : bytes.count
            if bodyStart < bodyEnd {
                out.append(Data(bytes[bodyStart..<bodyEnd]))
            }
        }
        return out
    }

    /// AVCC-style length-prefixed SPS + PPS for MDSP codec-config packets.
    static func h264CodecConfigAVCC(from format: CMFormatDescription) -> Data? {
        var paramCount: Int = 0
        var nalLengthSize: Int32 = 0
        let countStatus = CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
            format,
            parameterSetIndex: 0,
            parameterSetPointerOut: nil,
            parameterSetSizeOut: nil,
            parameterSetCountOut: &paramCount,
            nalUnitHeaderLengthOut: &nalLengthSize
        )
        guard countStatus == noErr, paramCount > 0 else { return nil }
        var out = Data()
        for i in 0..<paramCount {
            var ptr: UnsafePointer<UInt8>?
            var size = 0
            CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                format,
                parameterSetIndex: i,
                parameterSetPointerOut: &ptr,
                parameterSetSizeOut: &size,
                parameterSetCountOut: nil,
                nalUnitHeaderLengthOut: &nalLengthSize
            )
            guard let ptr, size > 0 else { continue }
            var lenBE = UInt32(size).bigEndian
            out.append(Data(bytes: &lenBE, count: 4))
            out.append(ptr, count: size)
        }
        return out.isEmpty ? nil : out
    }

    /// AVCC length-prefixed NALs in a compressed `CMSampleBuffer` (e.g. from MP4) → Annex-B for MDSP / `.h264`.
    /// Uses `nalUnitLength` from the format description (1/2/4 bytes); MP4 is not always 4-byte length.
    static func annexBFromCompressedSampleBuffer(_ sampleBuffer: CMSampleBuffer) -> Data? {
        annexB(from: sampleBuffer)
    }

    /// Bytes used before each NAL in the sample’s elementary stream (from `avcC` / format description).
    static func h264NalLengthFieldBytes(for format: CMFormatDescription?) -> Int {
        guard let format else { return 4 }
        var paramCount = 0
        var nalLen: Int32 = 0
        let err = CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
            format,
            parameterSetIndex: 0,
            parameterSetPointerOut: nil,
            parameterSetSizeOut: nil,
            parameterSetCountOut: &paramCount,
            nalUnitHeaderLengthOut: &nalLen
        )
        guard err == noErr, paramCount >= 1 else { return 4 }
        let n = Int(nalLen)
        if n == 1 || n == 2 || n == 4 { return n }
        return 4
    }

    /// `true` if this is a sync (key) sample; default `true` when attachment is absent.
    static func isSyncSample(_ sampleBuffer: CMSampleBuffer) -> Bool {
        guard let arr = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false) as? [[AnyHashable: Any]],
              let dict = arr.first else { return true }
        guard let v = dict[kCMSampleAttachmentKey_NotSync] else { return true }
        if let b = v as? Bool { return !b }
        if let n = v as? NSNumber { return !n.boolValue }
        return true
    }

    private static func annexB(from sampleBuffer: CMSampleBuffer) -> Data? {
        guard let dataBuffer = CMSampleBufferGetDataBuffer(sampleBuffer) else { return nil }
        var totalLength = 0
        guard CMBlockBufferGetDataPointer(
            dataBuffer,
            atOffset: 0,
            lengthAtOffsetOut: nil,
            totalLengthOut: &totalLength,
            dataPointerOut: nil
        ) == kCMBlockBufferNoErr, totalLength > 0 else { return nil }
        var raw = Data(count: totalLength)
        let copyStatus = raw.withUnsafeMutableBytes { rawPtr in
            CMBlockBufferCopyDataBytes(dataBuffer, atOffset: 0, dataLength: totalLength, destination: rawPtr.baseAddress!)
        }
        guard copyStatus == kCMBlockBufferNoErr else { return nil }
        let format = CMSampleBufferGetFormatDescription(sampleBuffer)
        let preferred = h264NalLengthFieldBytes(for: format)
        var out = avccElementaryStreamToAnnexB(raw, nalLengthBytes: preferred)
        if out.isEmpty, !raw.isEmpty {
            for fallback in [4, 2, 1].filter({ $0 != preferred }) {
                out = avccElementaryStreamToAnnexB(raw, nalLengthBytes: fallback)
                if !out.isEmpty { break }
            }
        }
        return out.isEmpty ? nil : out
    }

    /// One AVCC-style access unit: repeated big-endian `nalLengthBytes` + RBSP.
    private static func avccElementaryStreamToAnnexB(_ raw: Data, nalLengthBytes: Int) -> Data {
        var out = Data()
        var offset = 0
        while offset + nalLengthBytes <= raw.count {
            let nalLen: Int
            switch nalLengthBytes {
            case 1:
                nalLen = Int(raw[offset])
                offset += 1
            case 2:
                nalLen = (Int(raw[offset]) << 8) | Int(raw[offset + 1])
                offset += 2
            case 4:
                let be = raw.withUnsafeBytes { buf in
                    UInt32(bigEndian: buf.loadUnaligned(fromByteOffset: offset, as: UInt32.self))
                }
                nalLen = Int(be)
                offset += 4
            default:
                return Data()
            }
            guard nalLen > 0, offset + nalLen <= raw.count else { break }
            out.append(contentsOf: [0x00, 0x00, 0x00, 0x01])
            out.append(raw[offset..<(offset + nalLen)])
            offset += nalLen
        }
        return out
    }

    /// `kVTEncodeInfo___KeyFrame` is `1 << 3` in VideoToolbox.
    private static func isKeyframeFlag(_ flags: VTEncodeInfoFlags) -> Bool {
        (flags.rawValue & 8) != 0
    }

    enum EncoderError: Error {
        case sessionCreateFailed(OSStatus)
        case prepareFailed(OSStatus)
    }
}
