package com.henry.kite.airplay.session

import com.henry.kite.airplay.discovery.AirPlayReceiver

/** Raised when the receiver requires an AirPlay password and none was supplied. */
class PasswordRequiredException(val receiver: AirPlayReceiver) :
    Exception("Receiver requires an AirPlay password")
