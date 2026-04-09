//
//  CaptureManager.swift
//  MannyDisplayMacOS
//

import CoreMedia
import CoreVideo
import Foundation
import ScreenCaptureKit

/// Captures one display via ScreenCaptureKit and forwards screen sample buffers.
final class CaptureManager: NSObject, SCStreamOutput, @unchecked Sendable {
    private var stream: SCStream?
    private let captureQueue = DispatchQueue(label: "com.SLVRleaf.MannyDisplay.capture", qos: .userInteractive)

    var onSampleBuffer: ((CMSampleBuffer) -> Void)?

    static func videoSize(for display: SCDisplay, maxWidth: Int = 1920, maxHeight: Int = 1080) -> (width: Int, height: Int) {
        let w = display.width
        let h = display.height
        let scale = min(1.0, min(Double(maxWidth) / Double(w), Double(maxHeight) / Double(h)))
        var nw = Int(Double(w) * scale)
        var nh = Int(Double(h) * scale)
        // H.264 macroblocks are 16×16; VT + decoders are happiest when both dimensions are multiples of 16.
        nw = max(16, (nw / 16) * 16)
        nh = max(16, (nh / 16) * 16)
        return (nw, nh)
    }

    func start(display: SCDisplay, width: Int, height: Int) async throws {
        try await stopInternal()
        let filter = SCContentFilter(display: display, excludingWindows: [])
        let config = SCStreamConfiguration()
        config.width = width
        config.height = height
        config.minimumFrameInterval = CMTime(value: 1, timescale: 30)
        config.pixelFormat = kCVPixelFormatType_32BGRA
        config.showsCursor = true
        let stream = SCStream(filter: filter, configuration: config, delegate: nil)
        try stream.addStreamOutput(self, type: .screen, sampleHandlerQueue: captureQueue)
        try await stream.startCapture()
        self.stream = stream
    }

    func stream(_ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer, of outputType: SCStreamOutputType) {
        guard outputType == .screen else { return }
        onSampleBuffer?(sampleBuffer)
    }

    func stop() async throws {
        try await stopInternal()
    }

    private func stopInternal() async throws {
        if let stream {
            try await stream.stopCapture()
        }
        stream = nil
    }
}
