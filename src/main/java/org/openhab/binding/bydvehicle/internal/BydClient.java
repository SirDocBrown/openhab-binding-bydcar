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

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Set;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.bydvehicle.internal.BydProtocol.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Client for the European BYD cloud, bound to one account and one vehicle.
 *
 * <p>
 * Uses the JDK HTTP client instead of the shared Jetty client: openHAB 5.2 ships Jetty 9.4 and later 5.x releases
 * ship Jetty 12, whose client APIs are incompatible. The JDK client keeps one build working across both.
 *
 * @author Andreas Rothstein - Initial contribution
 */
@NonNullByDefault
final class BydClient {
    private static final String API = "https://dilinkappoversea-eu.byd.auto";
    private static final String LOGIN = "/app/account/login";
    private static final String CONTROL_TRIGGER = "/control/remoteControl";
    private static final Set<String> EXPIRED = Set.of("1002", "1011", "1030", "3001", "3003");
    // A remote command reaches the cloud at most twice, and a repeat only follows an explicit cloud rejection.
    private static final int MAX_TRIGGER_SENDS = 2;

    private final Logger logger = LoggerFactory.getLogger(BydClient.class);
    private final HttpClient http;
    private final BydProtocol protocol;
    private final Bangcle codec;
    private final String requestedVin;

    private @Nullable Session session;
    private String vin = "";
    private boolean guest;
    // Endpoints that were refused with both account roles during this session.
    private final Set<String> failedRoleSwitches = new HashSet<>();
    private String verifiedPin = "";
    private long clockOffset;
    private int triggerSends;

    BydClient(String email, String password, String requestedVin, HttpClient http)
            throws GeneralSecurityException, IOException {
        this.protocol = new BydProtocol(email, password);
        this.codec = new Bangcle();
        this.requestedVin = requestedVin;
        this.http = http;
    }

    static HttpClient newHttpClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)).build();
    }

    void stop() {
        http.shutdownNow();
    }

    synchronized JsonObject read(String serial) throws GeneralSecurityException, IOException, InterruptedException {
        JsonObject fields = new JsonObject();
        BydProtocol.put(fields, "energyType", "0", "tboxVersion", "3");
        if (!serial.isEmpty()) {
            fields.addProperty("requestSerial", serial);
        }
        String endpoint = serial.isEmpty() ? "vehicleRealTimeRequest" : "vehicleRealTimeResult";
        return retry(() -> vehicleRequest("/vehicleInfo/vehicle/" + endpoint, fields, true));
    }

    synchronized JsonObject charging() throws GeneralSecurityException, IOException, InterruptedException {
        // Guests must not declare their role on this endpoint.
        return retry(() -> vehicleRequest("/control/smartCharge/homePage", new JsonObject(), false));
    }

    synchronized JsonObject gps(String serial) throws GeneralSecurityException, IOException, InterruptedException {
        JsonObject fields = new JsonObject();
        if (!serial.isEmpty()) {
            fields.addProperty("requestSerial", serial);
        }
        String endpoint = serial.isEmpty() ? "/control/getGpsInfo" : "/control/getGpsInfoResult";
        return retry(() -> vehicleRequest(endpoint, fields, true));
    }

    /**
     * Sends a remote command when {@code serial} is empty, otherwise polls the result of the command with that serial.
     */
    synchronized JsonObject control(RemoteAction action, String pinHash, int temperature, int minutes, String serial)
            throws GeneralSecurityException, IOException, InterruptedException {
        JsonObject fields = new JsonObject();
        BydProtocol.put(fields, "commandType", action.wireName, "commandPwd", serial.isEmpty() ? pinHash : "");
        if (!serial.isEmpty()) {
            fields.addProperty("requestSerial", serial);
            return retry(() -> vehicleRequest("/control/remoteControlResult", fields, true));
        }
        if (action == RemoteAction.START_CLIMATE) {
            fields.addProperty("controlParamsMap", RemoteAction.climateParams(temperature, minutes).toString());
        }
        triggerSends = 0;
        return retry(() -> {
            verifyPin(pinHash);
            return vehicleRequest(CONTROL_TRIGGER, fields, true);
        });
    }

    private void verifyPin(String pinHash) throws GeneralSecurityException, IOException, InterruptedException {
        if (pinHash.equals(verifiedPin)) {
            return;
        }
        JsonObject verification = new JsonObject();
        BydProtocol.put(verification, "functionType", "remoteControl", "commandPwd", pinHash);
        JsonObject verified = vehicleRequest("/vehicle/vehicleswitch/verifyControlPassword", verification, false);
        if (verified.has("ok") && !"true".equalsIgnoreCase(Telemetry.text(verified, "ok"))) {
            throw new PinRejectedException();
        }
        verifiedPin = pinHash;
    }

    private Session authenticate() throws GeneralSecurityException, IOException, InterruptedException {
        Session active = session;
        if (active == null) {
            JsonObject token = object(object(post(LOGIN, protocol.login(now()), protocol.loginKey())).get("token"));
            active = new Session(required(token, "userId"), BydProtocol.md5(required(token, "signToken")),
                    BydProtocol.md5(required(token, "encryToken")));
            session = active;
        }
        if (vin.isEmpty()) {
            JsonObject query = protocol.tokenRequest(protocol.base(now()), active, null);
            JsonObject selected = selectVehicle(post("/app/account/getAllListByUserId", query, active.contentKey()),
                    requestedVin);
            vin = required(selected, "vin");
            guest = isGuest(selected);
            logger.debug("Selected BYD vehicle from account list: guest={}", guest);
        }
        return active;
    }

    /**
     * Posts a vehicle request. Requests that reach the car carry the account role ({@code userType}). If the cloud
     * refuses the role, the request is repeated once with the other role, as pyBYD does: 1001 means a guest did not
     * declare itself, 8003 means an owner claimed to be a guest.
     */
    private JsonObject vehicleRequest(String endpoint, JsonObject fields, boolean declareRole)
            throws GeneralSecurityException, IOException, InterruptedException {
        Session active = authenticate();
        String timestamp = now();
        try {
            return postVehicle(endpoint, fields, active, timestamp, declareRole ? userType(guest) : null);
        } catch (BydApiException first) {
            if (!declareRole || !wrongRole(first, guest) || failedRoleSwitches.contains(endpoint)
                    || !maySend(endpoint)) {
                throw first;
            }
            failedRoleSwitches.add(endpoint);
            String retryTime = now();
            if (retryTime.equals(timestamp)) {
                // Random and timestamp of a request are single-use.
                retryTime = Long.toString(Long.parseLong(timestamp) + 1);
            }
            try {
                JsonObject response = postVehicle(endpoint, fields, active, retryTime, userType(!guest));
                switchRole(endpoint);
                return response;
            } catch (SessionExpiredException expired) {
                throw expired;
            } catch (BydApiException second) {
                if (wrongRole(second, !guest)) {
                    first.addSuppressed(second);
                    throw first;
                }
                // Any other answer passed the role check, so the other role is correct.
                switchRole(endpoint);
                throw second;
            }
        }
    }

    private static boolean wrongRole(BydApiException e, boolean sentAsGuest) {
        return (sentAsGuest ? "8003" : "1001").equals(e.code);
    }

    private void switchRole(String endpoint) {
        failedRoleSwitches.remove(endpoint);
        guest = !guest;
        logger.debug("Corrected BYD account role for {}: guest={}", endpoint, guest);
    }

    private static String userType(boolean guest) {
        return guest ? "1" : "0";
    }

    private boolean maySend(String endpoint) {
        return !CONTROL_TRIGGER.equals(endpoint) || triggerSends < MAX_TRIGGER_SENDS;
    }

    private JsonObject postVehicle(String endpoint, JsonObject fields, Session active, String timestamp,
            @Nullable String userType) throws GeneralSecurityException, IOException, InterruptedException {
        JsonObject inner = protocol.base(timestamp);
        inner.addProperty("vin", vin);
        fields.entrySet().forEach(entry -> inner.add(entry.getKey(), entry.getValue()));
        if (CONTROL_TRIGGER.equals(endpoint)) {
            triggerSends++;
        }
        JsonElement response = post(endpoint, protocol.tokenRequest(inner, active, userType), active.contentKey());
        return response.isJsonObject() ? response.getAsJsonObject() : new JsonObject();
    }

    static boolean isGuest(JsonObject car) {
        return numberSign(car, "empowerId") != 0 || numberSign(car, "empowerType") < 0;
    }

    private static int numberSign(JsonObject car, String name) {
        JsonElement value = car.get(name);
        if (value != null && value.isJsonPrimitive()) {
            try {
                return value.getAsBigDecimal().signum();
            } catch (NumberFormatException ignored) {
                // Malformed authorization metadata gives no indication of a shared vehicle.
            }
        }
        return 0;
    }

    static JsonObject selectVehicle(JsonElement cars, String requested) throws IOException {
        if (!cars.isJsonArray()) {
            throw new IOException("Unexpected vehicle list");
        }
        int count = cars.getAsJsonArray().size();
        for (JsonElement entry : cars.getAsJsonArray()) {
            if (entry.isJsonObject()) {
                JsonObject car = entry.getAsJsonObject();
                if (required(car, "vin").equalsIgnoreCase(requested) || (requested.isEmpty() && count == 1)) {
                    return car;
                }
            }
        }
        throw new SetupException("Check the vehicle VIN and its assignment to the BYD account.");
    }

    private String now() {
        return Long.toString(System.currentTimeMillis() + clockOffset);
    }

    private static JsonObject object(@Nullable JsonElement value) throws IOException {
        if (value == null || !value.isJsonObject()) {
            throw new IOException("Unexpected BYD response");
        }
        return value.getAsJsonObject();
    }

    private static String required(JsonObject source, String name) throws IOException {
        JsonElement value = source.get(name);
        if (value == null || !value.isJsonPrimitive() || value.getAsString().isBlank()) {
            throw new IOException("Incomplete BYD response");
        }
        return value.getAsString();
    }

    private JsonElement post(String endpoint, JsonObject outer, String key)
            throws IOException, GeneralSecurityException, InterruptedException {
        JsonObject wrapper = new JsonObject();
        wrapper.addProperty("request", codec.encode(outer.toString()));
        HttpRequest request = HttpRequest.newBuilder(URI.create(API + endpoint)).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json; charset=UTF-8").header("Accept-Encoding", "identity")
                .header("User-Agent", "okhttp/4.12.0").POST(HttpRequest.BodyPublishers.ofString(wrapper.toString()))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        long previousOffset = clockOffset;
        response.headers().firstValue("Date").ifPresent(this::adjustClock);
        logger.debug("BYD endpoint {} returned HTTP {}", endpoint, response.statusCode());
        if (response.statusCode() != 200) {
            throw new IOException("BYD returned HTTP " + response.statusCode());
        }
        String decoded = codec.decode(required(object(JsonParser.parseString(response.body())), "response")).strip();
        JsonObject result = object(JsonParser.parseString(decoded.startsWith("F{") ? decoded.substring(1) : decoded));
        String code = required(result, "code");
        String safeCode = code.matches("[0-9]{1,8}") ? code : "unknown";
        logger.debug("BYD endpoint {} returned code {}", endpoint, safeCode);
        if ("0".equals(code)) {
            // Some endpoints, such as the PIN verification, confirm success without a payload.
            JsonElement data = result.get("respondData");
            if (data == null || !data.isJsonPrimitive() || data.getAsString().isBlank()) {
                return new JsonObject();
            }
            String plain = BydProtocol.decrypt(data.getAsString(), key);
            return plain.isBlank() ? new JsonObject() : JsonParser.parseString(plain);
        }
        if (EXPIRED.contains(code)) {
            session = null;
            vin = "";
            guest = false;
            failedRoleSwitches.clear();
            verifiedPin = "";
            if (!LOGIN.equals(endpoint)) {
                throw new SessionExpiredException(safeCode, endpoint);
            }
        }
        // A trigger is never repeated after a clock error, all other requests are repeated once.
        if ("1003".equals(code) && Math.abs(clockOffset - previousOffset) > 30_000
                && !CONTROL_TRIGGER.equals(endpoint)) {
            throw new ClockAdjustedException();
        }
        throw new BydApiException(safeCode);
    }

    private void adjustClock(String date) {
        try {
            long difference = ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
                    - System.currentTimeMillis();
            clockOffset = Math.abs(difference) > 30_000 ? difference : 0;
        } catch (DateTimeParseException ignored) {
            logger.debug("BYD returned an invalid HTTP Date header");
        }
    }

    @FunctionalInterface
    private interface Request {
        JsonObject execute() throws IOException, GeneralSecurityException, InterruptedException;
    }

    /**
     * Runs a request and repeats it once after the session expired or the clock offset was corrected.
     */
    private JsonObject retry(Request request) throws IOException, GeneralSecurityException, InterruptedException {
        try {
            return request.execute();
        } catch (SessionExpiredException e) {
            if (!maySend(e.endpoint)) {
                throw e;
            }
            logger.debug("Retrying BYD request after code {}", e.code);
            return request.execute();
        } catch (ClockAdjustedException e) {
            logger.debug("Retrying BYD request with corrected clock");
            return request.execute();
        }
    }

    /**
     * The cloud answered with an error code, so the request was not executed.
     */
    static class BydApiException extends IOException {
        private static final long serialVersionUID = 1L;
        final String code;

        BydApiException(String code) {
            super("BYD rejected the request (code " + code + ")." + ("1003".equals(code) ? " Check system time." : ""));
            this.code = code;
        }
    }

    private static final class SessionExpiredException extends BydApiException {
        private static final long serialVersionUID = 1L;
        final String endpoint;

        SessionExpiredException(String code, String endpoint) {
            super(code);
            this.endpoint = endpoint;
        }
    }

    private static final class ClockAdjustedException extends BydApiException {
        private static final long serialVersionUID = 1L;

        ClockAdjustedException() {
            super("1003");
        }
    }

    static final class PinRejectedException extends IOException {
        private static final long serialVersionUID = 1L;
    }

    static final class SetupException extends IOException {
        private static final long serialVersionUID = 1L;

        SetupException(String message) {
            super(message);
        }
    }
}
