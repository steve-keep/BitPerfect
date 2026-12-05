package com.bitperfect.app.usb

enum class DriveSpeed(val kbps: Int, val label: String) {
    SPEED_MAX(0xFFFF, "max"),
    SPEED_16X(2822, "16x"),
    SPEED_8X(1411, "8x"),
    SPEED_4X(705, "4x"),
    SPEED_2X(352, "2x");

    fun nextSlowerOrNull(): DriveSpeed? = when (this) {
        SPEED_MAX -> SPEED_8X
        SPEED_16X -> SPEED_8X
        SPEED_8X -> SPEED_4X
        SPEED_4X -> SPEED_2X
        SPEED_2X -> null
    }
}
