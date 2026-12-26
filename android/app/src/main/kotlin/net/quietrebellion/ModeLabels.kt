package net.quietrebellion

import android.content.Context

/** Translate only firmware-defined presets; leave user-created mode names untouched. */
internal fun Context.modeLabel(index: Int, name: String): String = when (index) {
    0 -> getString(R.string.str_mode_quiet)
    1 -> getString(R.string.str_mode_aware)
    2 -> getString(R.string.str_mode_immersion)
    3 -> getString(R.string.str_mode_cinema)
    255 -> getString(R.string.str_mode_custom)
    else -> name
}
