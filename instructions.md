# MannyDisplay for macOS → Android

## Goal

Build a low-latency app that sends a Mac display to an Android tablet and optionally returns touch input.

## What we can build

A Duet-like system:

* capture a Mac display with ScreenCaptureKit
* encode frames with VideoToolbox
* send frames over a custom transport
* decode and render on Android
* optionally send touch/mouse events back to the Mac

## What we cannot build

A true hardware-level DisplayPort Alt Mode sink or a Windows-style virtual display driver equivalent.

## v1 architecture

### macOS app

* Screen picker
* ScreenCaptureKit stream
* VideoToolbox H.264 encoder
* TCP transport using Network.framework
* simple framing protocol
* optional input server for touch events

### Android app

* TCP client
* MediaCodec H.264 decoder
* SurfaceView renderer
* optional touch sender

## Wire protocol v1

Each packet:

* 4 bytes magic: `MDSP`
* 1 byte version
* 1 byte type
* 4 bytes payload length
* payload

Types:

* `0x01` codec config (SPS/PPS)
* `0x02` video frame
* `0x03` resize info
* `0x10` input event
* `0x11` ping
* `0x12` pong

## Milestones

1. Mac captures one display and encodes H.264.
2. Android receives and renders the stream.
3. Add resize / bitrate controls.
4. Add touch back-channel.
5. Add polished pairing and permissions UX.

## Performance targets

* 1080p at 30 fps first
* USB or local Wi‑Fi transport
* low-latency encoder settings
* queue depth kept small

## v1 constraints

* mirror only at first
* one display at a time
* no audio yet
* no virtual monitor yet

## Recommended project layout

### macOS

* `CaptureManager.swift`
* `Encoder.swift`
* `TransportServer.swift`
* `PacketFramer.swift`
* `InputInjector.swift`

### Android

* `MainActivity.kt`
* `FrameClient.kt`
* `PacketParser.kt`
* `DecoderRenderer.kt`
* `TouchSender.kt`

## First coding task

Implement the macOS capture → encode pipeline and write encoded frames to a file or localhost socket so timing can be measured independently before building the Android client.
