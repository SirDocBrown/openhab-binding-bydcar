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

import static org.openhab.binding.bydvehicle.internal.BydVehicleBindingConstants.*;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.core.library.types.StringType;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.binding.BaseThingHandler;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;
import org.openhab.core.types.UnDefType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;

/**
 * Polls one BYD car and sends remote commands. Telemetry, GPS and commands each run as one bounded sequence of
 * scheduled requests; work started for a disposed client never publishes state.
 *
 * @author Andreas Rothstein - Initial contribution
 */
@NonNullByDefault
public class BydVehicleHandler extends BaseThingHandler {
    private static final int MIN_REFRESH_MINUTES = 5;
    private static final int MAX_RESULT_POLLS = 10;
    // Time the car needs to report the effect of a command, such as a changed lock state.
    private static final int REFRESH_AFTER_COMMAND_SECONDS = 10;
    // Delays between remote command result requests used by the BYD app (33 seconds in total).
    private static final long[] COMMAND_POLL_DELAYS_MS = { 1000, 500, 500, 2000, 2000, 2000, 5000, 5000, 5000,
            10000 };

    private final Logger logger = LoggerFactory.getLogger(BydVehicleHandler.class);
    private final Map<String, State> lastStates = new HashMap<>();
    private @Nullable BydClient client;
    private @Nullable ScheduledFuture<?> pollJob;
    // Identifies the current telemetry chain; an older chain stops at its next step.
    private int pollGeneration;
    private @Nullable ScheduledFuture<?> gpsJob;
    private @Nullable ScheduledFuture<?> commandJob;
    private int refreshMinutes = 15;
    private String pinHash = "";
    private int climateTemperature;
    private int climateDuration;

    public BydVehicleHandler(Thing thing) {
        super(thing);
    }

    @Override
    public synchronized void initialize() {
        BydVehicleConfiguration config = getConfigAs(BydVehicleConfiguration.class);
        if (config.email.isBlank() || config.password.isEmpty()) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR, "@text/offline.config-invalid");
            return;
        }
        if (config.enableControl && !config.controlSettingsValid()) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR,
                    "@text/offline.control-config-invalid");
            return;
        }
        Path tables = Bangcle.defaultTablePath();
        Bangcle codec;
        try {
            codec = new Bangcle(tables);
        } catch (NoSuchFileException e) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR,
                    "@text/offline.tables-missing [\"" + tables + "\"]");
            return;
        } catch (IOException e) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR,
                    "@text/offline.tables-invalid [\"" + tables + "\"]");
            return;
        }
        BydClient active;
        try {
            pinHash = config.enableControl ? BydProtocol.md5(config.controlPin) : "";
            active = new BydClient(config.email.strip(), config.password, config.vin.strip(), codec,
                    BydClient.newHttpClient());
        } catch (GeneralSecurityException e) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, "@text/offline.codec-unavailable");
            return;
        }
        climateTemperature = config.climateTemperature;
        climateDuration = config.climateDuration;
        refreshMinutes = Math.max(MIN_REFRESH_MINUTES, config.refreshInterval);
        client = active;
        publish(CHANNEL_COMMAND_RESULT, new StringType(config.enableControl ? "READY" : "DISABLED"));
        updateStatus(ThingStatus.UNKNOWN);
        startPolling(active, 0);
    }

    @Override
    public synchronized void dispose() {
        BydClient active = client;
        client = null;
        pollJob = cancel(pollJob);
        gpsJob = cancel(gpsJob);
        commandJob = cancel(commandJob);
        if (active != null) {
            active.stop();
        }
        pinHash = "";
        lastStates.clear();
        super.dispose();
    }

    private static @Nullable ScheduledFuture<?> cancel(@Nullable ScheduledFuture<?> job) {
        if (job != null) {
            job.cancel(true);
        }
        return null;
    }

    /**
     * Starts a new telemetry chain after the given delay and stops the current one. Must be called with the lock held.
     */
    private void startPolling(BydClient active, int delaySeconds) {
        ScheduledFuture<?> current = pollJob;
        if (current != null) {
            current.cancel(false);
        }
        int generation = ++pollGeneration;
        pollJob = scheduler.schedule(() -> poll(active, generation, "", 0), delaySeconds, TimeUnit.SECONDS);
    }

    private boolean isCurrent(BydClient active, int generation) {
        return active.equals(client) && generation == pollGeneration;
    }

    /**
     * Requests a telemetry sample. While the car is waking up, the cloud returns a serial to poll for the result.
     */
    private void poll(BydClient active, int generation, String serial, int attempt) {
        try {
            JsonObject data = active.read(serial);
            boolean ready = Telemetry.ready(data);
            synchronized (this) {
                if (!isCurrent(active, generation)) {
                    return;
                }
                if (ready) {
                    Telemetry.states(data).forEach(this::publish);
                    updateStatus(ThingStatus.ONLINE);
                } else {
                    String next = Telemetry.text(data, "requestSerial");
                    next = next.isBlank() ? serial : next;
                    if (!next.isBlank() && attempt < MAX_RESULT_POLLS) {
                        String token = next;
                        pollJob = scheduler.schedule(() -> poll(active, generation, token, attempt + 1), 1500,
                                TimeUnit.MILLISECONDS);
                        return;
                    }
                    updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                            "@text/offline.vehicle-unavailable");
                }
            }
            if (ready) {
                readExtras(active);
            }
        } catch (InterruptedException | InterruptedIOException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (BydClient.SetupException e) {
            reportFailure(active, generation, ThingStatusDetail.CONFIGURATION_ERROR, e.getMessage());
        } catch (BydClient.BydApiException e) {
            reportFailure(active, generation, ThingStatusDetail.COMMUNICATION_ERROR,
                    "1001".equals(e.code) ? "@text/offline.live-data-unavailable" : e.getMessage());
        } catch (IOException e) {
            // Only messages of plain IOExceptions are written by this binding; others may contain response data.
            reportFailure(active, generation, ThingStatusDetail.COMMUNICATION_ERROR,
                    e.getClass() == IOException.class ? e.getMessage() : "@text/offline.request-failed");
        } catch (GeneralSecurityException | RuntimeException e) {
            logFailure("telemetry request", e);
            reportFailure(active, generation, ThingStatusDetail.COMMUNICATION_ERROR, "@text/offline.request-failed");
        }
        synchronized (this) {
            if (isCurrent(active, generation)) {
                pollJob = scheduler.schedule(() -> poll(active, generation, "", 0), refreshMinutes, TimeUnit.MINUTES);
            }
        }
    }

    private void readExtras(BydClient active) throws InterruptedException {
        synchronized (this) {
            if (!active.equals(client)) {
                return;
            }
            if (isLinked(CHANNEL_LOCATION) && gpsJob == null) {
                gpsJob = scheduler.schedule(() -> gps(active, "", 0), 0, TimeUnit.SECONDS);
            }
        }
        if (CHARGING_CHANNELS.stream().noneMatch(this::isLinked)) {
            return;
        }
        Map<String, State> values;
        try {
            values = Telemetry.charging(active.charging());
        } catch (InterruptedIOException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            logFailure("charging request", e);
            values = Telemetry.charging(new JsonObject());
        }
        synchronized (this) {
            if (active.equals(client)) {
                values.forEach(this::publish);
            }
        }
    }

    private void gps(BydClient active, String serial, int attempt) {
        State fix = UnDefType.UNDEF;
        String next = "";
        try {
            JsonObject response = active.gps(serial);
            fix = Telemetry.location(response);
            String received = Telemetry.text(response, "requestSerial");
            next = received.isEmpty() ? serial : received;
        } catch (InterruptedException | InterruptedIOException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            logFailure("GPS request", e);
        }
        synchronized (this) {
            if (!active.equals(client)) {
                return;
            }
            if (fix == UnDefType.UNDEF && !next.isEmpty() && attempt < MAX_RESULT_POLLS
                    && isLinked(CHANNEL_LOCATION)) {
                String token = next;
                gpsJob = scheduler.schedule(() -> gps(active, token, attempt + 1), 1500, TimeUnit.MILLISECONDS);
            } else {
                gpsJob = null;
                // Without a valid fix the channel keeps the last known position.
                if (fix != UnDefType.UNDEF) {
                    publish(CHANNEL_LOCATION, fix);
                }
            }
        }
    }

    @Override
    public synchronized void handleCommand(ChannelUID channelUID, Command command) {
        String channel = channelUID.getId();
        if (CHANNEL_REMOTE_COMMAND.equals(channel) && command instanceof StringType requested) {
            startCommand(requested.toString());
        } else if (command instanceof RefreshType) {
            State cached = lastStates.get(channel);
            if (cached != null) {
                updateState(channelUID, cached);
            }
        }
    }

    private void startCommand(String requested) {
        RemoteAction action;
        try {
            action = RemoteAction.valueOf(requested);
        } catch (IllegalArgumentException e) {
            publish(CHANNEL_COMMAND_RESULT, new StringType("INVALID: " + requested));
            return;
        }
        BydClient active = client;
        if (pinHash.isEmpty() || active == null) {
            publish(CHANNEL_COMMAND_RESULT, new StringType(action.name() + ": DISABLED"));
            return;
        }
        if (commandJob != null) {
            publish(CHANNEL_COMMAND_RESULT, new StringType(action.name() + ": BUSY"));
            return;
        }
        publish(CHANNEL_COMMAND_RESULT, new StringType(action.name() + ": PENDING"));
        String pin = pinHash;
        int temperature = climateTemperature;
        int minutes = climateDuration;
        commandJob = scheduler.schedule(() -> send(active, action, pin, temperature, minutes, "", 0), 0,
                TimeUnit.SECONDS);
    }

    /**
     * Sends a command once, then polls its result. A lost response is reported as UNCONFIRMED, never resent.
     */
    private void send(BydClient active, RemoteAction action, String pin, int temperature, int minutes, String serial,
            int attempt) {
        String outcome = "UNCONFIRMED";
        String next = "";
        try {
            JsonObject response = active.control(action, pin, temperature, minutes, serial);
            outcome = RemoteAction.outcome(response);
            // The cloud may answer with a new serial; the next result request follows it.
            String received = Telemetry.text(response, "requestSerial");
            next = received.isEmpty() ? serial : received;
            logger.debug("BYD {} {} {}: controlState={}, res={}, outcome={}", action,
                    serial.isEmpty() ? "trigger" : "poll", attempt, Telemetry.text(response, "controlState"),
                    Telemetry.text(response, "res"), outcome);
        } catch (InterruptedException | InterruptedIOException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (BydClient.BydApiException e) {
            // A rejected trigger was not executed. A failed result poll leaves the outcome open.
            if (serial.isEmpty()) {
                outcome = "6024".equals(e.code) ? "BUSY" : "REJECTED (code " + e.code + ")";
            }
        } catch (BydClient.PinRejectedException e) {
            outcome = "REJECTED";
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            logFailure("remote command", e);
        }
        synchronized (this) {
            if (!active.equals(client)) {
                return;
            }
            if ("PENDING".equals(outcome) && !next.isEmpty() && attempt < COMMAND_POLL_DELAYS_MS.length) {
                String token = next;
                commandJob = scheduler.schedule(
                        () -> send(active, action, pin, temperature, minutes, token, attempt + 1),
                        COMMAND_POLL_DELAYS_MS[attempt], TimeUnit.MILLISECONDS);
                return;
            }
            commandJob = null;
            String result = "PENDING".equals(outcome) ? "UNCONFIRMED" : outcome;
            publish(CHANNEL_COMMAND_RESULT, new StringType(action.name() + ": " + result));
            if ("CONFIRMED".equals(result) || "UNCONFIRMED".equals(result)) {
                // Show the effect of the command, for example the new lock state, without waiting for the next poll.
                startPolling(active, REFRESH_AFTER_COMMAND_SECONDS);
            }
        }
    }

    private void publish(String channel, State state) {
        lastStates.put(channel, state);
        updateState(channel, state);
    }

    private synchronized void reportFailure(BydClient active, int generation, ThingStatusDetail detail,
            @Nullable String message) {
        if (isCurrent(active, generation)) {
            updateStatus(ThingStatus.OFFLINE, detail, message);
        }
    }

    private void logFailure(String operation, Exception failure) {
        if (failure.getClass() == IOException.class) {
            // Messages of plain IOExceptions are written by this binding and contain no response data.
            logger.debug("BYD {} failed: {}", operation, failure.getMessage());
            return;
        }
        if (failure instanceof IOException) {
            logger.debug("BYD {} failed: {}", operation, failure.getClass().getSimpleName());
            return;
        }
        // Anything else is a defect. Its message may contain response or account data, so log only type and stack.
        Throwable trace = new Throwable(failure.getClass().getName());
        trace.setStackTrace(failure.getStackTrace());
        logger.warn("Unexpected failure during BYD {}", operation, trace);
    }
}
