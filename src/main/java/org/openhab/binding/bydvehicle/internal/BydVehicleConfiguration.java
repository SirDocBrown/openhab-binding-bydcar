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

/**
 * Configuration of a BYD car Thing.
 *
 * @author Andreas Rothstein - Initial contribution
 */
@NonNullByDefault
public class BydVehicleConfiguration {
    public String email = "";
    public String password = "";
    public String vin = "";
    public int refreshInterval = 15;
    public boolean enableControl;
    public String controlPin = "";
    public int climateTemperature = 21;
    public int climateDuration = 15;

    boolean controlSettingsValid() {
        return controlPin.matches("[0-9]{6}") && climateTemperature >= 15 && climateTemperature <= 31
                && climateDuration >= 10 && climateDuration <= 30 && climateDuration % 5 == 0;
    }
}
