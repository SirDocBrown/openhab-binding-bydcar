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

import java.util.Set;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.openhab.core.thing.ThingTypeUID;

/**
 * Identifiers shared by the BYD vehicle binding.
 *
 * @author Andreas Rothstein - Initial contribution
 */
@NonNullByDefault
public final class BydVehicleBindingConstants {
    public static final String BINDING_ID = "bydvehicle";
    public static final ThingTypeUID THING_TYPE_CAR = new ThingTypeUID(BINDING_ID, "car");

    public static final String CHANNEL_LOCATION = "location";
    public static final String CHANNEL_REMOTE_COMMAND = "remoteCommand";
    public static final String CHANNEL_COMMAND_RESULT = "commandResult";
    public static final Set<String> CHARGING_CHANNELS = Set.of("cableConnected", "timeToFull", "scheduleEnabled",
            "scheduleStart", "scheduleEnd", "scheduleRepeat");

    private BydVehicleBindingConstants() {
    }
}
