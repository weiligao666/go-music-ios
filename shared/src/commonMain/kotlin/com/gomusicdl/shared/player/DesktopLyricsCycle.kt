package com.gomusicdl.shared.player

import com.gomusicdl.shared.model.AppSettings
import com.gomusicdl.shared.model.DesktopLyricsCardStep
import com.gomusicdl.shared.model.LyricLine
import com.gomusicdl.shared.model.LyricSecondaryMode

/**
 * Pure 4-step media-card desktop / PiP floating lyrics cycle:
 * HIDDEN -> SHOWN -> LOCKED -> UNLOCKED -> HIDDEN (repeating).
 */
object DesktopLyricsCycle {

    /** A saved selection is not proof that the system attached the overlay / PiP window. */
    fun visibleStep(requested: DesktopLyricsCardStep, windowAttached: Boolean): DesktopLyricsCardStep =
        if (windowAttached) requested else DesktopLyricsCardStep.HIDDEN

    fun nextStep(current: DesktopLyricsCardStep): DesktopLyricsCardStep = when (current) {
        DesktopLyricsCardStep.HIDDEN -> DesktopLyricsCardStep.SHOWN
        DesktopLyricsCardStep.SHOWN -> DesktopLyricsCardStep.LOCKED
        DesktopLyricsCardStep.LOCKED -> DesktopLyricsCardStep.UNLOCKED
        DesktopLyricsCardStep.UNLOCKED -> DesktopLyricsCardStep.HIDDEN
    }

    fun applyCardTap(current: AppSettings): AppSettings = withStep(current, nextStep(current.desktopLyricsCardStep))

    /** Sets the exact result of a card action, not an inferred settings change. */
    fun withStep(current: AppSettings, step: DesktopLyricsCardStep): AppSettings = when (step) {
        DesktopLyricsCardStep.SHOWN -> current.copy(
            desktopLyricsEnabled = true,
            desktopLyricsLocked = false,
            desktopLyricsCloseOnNextTap = false,
        )
        DesktopLyricsCardStep.LOCKED -> current.copy(
            desktopLyricsEnabled = true,
            desktopLyricsLocked = true,
            desktopLyricsCloseOnNextTap = false,
        )
        DesktopLyricsCardStep.UNLOCKED -> current.copy(
            desktopLyricsEnabled = true,
            desktopLyricsLocked = false,
            desktopLyricsCloseOnNextTap = true,
        )
        DesktopLyricsCardStep.HIDDEN -> current.copy(
            desktopLyricsEnabled = false,
            desktopLyricsLocked = false,
            desktopLyricsCloseOnNextTap = false,
        )
    }

    /**
     * Keeps [AppSettings.desktopLyricsCloseOnNextTap] consistent across both media-card taps
     * and external updates (Settings switches, overlay toolbar lock/close, permission revocation).
     */
    fun normalize(previous: AppSettings, candidate: AppSettings): AppSettings {
        if (!candidate.desktopLyricsEnabled) {
            return candidate.copy(
                desktopLyricsLocked = false,
                desktopLyricsCloseOnNextTap = false,
            )
        }
        if (candidate.desktopLyricsLocked) {
            return candidate.copy(desktopLyricsCloseOnNextTap = false)
        }
        return when {
            !previous.desktopLyricsEnabled -> candidate.copy(desktopLyricsCloseOnNextTap = false)
            previous.desktopLyricsLocked -> candidate.copy(desktopLyricsCloseOnNextTap = true)
            else -> candidate
        }
    }

    /**
     * Resolves the secondary text line for two-line desktop / PiP floating lyrics.
     */
    fun resolveDesktopSecondaryLine(
        twoLineEnabled: Boolean,
        mode: LyricSecondaryMode,
        activeLine: LyricLine,
        nextLineText: String,
    ): String {
        if (!twoLineEnabled) return ""
        return when (mode) {
            LyricSecondaryMode.OFF -> nextLineText
            LyricSecondaryMode.TRANSLATION -> activeLine.translation.ifBlank {
                activeLine.romaji.ifBlank { nextLineText }
            }
            LyricSecondaryMode.ROMAJI -> activeLine.romaji.ifBlank {
                activeLine.translation.ifBlank { nextLineText }
            }
            LyricSecondaryMode.BOTH -> when {
                activeLine.romaji.isNotBlank() && activeLine.translation.isNotBlank() ->
                    "${activeLine.romaji} · ${activeLine.translation}"
                activeLine.romaji.isNotBlank() -> activeLine.romaji
                activeLine.translation.isNotBlank() -> activeLine.translation
                else -> nextLineText
            }
        }
    }
}
