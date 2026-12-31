package com.omnilink.ht

import android.view.KeyEvent

/**
 * The KSUN ZL60's buttons, as recorded from the radio:
 *   up     F8, then a DPAD_UP added by the radio on release, or a DPAD_LEFT after half a second
 *   down   F7, then a DPAD_DOWN added on release, or a DPAD_RIGHT after half a second
 *   green  DPAD_CENTER
 *   menu   F2
 *   red    POWER, which the radio also sends as BACK while the screen is on
 *   PTT    CHAT, and the broadcasts com.zello.ptt.down / .up, which are what OmniLink uses
 *   knob   VOLUME_UP clockwise, VOLUME_DOWN counterclockwise, handled by Android
 * The added arrows made a channel change jump back, so inside OmniLink they do nothing.
 */
object Zl60Keys {
    enum class Does { NEXT_CHANNEL, PREVIOUS_CHANNEL, LINE_UP, LINE_DOWN, MENU, NOTHING }

    /** What a button does, or null when it is not one of these. [main]: the channel screen, not a list. */
    fun does(code: Int, main: Boolean): Does? = when (code) {
        KeyEvent.KEYCODE_F8 -> if (main) Does.NEXT_CHANNEL else Does.LINE_UP
        KeyEvent.KEYCODE_F7 -> if (main) Does.PREVIOUS_CHANNEL else Does.LINE_DOWN
        KeyEvent.KEYCODE_F2, KeyEvent.KEYCODE_MENU -> Does.MENU
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> Does.NOTHING
        else -> null
    }
}
