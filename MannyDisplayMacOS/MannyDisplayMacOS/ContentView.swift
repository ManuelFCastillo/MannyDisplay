//
//  ContentView.swift
//  MannyDisplayMacOS
//

import AppKit
import SwiftUI
import UniformTypeIdentifiers

struct ContentView: View {
    @StateObject private var session = StreamSession()
    @State private var logCopiedNotice = false

    private var tcpPortInt: Binding<Int> {
        Binding(
            get: { Int(session.tcpPort) },
            set: { session.tcpPort = Self.clampPort($0) }
        )
    }

    private static func clampPort(_ value: Int) -> UInt16 {
        UInt16(clamping: min(max(value, 1), 65_535))
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                header
                captureSection
                encoderSection
                outputSection
                networkSection
                statusSection
                if session.enableTCP || session.isRunning {
                    tcpDebugSection
                }
            }
            .padding(20)
            .padding(.bottom, 12)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .frame(minWidth: 480, minHeight: 620)
        .background(Color(nsColor: .windowBackgroundColor))
        .safeAreaInset(edge: .bottom, spacing: 0) {
            bottomActionBar
        }
        .background(WindowRestorationOff())
        .task {
            await session.refreshDisplays()
        }
    }

    private var header: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("MannyDisplay")
                .font(.largeTitle.weight(.semibold))
            Text("Stream H.264 to devices on your LAN")
                .font(.subheadline)
                .foregroundStyle(.secondary)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var captureSection: some View {
        SectionCard(title: "Capture") {
            VStack(alignment: .leading, spacing: 14) {
                LabeledContent("Source") {
                    Picker("Source", selection: $session.inputMode) {
                        ForEach(StreamInputMode.allCases) { mode in
                            Text(mode.label).tag(mode)
                        }
                    }
                    .labelsHidden()
                    .pickerStyle(.segmented)
                    .frame(maxWidth: 380)
                }
                .disabled(session.isRunning)

                if session.inputMode == .screen {
                    LabeledContent("Display") {
                        Picker("Display", selection: $session.selectedDisplayID) {
                            Text("—").tag(Optional<UInt32>.none)
                            ForEach(session.displayItems) { item in
                                Text(item.label).tag(Optional(item.id))
                            }
                        }
                        .labelsHidden()
                        .frame(minWidth: 240, maxWidth: .infinity, alignment: .leading)
                    }
                    .disabled(session.isRunning)
                } else {
                    mp4Controls
                }
            }
        }
    }

    private var mp4Controls: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 12) {
                Button("Choose MP4…") {
                    let panel = NSOpenPanel()
                    panel.allowedContentTypes = [.mpeg4Movie, .movie]
                    panel.allowsMultipleSelection = false
                    panel.canChooseDirectories = false
                    if panel.runModal() == .OK, let url = panel.url {
                        session.mp4FileURL = url
                    }
                }
                .disabled(session.isRunning)
                if let name = session.mp4FileURL?.lastPathComponent {
                    Text(name)
                        .font(.callout)
                        .lineLimit(1)
                        .truncationMode(.middle)
                        .foregroundStyle(.secondary)
                }
            }
            Toggle("Loop MP4", isOn: $session.loopMp4File)
                .disabled(session.isRunning)
            Text("Video track must be H.264 (most phone or camera MP4). HEVC is not supported.")
                .font(.caption)
                .foregroundStyle(.tertiary)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    /// Screen-capture VideoToolbox settings (persist in UserDefaults). MP4 mode ignores these.
    private var encoderSection: some View {
        SectionCard(title: "Encoder (screen capture)") {
            VStack(alignment: .leading, spacing: 14) {
                Text("MP4 mode uses the file’s H.264 as-is. These apply when Source is Screen.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)

                LabeledContent("Bitrate") {
                    HStack(spacing: 10) {
                        Slider(value: $session.encoderBitrateMbps, in: 1...25, step: 0.5)
                        Text(String(format: "%.1f Mb/s", session.encoderBitrateMbps))
                            .font(.callout.monospacedDigit())
                            .frame(width: 76, alignment: .trailing)
                    }
                }

                LabeledContent("Keyframe every") {
                    Stepper(value: $session.encoderKeyframeInterval, in: 1...120) {
                        Text("\(session.encoderKeyframeInterval) frames")
                            .frame(minWidth: 120, alignment: .leading)
                    }
                }

                LabeledContent("Profile") {
                    Picker("Profile", selection: $session.encoderProfile) {
                        ForEach(H264EncoderProfile.allCases) { p in
                            Text(p.label).tag(p)
                        }
                    }
                    .labelsHidden()
                    .frame(maxWidth: 280, alignment: .leading)
                }

                Text(session.encoderProfile.detail)
                    .font(.caption)
                    .foregroundStyle(.tertiary)
                    .fixedSize(horizontal: false, vertical: true)

                Toggle("Allow B-frames (frame reordering)", isOn: $session.encoderAllowFrameReordering)
                Text("Usually leave off for screen sharing. On can add decode reordering on the tablet.")
                    .font(.caption)
                    .foregroundStyle(.tertiary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .disabled(session.isRunning)
        }
    }

    private var outputSection: some View {
        SectionCard(title: "Output") {
            VStack(alignment: .leading, spacing: 12) {
                Toggle("Write raw .h264 file", isOn: $session.enableFileOutput)
                Toggle("TCP stream (MDSP)", isOn: $session.enableTCP)
            }
            .disabled(session.isRunning)
        }
    }

    private var networkSection: some View {
        SectionCard(title: "Network") {
            VStack(alignment: .leading, spacing: 10) {
                LabeledContent("Listen port") {
                    TextField(
                        "Port",
                        value: tcpPortInt,
                        format: IntegerFormatStyle<Int>().grouping(.never)
                    )
                    .multilineTextAlignment(.trailing)
                    .frame(width: 92)
                    .textFieldStyle(.roundedBorder)
                }
                .disabled(session.isRunning || !session.enableTCP)
                Text(
                    "On the tablet, use this Mac’s Wi-Fi IP and port \(session.tcpPort) " +
                        "(default \(StreamSession.defaultTcpPort))."
                )
                .font(.caption)
                .foregroundStyle(.tertiary)
                .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private var statusSection: some View {
        SectionCard(title: "Status") {
            VStack(alignment: .leading, spacing: 10) {
                HStack(alignment: .firstTextBaseline, spacing: 10) {
                    Text(session.statusText)
                        .font(.body)
                        .textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    if session.isRefreshingDisplays {
                        ProgressView()
                            .controlSize(.small)
                            .help("Refreshing display list…")
                    }
                }
                HStack(spacing: 16) {
                    Label(
                        String(format: "%.0f fps", session.fps),
                        systemImage: "gauge.with.dots.needle.67percent"
                    )
                    Label(byteString(session.bytesPerSecond), systemImage: "arrow.up.arrow.down")
                }
                .font(.callout)
                .foregroundStyle(.secondary)
                if let path = session.lastOutputPath {
                    outputPathBlock(path: path)
                }
            }
        }
    }

    private func outputPathBlock(path: String) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(path)
                .font(.caption)
                .textSelection(.enabled)
                .foregroundStyle(.tertiary)
                .frame(maxWidth: .infinity, alignment: .leading)
            Button {
                revealInFinder(path: path)
            } label: {
                Label("Reveal in Finder", systemImage: "folder")
            }
            .buttonStyle(.bordered)
            .controlSize(.small)
        }
    }

    private var tcpDebugSection: some View {
        SectionCard(title: "TCP debug") {
            VStack(alignment: .leading, spacing: 10) {
                HStack(alignment: .center) {
                    Label(
                        "Connected clients: \(session.tcpConnectedClients)",
                        systemImage: "link"
                    )
                    .font(.subheadline.weight(.medium))
                    Spacer()
                    Button {
                        session.copyTCPDebugLogToPasteboard()
                        logCopiedNotice = true
                        DispatchQueue.main.asyncAfter(deadline: .now() + 2) {
                            logCopiedNotice = false
                        }
                    } label: {
                        Label(logCopiedNotice ? "Copied" : "Copy log", systemImage: "doc.on.doc")
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.small)
                    .disabled(session.tcpDebugLog.isEmpty)
                }
                .foregroundStyle(.secondary)

                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 3) {
                        ForEach(Array(session.tcpDebugLog.enumerated()), id: \.offset) { _, line in
                            Text(line)
                                .font(.system(.footnote, design: .monospaced))
                                .textSelection(.enabled)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                    }
                    .padding(10)
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .frame(minHeight: 160, idealHeight: 240)
                .background(Color(nsColor: .textBackgroundColor))
                .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                .overlay {
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .strokeBorder(Color(nsColor: .separatorColor).opacity(0.45), lineWidth: 1)
                }
            }
        }
    }

    private var bottomActionBar: some View {
        HStack(alignment: .center, spacing: 14) {
            Button {
                if session.isRunning {
                    session.stop()
                } else {
                    session.start()
                }
            } label: {
                Text(session.isRunning ? "Stop streaming" : "Start streaming")
                    .font(.body.weight(.semibold))
                    .frame(minWidth: 148)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .keyboardShortcut(.defaultAction)

            Spacer(minLength: 12)

            Menu {
                Button("Refresh displays") {
                    Task { await session.refreshDisplays() }
                }
                .disabled(session.isRunning)
                Divider()
                Button("Request screen capture permission") {
                    session.requestScreenCaptureAccess()
                }
                .disabled(session.isRunning || session.inputMode != .screen)
                Button("Open Screen Recording settings…") {
                    session.openScreenRecordingPrivacySettings()
                }
                .disabled(session.isRunning || session.inputMode != .screen)
            } label: {
                Label("More", systemImage: "ellipsis.circle")
            }
            .menuStyle(.borderlessButton)
            .fixedSize()
        }
        .padding(.horizontal, 20)
        .padding(.vertical, 14)
        .background(.bar)
        .overlay(alignment: .top) {
            Divider()
        }
    }

    private func byteString(_ bps: Double) -> String {
        if bps >= 1_048_576 {
            return String(format: "%.1f MB/s", bps / 1_048_576)
        }
        if bps >= 1024 {
            return String(format: "%.0f KB/s", bps / 1024)
        }
        return String(format: "%.0f B/s", bps)
    }

    private func revealInFinder(path: String) {
        let url = URL(fileURLWithPath: path)
        if FileManager.default.fileExists(atPath: path) {
            NSWorkspace.shared.activateFileViewerSelecting([url])
        } else {
            let folder = url.deletingLastPathComponent()
            NSWorkspace.shared.open(folder)
        }
    }
}

// MARK: - Section chrome

private struct SectionCard<Content: View>: View {
    let title: String
    @ViewBuilder let content: () -> Content

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(title.uppercased())
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)
                .tracking(0.5)
            content()
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background {
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(Color(nsColor: .controlBackgroundColor))
        }
        .overlay {
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .strokeBorder(Color(nsColor: .separatorColor).opacity(0.35), lineWidth: 1)
        }
    }
}

/// Ensures the hosting `NSWindow` is not restorable once it exists (SwiftUI windows can appear after `applicationDidFinishLaunching`).
private struct WindowRestorationOff: NSViewRepresentable {
    func makeNSView(context: Context) -> NSView {
        let v = NSView(frame: .zero)
        DispatchQueue.main.async {
            v.window?.isRestorable = false
        }
        return v
    }

    func updateNSView(_ nsView: NSView, context: Context) {
        DispatchQueue.main.async {
            nsView.window?.isRestorable = false
        }
    }
}

#Preview {
    ContentView()
        .frame(width: 520, height: 720)
}
