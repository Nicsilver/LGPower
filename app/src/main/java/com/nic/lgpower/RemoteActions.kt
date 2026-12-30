package com.nic.lgpower

/** A level control's gestures, wired to the TV. */
interface LevelActions {
    fun step(up: Boolean)
    fun dragTo(level: Int)
    fun dragEnd(level: Int)
    /** The drag was taken away at [level], which is not sent: nobody chose it. */
    fun dragCancel(level: Int)
    fun swipeEnabled(): Boolean
}

/** A key that is held: sends on [down] and repeats until [up]. */
interface HoldKey {
    fun down()
    fun up()
}

/**
 * What a layout can do. The remote screen implements it with the code the full remote's
 * own buttons run, so a layout is only another view over the same actions.
 */
interface RemoteActions {
    val volume: LevelActions
    fun arrow(arrow: Arrow): HoldKey
    /** Makes [pad] a touchpad: pointer moves, tap to click, two fingers scroll. */
    fun touchpad(pad: android.view.View)
    fun ok()
    /** A remote key by its webOS name: BACK, EXIT, HOME, MENU, a digit, REWIND, FASTFORWARD, GUIDE, INFO. */
    fun press(key: String)
    fun playPause()
    fun power()
    fun powerIr()
    fun toggleMute()
    fun channel(up: Boolean)
    fun launchApp(appId: String)
    /** For a button whose app or input this TV no longer has. */
    fun notOnTv(name: String)
    fun openInputs()
    fun openKeyboard()
    fun openShortcutSettings()
    /** PLAY or PAUSE by itself, which the Play/Pause button then goes on from. */
    fun playKey(key: String)
    /** One volume step, with the feedback a button gives; a slider's ends use [volume]. */
    fun stepVolume(up: Boolean)
    fun stepBrightness(up: Boolean)
    fun liveTv()
    fun switchInput(inputId: String)
    fun screenOff()
    fun openPictureModes()
    fun openSoundModes()
    fun setPictureMode(mode: String)
    fun setSoundMode(mode: String)
    fun openColorKeys()
    fun openMediaKeys()
    fun openNumpad()
    fun openServiceMenu()
    /** Makes [button] the Touchpad button: drag from it to move the pointer, hold still to lock the pad open. */
    fun touchpadButton(button: android.view.View)
}
