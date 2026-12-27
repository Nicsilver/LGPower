package com.nic.lgpower

const val LIVE_TV_APP = "com.webos.app.livetv"

private val TUNER_ID = Regex("(live|a|d)?tv(_?\\d+)?|tuner.*|antenna.*", RegexOption.IGNORE_CASE)

/**
 * The Input picker's rows. The antenna is an app to webOS and not in its input list, so it is put on
 * top here, unless a TV does list its tuner. Its label is no sign of that: an HDMI input can be named TV.
 */
fun inputChoices(inputs: List<WebOsClient.InputSource>): List<WebOsClient.InputSource> =
    if (inputs.any { it.appId == LIVE_TV_APP || TUNER_ID.matches(it.id) }) inputs
    else listOf(WebOsClient.InputSource(LIVE_TV_APP, "TV", LIVE_TV_APP)) + inputs
