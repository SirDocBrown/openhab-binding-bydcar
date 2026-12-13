/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.bydvehicle.internal;

import org.eclipse.jdt.annotation.NonNullByDefault;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

/**
 * Remote commands supported by the binding and their BYD command types.
 *
 * @author Andreas Rothstein - Initial contribution
 */
@NonNullByDefault
enum RemoteAction {
    LOCK("LOCKDOOR"),
    UNLOCK("OPENDOOR"),
    START_CLIMATE("OPENAIR"),
    STOP_CLIMATE("CLOSEAIR"),
    CLOSE_WINDOWS("CLOSEWINDOW"),
    FLASH_LIGHTS("FLASHLIGHTNOWHISTLE");

    final String wireName;

    RemoteAction(String wireName) {
        this.wireName = wireName;
    }

    /**
     * Builds the immediate climate start parameters for a target of 15 to 31 °C and 10 to 30 minutes.
     */
    static JsonObject climateParams(int temperature, int minutes) {
        JsonObject params = new JsonObject();
        params.addProperty("airAccuracy", 1);
        params.addProperty("airConditioningMode", 1);
        params.add("airSet", JsonNull.INSTANCE);
        params.addProperty("copilotSettingTemp", temperature - 14);
        params.addProperty("cycleMode", 2);
        params.addProperty("mainSettingTemp", temperature - 14);
        params.addProperty("remoteMode", 4);
        params.addProperty("timeSpan", (minutes - 5) / 5);
        return params;
    }

    /**
     * Maps a command acknowledgement or result to PENDING, CONFIRMED or REJECTED, as pyBYD does: a
     * {@code controlState} other than 0 is final (1 confirmed, otherwise rejected); otherwise {@code res} 1 is pending,
     * 2 and 4 are confirmed and other values from 3 upwards are rejected.
     */
    static String outcome(JsonObject result) {
        String state = Telemetry.text(result, "controlState");
        if (!state.isEmpty() && !"0".equals(state)) {
            return "1".equals(state) ? "CONFIRMED" : "REJECTED";
        }
        double res = Telemetry.number(result, "res");
        if (res == 2 || res == 4) {
            return "CONFIRMED";
        }
        return res >= 3 ? "REJECTED" : "PENDING";
    }
}
