package com.example.androidmannyvision

/**
 * Tweakable decode/color paths for on-device iteration. Cycle in the UI while streaming, then pick the winner.
 */
enum class DecoderColorStrategy(
    /** One-line label in the app */
    val label: String,
    /** Log tag fragment */
    val logTag: String
) {
    /** Encoder SPS as-is; no VUI rewrite. */
    RAW_ENCODER("Raw SPS", "raw"),

    /** Rewritten VUI: BT.709 + `video_full_range_flag = 0` (typical broadcast / “video” range). */
    VUI_709_LIMITED("709 VUI limited", "vui709lim"),

    /** Rewritten VUI: BT.709 + `video_full_range_flag = 1` (try if picture looks washed / bluish with limited). */
    VUI_709_FULL("709 VUI full", "vui709full"),

    /** Same as limited VUI plus [MediaFormat] BT.709 + limited + SDR transfer (API 24+). */
    VUI_LIMITED_AND_FORMAT_HINTS("709 lim + fmt hints", "vui709lim+fmt"),

    /** Same as full VUI plus [MediaFormat] BT.709 + full + SDR transfer. */
    VUI_FULL_AND_FORMAT_HINTS("709 full + fmt hints", "vui709full+fmt"),

    /** Prefer `OMX.google.h264.decoder` if present, with 709 limited VUI. */
    SOFTWARE_GOOGLE_709LIM("SW Google + 709 lim", "swgoogle+709lim"),

    /** Google software decoder + encoder SPS as-is (no VUI rewrite); true “safe decode” for black screen. */
    SOFTWARE_GOOGLE_RAW("SW Google + raw SPS", "swgoogle+raw");

    companion object {
        fun next(current: DecoderColorStrategy): DecoderColorStrategy {
            val v = values()
            return v[(current.ordinal + 1) % v.size]
        }
    }
}
