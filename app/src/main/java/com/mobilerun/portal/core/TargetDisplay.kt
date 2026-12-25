package com.mobilerun.portal.core

/**
 * Personal-agent patch: when set, every UI read, phone-state read and text input uses only the
 * windows on this display (a hidden virtual display), never the focused display. The person can
 * keep using the main screen without their app being read or typed into. Null = upstream behaviour.
 */
object TargetDisplay {
    // A reset, including a switch back to the same ID, ends the old session.
    class Session(val display: Int?)
    @Volatile var session = Session(null)
        private set
    var id: Int?
        get() = session.display
        set(value) { session = Session(value) }

    fun set(display: Int?) {
        id = display
    }
}
