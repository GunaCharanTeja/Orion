package com.orion.emu.debug

/** The native side of the accelerator probe: libraries, neural networks devices and Vulkan facts, as text. */
object AccelProbe {
    init { System.loadLibrary("orion") }

    @JvmStatic external fun run(): String

    /** Runs the frame generation engine on this GPU and scores its picture. */
    @JvmStatic external fun selfTest(): String
}
