//
//  StreamSession.swift
//  MannyDisplayMacOS
//

import AppKit
import AVFoundation
import CoreGraphics
import CoreMedia
import Foundation
import ScreenCaptureKit

private final class PipelineStats: @unchecked Sendable {
    private let lock = NSLock()
    private var framesInWindow = 0
    private var bytesInWindow = 0

    func addFrame(byteCount: Int) {
        lock.lock()
        framesInWindow += 1
        bytesInWindow += byteCount
        lock.unlock()
    }

    func drainWindow() -> (frames: Int, bytes: Int) {
        lock.lock()
        let f = framesInWindow
        let b = bytesInWindow
        framesInWindow = 0
        bytesInWindow = 0
        lock.unlock()
        return (f, b)
    }
}

enum StreamInputMode: String, CaseIterable, Identifiable {
    case screen
    case mp4File
    var id: String { rawValue }
    var label: String {
        switch self {
        case .screen: return "Screen"
        case .mp4File: return "MP4 (H.264 passthrough)"
        }
    }
}

@MainActor
final class StreamSession: ObservableObject {
    /// Default TCP listen port (matches Android receiver preset).
    static let defaultTcpPort: UInt16 = 7823

    private enum UDKey {
        static let encoderBitrateMbps = "MannyDisplay.encoderBitrateMbps"
        static let encoderKeyframeInterval = "MannyDisplay.encoderKeyframeInterval"
        static let encoderProfile = "MannyDisplay.encoderProfile"
        static let encoderAllowFrameReordering = "MannyDisplay.encoderAllowFrameReordering"
    }

    /// VideoToolbox average bitrate in Mb/s (screen capture encoder only).
    @Published var encoderBitrateMbps: Double = StreamSession.loadEncoderBitrateMbps() {
        didSet { UserDefaults.standard.set(encoderBitrateMbps, forKey: UDKey.encoderBitrateMbps) }
    }

    /// Max frames between keyframes (GOP). Lower = faster recovery / more bits.
    @Published var encoderKeyframeInterval: Int = StreamSession.loadEncoderKeyframeInterval() {
        didSet { UserDefaults.standard.set(encoderKeyframeInterval, forKey: UDKey.encoderKeyframeInterval) }
    }

    /// H.264 profile for VT encoder (screen capture only).
    @Published var encoderProfile: H264EncoderProfile = StreamSession.loadEncoderProfile() {
        didSet { UserDefaults.standard.set(encoderProfile.rawValue, forKey: UDKey.encoderProfile) }
    }

    /// B-frames / decode reordering (off = lower latency, typical for screen share).
    @Published var encoderAllowFrameReordering: Bool = StreamSession.loadEncoderAllowFrameReordering() {
        didSet { UserDefaults.standard.set(encoderAllowFrameReordering, forKey: UDKey.encoderAllowFrameReordering) }
    }

    @Published var displayItems: [DisplayItem] = []
    @Published var selectedDisplayID: UInt32?
    @Published var inputMode: StreamInputMode = .screen
    @Published var mp4FileURL: URL?
    @Published var loopMp4File = false
    @Published var isRunning = false
    @Published var statusText = "Idle"
    @Published var fps: Double = 0
    @Published var bytesPerSecond: Double = 0
    @Published var lastOutputPath: String?
    @Published var enableFileOutput = true
    @Published var enableTCP = true
    @Published var tcpPort: UInt16 = StreamSession.defaultTcpPort
    @Published var tcpConnectedClients: Int = 0
    @Published var tcpDebugLog: [String] = []
    /// True while `refreshDisplays()` is fetching `SCShareableContent` (drives a small progress UI).
    @Published var isRefreshingDisplays = false

    private let maxTCPDebugLines = 300
    private var statsLogTick: Int = 0
    private var mp4CancelBox: Mp4ReadCancelBox?

    struct DisplayItem: Identifiable, Hashable {
        let id: UInt32
        let label: String
        let pixelWidth: Int
        let pixelHeight: Int
    }

    private var displayMap: [UInt32: SCDisplay] = [:]
    private var capture: CaptureManager?
    private var encoder: H264Encoder?
    private var transport: TransportServer?
    private var fileHandle: FileHandle?
    private let pipelineQueue = DispatchQueue(label: "com.SLVRleaf.MannyDisplay.pipeline")
    private var statsTimer: Timer?
    private let pipelineStats = PipelineStats()

    enum StreamError: Error {
        case fileCreate
        case mp4ReadFailed(String)
    }

    func refreshDisplays() async {
        isRefreshingDisplays = true
        defer { isRefreshingDisplays = false }
        do {
            let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
            var map: [UInt32: SCDisplay] = [:]
            var items: [DisplayItem] = []
            for d in content.displays {
                map[d.displayID] = d
                items.append(
                    DisplayItem(
                        id: d.displayID,
                        label: "Display \(d.displayID) — \(d.width)×\(d.height)",
                        pixelWidth: d.width,
                        pixelHeight: d.height
                    )
                )
            }
            displayMap = map
            displayItems = items
            if selectedDisplayID == nil, let first = items.first {
                selectedDisplayID = first.id
            }
            let n = items.count
            statusText = n == 1
                ? "Displays refreshed — 1 display found"
                : "Displays refreshed — \(n) displays found"
        } catch {
            statusText = "Could not refresh displays: \(error.localizedDescription)"
        }
    }

    /// Opens System Settings (or System Preferences) to the Screen Recording privacy pane.
    func openScreenRecordingPrivacySettings() {
        let urlString = "x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture"
        guard let url = URL(string: urlString) else { return }
        NSWorkspace.shared.open(url)
    }

    /// Updates `statusText` every time so the menu action always gives feedback.
    func requestScreenCaptureAccess() {
        if CGPreflightScreenCaptureAccess() {
            statusText = "Screen Recording is already allowed for MannyDisplay."
            return
        }
        let granted = CGRequestScreenCaptureAccess()
        if granted {
            statusText = "Screen Recording access granted for MannyDisplay."
        } else {
            statusText =
                "Screen Recording is still off. If no dialog appeared, open System Settings › Privacy & Security › Screen Recording and enable MannyDisplay. (More › Open Screen Recording settings…)"
        }
    }

    /// Full TCP / pipeline debug text for clipboard export.
    var tcpDebugLogText: String {
        tcpDebugLog.joined(separator: "\n")
    }

    func copyTCPDebugLogToPasteboard() {
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(tcpDebugLogText, forType: .string)
    }

    func start() {
        guard !isRunning else { return }
        switch inputMode {
        case .screen:
            if !CGPreflightScreenCaptureAccess() {
                statusText = "Screen recording permission required — open System Settings → Privacy & Security → Screen Recording"
                requestScreenCaptureAccess()
                return
            }
            guard let id = selectedDisplayID, let display = displayMap[id] else {
                statusText = "Select a display"
                return
            }
            let (w, h) = CaptureManager.videoSize(for: display)
            Task {
                await startPipeline(display: display, width: w, height: h)
            }
        case .mp4File:
            guard let url = mp4FileURL else {
                statusText = "Choose an MP4 file (H.264 video track)"
                return
            }
            Task {
                await startMp4PassthroughPipeline(fileURL: url)
            }
        }
    }

    func stop() {
        guard isRunning else { return }
        mp4CancelBox?.cancelled = true
        mp4CancelBox = nil
        statsTimer?.invalidate()
        statsTimer = nil
        let cap = capture
        let enc = encoder
        let tr = transport
        let fh = fileHandle
        capture = nil
        encoder = nil
        transport = nil
        fileHandle = nil
        isRunning = false
        statusText = "Stopping…"
        // Release the TCP port before returning so a quick Start cannot bind while the old listener still exists.
        tr?.stop()
        Task {
            try? await cap?.stop()
            enc?.flush()
            enc?.invalidate()
            try? fh?.close()
            await MainActor.run {
                self.appendTCPDebugLine("--- session stopped ---")
                self.tcpConnectedClients = 0
                self.statusText = "Stopped"
                self.fps = 0
                self.bytesPerSecond = 0
            }
        }
    }

    private func startPipeline(display: SCDisplay, width: Int, height: Int) async {
        let transport = TransportServer()
        var fileURL: URL?
        var fh: FileHandle?
        let writeFile = enableFileOutput
        let useTCP = enableTCP
        let port = tcpPort

        do {
            let gop = max(1, min(encoderKeyframeInterval, 600))
            let br = max(200_000, min(Int(encoderBitrateMbps * 1_000_000), 100_000_000))

            if useTCP {
                transport.onDebugEvent = { [weak self] line in
                    Task { @MainActor [weak self] in
                        self?.appendTCPDebugLine(line)
                    }
                }
                await MainActor.run {
                    self.appendTCPDebugLine("--- new capture session (TCP) ---")
                    self.appendTCPDebugLine("session: displayID=\(display.displayID) encode=\(width)x\(height) port=\(port) fileOut=\(writeFile)")
                    self.appendTCPDebugLine(
                        "VT: profile=\(self.encoderProfile.rawValue) bitrate=\(br) b/s GOP=\(gop) Bframes=\(self.encoderAllowFrameReordering)"
                    )
                }
            }

            let resizeMDSP: Data = {
                let payload = PacketFramer.resizePayload(width: width, height: height)
                return PacketFramer.packet(type: .resize, payload: payload)
            }()

            if writeFile {
                let name = "mannydisplay-\(Int(Date().timeIntervalSince1970)).h264"
                fileURL = FileManager.default.temporaryDirectory.appendingPathComponent(name)
                guard let url = fileURL, FileManager.default.createFile(atPath: url.path, contents: nil) else {
                    throw StreamError.fileCreate
                }
                fh = try FileHandle(forWritingTo: url)
            }

            let cap = CaptureManager()
            let encSettings = H264EncoderSettings(
                averageBitRate: br,
                maxKeyFrameInterval: gop,
                profileLevel: encoderProfile.vtProfileLevel,
                allowFrameReordering: encoderAllowFrameReordering
            )
            let enc = H264Encoder(width: width, height: height, settings: encSettings)
            try enc.prepare()

            if useTCP {
                transport.onClientCountChanged = { [weak self] count in
                    Task { @MainActor [weak self] in
                        self?.tcpConnectedClients = count
                    }
                    enc.noteTcpClientCount(count)
                }
                try transport.start(port: port)
                transport.broadcast(resizeMDSP)
                transport.setWelcomeHandshake(resize: resizeMDSP, codec: nil)
                await MainActor.run {
                    self.appendTCPDebugLine("MDSP 0x03 resize: \(width)×\(height) (\(resizeMDSP.count) B on wire)")
                }
            }

            let logTCP: @Sendable (String) -> Void = { [weak self] line in
                Task { @MainActor [weak self] in self?.appendTCPDebugLine(line) }
            }
            let emitter = H264MdspEmitter(
                transport: transport,
                useTCP: useTCP,
                writeFile: writeFile,
                fileHandle: fh,
                stats: pipelineStats,
                log: logTCP
            )

            enc.onEncoded = { [weak self] annexB, format, isKeyframe in
                guard let self else { return }
                self.pipelineQueue.async {
                    emitter.emit(annexB: annexB, format: format, isKeyframe: isKeyframe)
                }
            }

            cap.onSampleBuffer = { sampleBuffer in
                guard let pb = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
                let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
                enc.encode(imageBuffer: pb, presentationTimeStamp: pts)
            }

            do {
                try await cap.start(display: display, width: width, height: height)
            } catch {
                enc.invalidate()
                throw error
            }

            await MainActor.run {
                self.capture = cap
                self.encoder = enc
                self.transport = transport
                self.fileHandle = fh
                self.lastOutputPath = fileURL?.path
                self.isRunning = true
                if useTCP {
                    self.statusText = "Running — TCP port \(port) (tablet: use this Mac's Wi-Fi IP)"
                } else {
                    self.statusText = "Running — file only"
                }
                self.startStatsTimer()
            }
        } catch {
            transport.stop()
            try? fh?.close()
            await MainActor.run {
                self.statusText = "Start failed: \(error.localizedDescription)"
            }
        }
    }

    /// Reads H.264-in-MP4 (no re-encode), emits same MDSP as live capture. Runs blocking work on [pipelineQueue].
    private func startMp4PassthroughPipeline(fileURL: URL) async {
        let transport = TransportServer()
        var outFileURL: URL?
        var fh: FileHandle?
        let writeFile = enableFileOutput
        let useTCP = enableTCP
        let port = tcpPort
        let shouldLoop = loopMp4File

        do {
            if useTCP {
                transport.onDebugEvent = { [weak self] line in
                    Task { @MainActor [weak self] in self?.appendTCPDebugLine(line) }
                }
                await MainActor.run {
                    self.appendTCPDebugLine("--- MP4 passthrough session ---")
                    self.appendTCPDebugLine(
                        "file: \(fileURL.lastPathComponent) loop=\(shouldLoop) port=\(port) fileOut=\(writeFile)"
                    )
                }
            }

            if writeFile {
                let name = "mannydisplay-mp4-\(Int(Date().timeIntervalSince1970)).h264"
                outFileURL = FileManager.default.temporaryDirectory.appendingPathComponent(name)
                guard let u = outFileURL, FileManager.default.createFile(atPath: u.path, contents: nil) else {
                    throw StreamError.fileCreate
                }
                fh = try FileHandle(forWritingTo: u)
            }

            if useTCP {
                transport.onClientCountChanged = { [weak self] count in
                    Task { @MainActor [weak self] in self?.tcpConnectedClients = count }
                }
                try transport.start(port: port)
            }

            let logTCP: @Sendable (String) -> Void = { [weak self] line in
                Task { @MainActor [weak self] in self?.appendTCPDebugLine(line) }
            }
            let emitter = H264MdspEmitter(
                transport: transport,
                useTCP: useTCP,
                writeFile: writeFile,
                fileHandle: fh,
                stats: pipelineStats,
                log: logTCP
            )

            let cancelBox = Mp4ReadCancelBox()
            await MainActor.run {
                self.mp4CancelBox = cancelBox
                self.transport = transport
                self.fileHandle = fh
                self.lastOutputPath = outFileURL?.path
                self.encoder = nil
                self.capture = nil
                self.isRunning = true
                if useTCP {
                    self.statusText = "MP4 passthrough — TCP port \(port)"
                } else {
                    self.statusText = "MP4 passthrough — file only"
                }
                self.startStatsTimer()
            }

            // MP4 read and PTS pacing run off the main actor; UI updates use MainActor.run / finalize.
            await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                Task.detached {
                    defer {
                        cont.resume()
                        Task { @MainActor [weak self] in
                            self?.finalizeMp4SessionIfNeeded()
                        }
                    }
                    do {
                        repeat {
                            if cancelBox.cancelled { break }
                            try await StreamSession.runOneMp4FilePass(
                                url: fileURL,
                                cancel: cancelBox,
                                transport: transport,
                                useTCP: useTCP,
                                emitter: emitter,
                                log: logTCP
                            )
                            emitter.resetForNewPass()
                        } while shouldLoop && !cancelBox.cancelled
                    } catch {
                        await MainActor.run { [weak self] in
                            self?.appendTCPDebugLine("MP4 error: \(error.localizedDescription)")
                            self?.statusText = "MP4 error: \(error.localizedDescription)"
                        }
                    }
                }
            }
        } catch {
            transport.stop()
            try? fh?.close()
            await MainActor.run {
                self.mp4CancelBox = nil
                self.statusText = "Start failed: \(error.localizedDescription)"
            }
        }
    }

    @MainActor
    private func finalizeMp4SessionIfNeeded() {
        mp4CancelBox = nil
        guard isRunning else { return }
        statsTimer?.invalidate()
        statsTimer = nil
        transport?.stop()
        try? fileHandle?.close()
        transport = nil
        fileHandle = nil
        isRunning = false
        tcpConnectedClients = 0
        statusText = "MP4 finished"
        fps = 0
        bytesPerSecond = 0
        appendTCPDebugLine("--- MP4 passthrough ended ---")
    }

    /// Background-only; do not touch MainActor-isolated session state from here.
    nonisolated private static func runOneMp4FilePass(
        url: URL,
        cancel: Mp4ReadCancelBox,
        transport: TransportServer,
        useTCP: Bool,
        emitter: H264MdspEmitter,
        log: @escaping @Sendable (String) -> Void
    ) async throws {
        let asset = AVURLAsset(url: url)
        let tracks = try await asset.loadTracks(withMediaType: .video)
        guard let track = tracks.first else {
            throw StreamError.mp4ReadFailed("No video track")
        }
        let descs = try await track.load(.formatDescriptions)
        guard let desc = descs.first else {
            throw StreamError.mp4ReadFailed("No format description")
        }
        let mediaSub = CMFormatDescriptionGetMediaSubType(desc)
        // 'avc1' / kCMVideoCodecType_H264 and 'avc3' (in-band params) are both H.264 in MP4.
        let avc3: FourCharCode = 0x61766333 // "avc3"
        guard mediaSub == kCMVideoCodecType_H264 || mediaSub == avc3 else {
            throw StreamError.mp4ReadFailed(
                "Video track is not H.264 (need avc1/avc3). Re-encode: ffmpeg -i in.mov -c:v libx264 -pix_fmt yuv420p out.mp4"
            )
        }

        let dim = CMVideoFormatDescriptionGetDimensions(desc)
        let rw = Int(dim.width)
        let rh = Int(dim.height)

        if useTCP {
            let resizeMDSP = PacketFramer.packet(type: .resize, payload: PacketFramer.resizePayload(width: rw, height: rh))
            transport.broadcast(resizeMDSP)
            transport.setWelcomeHandshake(resize: resizeMDSP, codec: nil)
            log("MDSP 0x03 resize (MP4): \(rw)×\(rh)")
        }

        guard let reader = try? AVAssetReader(asset: asset) else {
            throw StreamError.mp4ReadFailed("Could not create AVAssetReader")
        }
        let output = AVAssetReaderTrackOutput(track: track, outputSettings: nil)
        guard reader.canAdd(output) else {
            throw StreamError.mp4ReadFailed("Cannot add reader output")
        }
        reader.add(output)
        guard reader.startReading() else {
            throw StreamError.mp4ReadFailed(reader.error?.localizedDescription ?? "startReading failed")
        }

        var priorPTS = CMTime.invalid
        var frameIdx = 0
        var loggedAnnexBFailure = false

        while reader.status == .reading {
            if cancel.cancelled { break }
            guard let sb = output.copyNextSampleBuffer() else { break }

            guard let annexB = H264Encoder.annexBFromCompressedSampleBuffer(sb), !annexB.isEmpty else {
                if !loggedAnnexBFailure {
                    loggedAnnexBFailure = true
                    var dataLen = 0
                    if let db = CMSampleBufferGetDataBuffer(sb) {
                        _ = CMBlockBufferGetDataPointer(
                            db, atOffset: 0, lengthAtOffsetOut: nil, totalLengthOut: &dataLen, dataPointerOut: nil
                        )
                    }
                    let nlb = H264Encoder.h264NalLengthFieldBytes(for: CMSampleBufferGetFormatDescription(sb))
                    log("MP4: sample produced empty Annex-B (compressed bytes=\(dataLen), NAL length field=\(nlb) B)")
                }
                continue
            }

            let fmt = CMSampleBufferGetFormatDescription(sb)
            let keyframe = H264Encoder.isSyncSample(sb)
            emitter.emit(annexB: annexB, format: fmt, isKeyframe: keyframe)

            let pts = CMSampleBufferGetPresentationTimeStamp(sb)
            if priorPTS.isValid && priorPTS.isNumeric && pts.isNumeric {
                let dt = CMTimeSubtract(pts, priorPTS)
                let sec = dt.seconds
                if sec > 0.001, sec < 2 {
                    let ns = UInt64(min(Double(UInt64.max), max(sec * 1_000_000_000.0, 1.0)))
                    try await Task.sleep(nanoseconds: ns)
                }
            }
            priorPTS = pts
            frameIdx += 1
        }

        if frameIdx == 0 {
            log("MP4 warning: 0 frames emitted — samples missing data, wrong NAL layout, or reader failed (status=\(String(describing: reader.status)))")
        } else {
            log("MP4 pass: \(frameIdx) frames emitted, reader status=\(String(describing: reader.status))")
        }
    }

    private func startStatsTimer() {
        statsLogTick = 0
        statsTimer?.invalidate()
        statsTimer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self else { return }
                let (f, b) = self.pipelineStats.drainWindow()
                self.fps = Double(f)
                self.bytesPerSecond = Double(b)
                self.statsLogTick += 1
                if self.statsLogTick % 5 == 0 {
                    self.appendTCPDebugLine(
                        String(
                            format: "periodic: fps=%.0f encode_out=%@ TCP_clients=%d",
                            self.fps,
                            self.byteString(self.bytesPerSecond),
                            self.tcpConnectedClients
                        )
                    )
                }
            }
        }
        RunLoop.main.add(statsTimer!, forMode: .common)
    }

    private nonisolated func byteString(_ bps: Double) -> String {
        if bps >= 1_048_576 {
            return String(format: "%.1f MB/s", bps / 1_048_576)
        }
        if bps >= 1024 {
            return String(format: "%.0f KB/s", bps / 1024)
        }
        return String(format: "%.0f B/s", bps)
    }

    private func appendTCPDebugLine(_ line: String) {
        tcpDebugLog.append(line)
        if tcpDebugLog.count > maxTCPDebugLines {
            tcpDebugLog.removeFirst(tcpDebugLog.count - maxTCPDebugLines)
        }
    }

    private static func loadEncoderBitrateMbps() -> Double {
        let ud = UserDefaults.standard
        if let d = ud.object(forKey: UDKey.encoderBitrateMbps) as? Double {
            return min(max(d, 0.5), 80)
        }
        if let i = ud.object(forKey: UDKey.encoderBitrateMbps) as? Int {
            return min(max(Double(i), 0.5), 80)
        }
        return 6.0
    }

    private static func loadEncoderKeyframeInterval() -> Int {
        let ud = UserDefaults.standard
        guard ud.object(forKey: UDKey.encoderKeyframeInterval) != nil else { return 30 }
        let v = ud.integer(forKey: UDKey.encoderKeyframeInterval)
        return min(max(v, 1), 600)
    }

    private static func loadEncoderProfile() -> H264EncoderProfile {
        let s = UserDefaults.standard.string(forKey: UDKey.encoderProfile) ?? ""
        return H264EncoderProfile(rawValue: s) ?? .high
    }

    private static func loadEncoderAllowFrameReordering() -> Bool {
        if let b = UserDefaults.standard.object(forKey: UDKey.encoderAllowFrameReordering) as? Bool {
            return b
        }
        return false
    }
}

/// Shared MDSP + optional raw `.h264` writer for both VT encoder and MP4 passthrough.
private final class H264MdspEmitter: @unchecked Sendable {
    private let transport: TransportServer
    private let useTCP: Bool
    private let writeFile: Bool
    private var fileHandle: FileHandle?
    private let stats: PipelineStats
    private let log: @Sendable (String) -> Void

    private var lastCodecConfig: Data?
    private var loggedFirstVideoMDSP = false
    private let rawFileState = H264RawFileWriteState()

    init(
        transport: TransportServer,
        useTCP: Bool,
        writeFile: Bool,
        fileHandle: FileHandle?,
        stats: PipelineStats,
        log: @escaping @Sendable (String) -> Void
    ) {
        self.transport = transport
        self.useTCP = useTCP
        self.writeFile = writeFile
        self.fileHandle = fileHandle
        self.stats = stats
        self.log = log
    }

    func resetForNewPass() {
        lastCodecConfig = nil
        loggedFirstVideoMDSP = false
        rawFileState.parameterPrefix = nil
        rawFileState.beganSliceWrites = false
    }

    func emit(annexB: Data, format: CMFormatDescription?, isKeyframe: Bool) {
        let cfg = H264Encoder.h264CodecConfig(from: format, annexB: annexB, isKeyframe: isKeyframe)
        if useTCP {
            if let cfg, cfg != lastCodecConfig {
                lastCodecConfig = cfg
                let pkt = PacketFramer.packet(type: .codecConfig, payload: cfg)
                transport.setWelcomeHandshake(resize: nil, codec: pkt)
                transport.broadcast(pkt)
                let hasFD = format != nil
                log(
                    "MDSP 0x01 codec config: payload=\(cfg.count) B, frmdesc=\(hasFD ? "yes" : "no"), keyframe=\(isKeyframe), MDSP_packet=\(pkt.count) B"
                )
            }
            if !annexB.isEmpty {
                let vpkt = PacketFramer.packet(type: .videoFrame, payload: annexB)
                if !loggedFirstVideoMDSP {
                    loggedFirstVideoMDSP = true
                    log(
                        "first MDSP 0x02: annexB=\(annexB.count) B, packet=\(vpkt.count) B, keyframe=\(isKeyframe)"
                    )
                }
                transport.broadcast(vpkt)
            }
        }
        if writeFile, let fh = fileHandle, !annexB.isEmpty {
            if let cfg, let prefix = H264Encoder.annexBParameterPrefix(fromCodecConfigPayload: cfg) {
                rawFileState.parameterPrefix = prefix
            }
            if !rawFileState.beganSliceWrites {
                if let prefix = rawFileState.parameterPrefix {
                    try? fh.write(contentsOf: prefix)
                    rawFileState.beganSliceWrites = true
                } else if isKeyframe {
                    rawFileState.beganSliceWrites = true
                }
            }
            if rawFileState.beganSliceWrites {
                try? fh.write(contentsOf: annexB)
            }
        }
        stats.addFrame(byteCount: annexB.count)
    }
}

private final class Mp4ReadCancelBox: @unchecked Sendable {
    private let lock = NSLock()
    private var flag = false
    var cancelled: Bool {
        get {
            lock.lock()
            defer { lock.unlock() }
            return flag
        }
        set {
            lock.lock()
            defer { lock.unlock() }
            flag = newValue
        }
    }
}

/// Mutable state for Annex-B file capture: prepend SPS/PPS once, skip early P-frames until a decodable start.
private final class H264RawFileWriteState: @unchecked Sendable {
    var parameterPrefix: Data?
    var beganSliceWrites = false
}
