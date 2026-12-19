package io.github.yamichi77.musedroid

import android.os.Build

/** Android 10's SDK image uses the older generic model name. Never opt in a physical phone. */
internal fun isTestEmulator() = Build.MODEL.contains("sdk_gphone") ||
    (Build.HARDWARE in setOf("ranchu", "goldfish") &&
        Build.MODEL == "Android SDK built for x86_64" && Build.DEVICE == "generic_x86_64")
