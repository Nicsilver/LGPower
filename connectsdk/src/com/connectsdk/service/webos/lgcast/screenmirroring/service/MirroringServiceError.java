/*
 * Copyright (c) 2020 LG Electronics Inc.
 * SPDX-License-Identifier: LicenseRef-LGE-Proprietary
 */
package com.connectsdk.service.webos.lgcast.screenmirroring.service;

public enum MirroringServiceError {
    ERROR_GENERIC,
    ERROR_CONNECTION_CLOSED,
    ERROR_DEVICE_SHUTDOWN,
    ERROR_RENDERER_TERMINATED,
    ERROR_STOPPED_BY_NOTIFICATION,
    // LG Cast fork: lets LGPower tell "the user declined the TV pairing prompt" apart from a
    // generic failed start. Reported before the start response in onPairingRejected().
    ERROR_PAIRING_REJECTED;
}
