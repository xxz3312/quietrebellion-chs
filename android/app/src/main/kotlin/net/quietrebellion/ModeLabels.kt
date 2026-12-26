package net.quietrebellion

import android.content.Context

/** Translate firmware presets and known voice prompts, not user-created names. */
internal fun Context.modeLabel(index: Int, name: String): String = when (index) {
    0 -> getString(R.string.str_mode_quiet)
    1 -> getString(R.string.str_mode_aware)
    2 -> getString(R.string.str_mode_immersion)
    3 -> getString(R.string.str_mode_cinema)
    255 -> getString(R.string.str_mode_custom)
    else -> {
        val prompt = name.takeIf { it.startsWith(QcUltra2.PROMPT_PREFIX) }
            ?.removePrefix(QcUltra2.PROMPT_PREFIX)?.toIntOrNull()
        val resource = when (prompt) {
            1 -> R.string.str_mode_quiet
            2 -> R.string.str_mode_aware
            7 -> R.string.str_prompt_commute
            8 -> R.string.str_prompt_outdoor
            9 -> R.string.str_prompt_workout
            10 -> R.string.str_prompt_home
            11 -> R.string.str_prompt_work
            12 -> R.string.str_prompt_music
            13 -> R.string.str_prompt_focus
            14 -> R.string.str_prompt_relax
            20 -> R.string.str_prompt_run
            21 -> R.string.str_prompt_walk
            34 -> R.string.str_mode_immersion
            35 -> R.string.str_prompt_stereo
            36 -> R.string.str_mode_cinema
            else -> null
        }
        if (resource != null) getString(resource)
        else if (name == QcUltra2.UNKNOWN_MODE || name == "Mode $index")
            getString(R.string.str_mode_unknown, index + 1)
        else name
    }
}
