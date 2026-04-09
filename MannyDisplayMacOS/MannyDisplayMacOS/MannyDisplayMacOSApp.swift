//
//  MannyDisplayMacOSApp.swift
//  MannyDisplayMacOS
//
//  Created by Manuel Castillo on 4/7/26.
//

import AppKit
import SwiftUI

/// Reduces AppKit “Failed to stat … restorecount.plist” noise in sandboxed apps by opting out of
/// restorable window state (we don’t need session restore for a streaming utility).
///
/// Note: Console lines such as `TUINSRemoteViewController … viewServiceDidTerminateWithError` come from
/// Apple’s SwiftUI / text-input stack, not from this app; there is no supported override to silence them.
private final class AppDelegate: NSObject, NSApplicationDelegate {
    private var windowKeyObserver: NSObjectProtocol?

    func applicationSupportsSecureRestorableState(_ app: NSApplication) -> Bool {
        false
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        disableRestorationForWindows(NSApplication.shared.windows)
        windowKeyObserver = NotificationCenter.default.addObserver(
            forName: NSWindow.didBecomeKeyNotification,
            object: nil,
            queue: .main
        ) { note in
            guard let window = note.object as? NSWindow else { return }
            window.isRestorable = false
        }
    }

    func applicationDidBecomeActive(_ notification: Notification) {
        disableRestorationForWindows(NSApplication.shared.windows)
    }

    deinit {
        if let obs = windowKeyObserver {
            NotificationCenter.default.removeObserver(obs)
        }
    }

    private func disableRestorationForWindows(_ windows: [NSWindow]) {
        for window in windows {
            window.isRestorable = false
        }
    }
}

// SceneBuilder does not allow `if #available` around `WindowGroup`, so we pick the App type at launch.
@available(macOS 15.0, *)
private struct MannyDisplayMacOSApp15: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate

    var body: some Scene {
        WindowGroup {
            ContentView()
        }
        .defaultSize(width: 540, height: 720)
        .windowResizability(.contentMinSize)
        .restorationBehavior(.disabled)
    }
}

private struct MannyDisplayMacOSApp14: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate

    var body: some Scene {
        WindowGroup {
            ContentView()
        }
        .defaultSize(width: 540, height: 720)
        .windowResizability(.contentMinSize)
    }
}

@main
enum MannyDisplayMacOSApp {
    static func main() {
        if #available(macOS 15.0, *) {
            MannyDisplayMacOSApp15.main()
        } else {
            MannyDisplayMacOSApp14.main()
        }
    }
}
