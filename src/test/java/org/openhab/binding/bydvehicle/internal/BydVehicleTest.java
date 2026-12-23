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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.openhab.core.types.UnDefType;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Interoperability tests use synthetic ciphertext generated with pyBYD 0.0.90. Tests that encode or decode need the
 * protocol table, which is not part of this repository: place {@code bangcle_tables.bin} from pyBYD 0.0.90 in the
 * project folder or pass its path as system property {@code bydvehicle.tables}. Without it, these tests are skipped.
 *
 * @author Andreas Rothstein - Initial contribution
 */
@NonNullByDefault
class BydVehicleTest {
    private static Bangcle codec() throws IOException {
        Path tables = Path.of(System.getProperty("bydvehicle.tables", Bangcle.TABLE_FILE));
        assumeTrue(Files.isRegularFile(tables), "BYD protocol table not available");
        return new Bangcle(tables);
    }

    @Test
    void reportsMissingOrInvalidTables() throws Exception {
        assertThrows(NoSuchFileException.class, () -> new Bangcle(Path.of("missing-" + Bangcle.TABLE_FILE)));
        Path invalid = Files.createTempFile("bydvehicle", ".bin");
        try {
            Files.write(invalid, new byte[100]);
            assertThrows(IOException.class, () -> new Bangcle(invalid));
        } finally {
            Files.delete(invalid);
        }
    }

    @Test
    void matchesIndependentEncryptionVectors() throws Exception {
        Bangcle codec = codec();
        String text = "{\"name\":\"Grüße\",\"test\":123}";
        String expected = "FBUIB7yehh/MZQaRxkJBYVuN0RJms6YbzNj8Yix4OFSc=";
        assertEquals(expected, codec.encode(text));
        assertEquals(text, codec.decode(expected));
        assertEquals("FlpybH7xiohrkjagBOJY5Mg==", codec.encode(""));
        assertThrows(IOException.class, () -> codec.decode("F"));
    }

    @Test
    void requiresUnambiguousAccountVehicle() throws Exception {
        var vehicles = JsonParser.parseString("[{\"vin\":\"aaa\"},{\"vin\":\"bbb\"}]");
        assertThrows(BydClient.SetupException.class, () -> BydClient.selectVehicle(vehicles, ""));
        assertThrows(BydClient.SetupException.class, () -> BydClient.selectVehicle(vehicles, "ccc"));
        assertEquals("bbb", BydClient.selectVehicle(vehicles, "BBB").get("vin").getAsString());
    }

    @Test
    void sleepingVehicleAndMissingFields() {
        var sample = JsonParser.parseString("{\"onlineState\":1,\"time\":0,\"elecPercent\":0}").getAsJsonObject();
        assertFalse(Telemetry.ready(sample));
        sample.addProperty("time", 1795400000);
        assertTrue(Telemetry.ready(sample));
        sample.addProperty("elecPercent", 101);
        sample.addProperty("enduranceMileage", "--");
        // Invalid or missing values are left out so that the channels keep their last known state.
        assertFalse(Telemetry.states(sample).containsKey("battery"));
        assertFalse(Telemetry.states(sample).containsKey("range"));
        assertFalse(Telemetry.states(sample).containsKey("chargingStatus"));
        sample.addProperty("elecPercent", 0);
        sample.addProperty("enduranceMileage", 0);
        assertFalse(Telemetry.states(sample).containsKey("battery"));
        assertFalse(Telemetry.states(sample).containsKey("range"));
        sample.addProperty("onlineState", 0);
        assertFalse(Telemetry.ready(sample));
    }

    @Test
    void mapsMeasuredContactsAndPressureWithoutAssumingMissingValues() {
        JsonObject data = JsonParser.parseString("""
                {"leftFrontDoor":0,"rightFrontDoor":1,"leftFrontWindow":2,"rightFrontWindow":1,
                 "leftRearDoorLock":2,"rightRearDoorLock":0,"backCover":1,"leftFrontTirepressure":2.5,"tirePressUnit":1}
                """).getAsJsonObject();
        var states = Telemetry.states(data);
        assertEquals("OPEN", String.valueOf(states.get("trunk")));
        assertEquals("CLOSED", String.valueOf(states.get("leftFrontDoor")));
        assertEquals("OPEN", String.valueOf(states.get("rightFrontDoor")));
        assertEquals("OPEN", String.valueOf(states.get("leftFrontWindow")));
        assertEquals("CLOSED", String.valueOf(states.get("rightFrontWindow")));
        assertEquals("ON", String.valueOf(states.get("leftRearLock")));
        assertFalse(states.containsKey("rightRearLock"));
        assertEquals("2.5 bar", String.valueOf(states.get("leftFrontPressure")));
        assertFalse(states.containsKey("rightFrontPressure"));
        data.remove("tirePressUnit");
        assertFalse(Telemetry.states(data).containsKey("leftFrontPressure"));
    }

    @Test
    void readsChargingWindowAndGpsFix() {
        JsonObject data = JsonParser.parseString("""
                {"connectState":1,"fullHour":1,"fullMinute":17,
                "smartChargeDto":{"status":"1","startChargeTime":"21:00","endChargeTime":"full","chargeWay":"e"}}
                """).getAsJsonObject();
        var states = Telemetry.charging(data);
        assertEquals("77 min", String.valueOf(states.get("timeToFull")));
        assertEquals("ON", String.valueOf(states.get("cableConnected")));
        assertEquals("full", String.valueOf(states.get("scheduleEnd")));
        assertEquals(UnDefType.UNDEF, Telemetry.location(data));
        assertEquals(UnDefType.UNDEF, Telemetry.charging(new JsonObject()).get("scheduleEnabled"));
        assertNotEquals(UnDefType.UNDEF, Telemetry
                .location(JsonParser.parseString("{\"data\":{\"latitude\":-1,\"longitude\":2}}").getAsJsonObject()));
    }

    @Test
    void mapsClimateParametersAndTerminalStates() {
        JsonObject settings = RemoteAction.climateParams(21, 20);
        assertEquals(7, settings.get("mainSettingTemp").getAsInt());
        assertEquals(3, settings.get("timeSpan").getAsInt());
        assertTrue(settings.get("airSet").isJsonNull());
        assertEquals("PENDING", RemoteAction.outcome(new JsonObject()));
        for (int value : new int[] { 1, 2, 3, 4 }) {
            JsonObject ack = new JsonObject();
            ack.addProperty("res", value);
            assertEquals(List.of("PENDING", "CONFIRMED", "REJECTED", "CONFIRMED").get(value - 1),
                    RemoteAction.outcome(ack));
        }
        assertEquals("REJECTED", RemoteAction.outcome(JsonParser.parseString("{\"res\":5}").getAsJsonObject()));
        assertEquals("CONFIRMED", RemoteAction
                .outcome(JsonParser.parseString("{\"success\":\"false\",\"controlState\":\"1\"}").getAsJsonObject()));
        assertEquals("REJECTED",
                RemoteAction.outcome(JsonParser.parseString("{\"controlState\":2,\"res\":2}").getAsJsonObject()));
        assertEquals("PENDING",
                RemoteAction.outcome(JsonParser.parseString("{\"controlState\":0,\"res\":1}").getAsJsonObject()));
    }

    @Test
    void verifiesPinThenTriggersOnceAndPolls() throws Exception {
        List<String> session = fixtures("pybyd-responses.txt");
        List<String> control = fixtures("control-responses.txt");
        List<String> paths = new ArrayList<>();
        BydClient client = scriptedClient(
                List.of(session.get(0), session.get(1), control.get(0), control.get(2), control.get(3), control.get(4)),
                paths);
        String hash = BydProtocol.md5("123456");
        JsonObject pending = client.control(RemoteAction.START_CLIMATE, hash, 21, 15, "");
        assertEquals("PENDING", RemoteAction.outcome(pending));
        JsonObject result = client.control(RemoteAction.START_CLIMATE, hash, 21, 15,
                pending.get("requestSerial").getAsString());
        assertEquals("CONFIRMED", RemoteAction.outcome(result));
        assertEquals("REJECTED", RemoteAction.outcome(client.control(RemoteAction.STOP_CLIMATE, hash, 21, 15, "")));
        assertEquals(List.of("/app/account/login", "/app/account/getAllListByUserId",
                "/vehicle/vehicleswitch/verifyControlPassword", "/control/remoteControl",
                "/control/remoteControlResult", "/control/remoteControl"), paths);
    }

    @Test
    void pinVerificationWithoutPayloadSendsTrigger() throws Exception {
        List<String> session = fixtures("pybyd-responses.txt");
        List<String> control = fixtures("control-responses.txt");
        List<String> paths = new ArrayList<>();
        BydClient client = scriptedClient(List.of(session.get(0), session.get(1), error("0"), control.get(0)), paths);
        JsonObject pending = client.control(RemoteAction.FLASH_LIGHTS, BydProtocol.md5("123456"), 21, 15, "");
        assertEquals("PENDING", RemoteAction.outcome(pending));
        assertEquals(List.of("/app/account/login", "/app/account/getAllListByUserId",
                "/vehicle/vehicleswitch/verifyControlPassword", "/control/remoteControl"), paths);
    }

    @Test
    void rejectedPinStopsBeforeTrigger() throws Exception {
        List<String> session = fixtures("pybyd-responses.txt");
        List<String> paths = new ArrayList<>();
        BydClient client = scriptedClient(
                List.of(session.get(0), session.get(1), fixtures("control-responses.txt").get(1)), paths);
        assertThrows(IOException.class,
                () -> client.control(RemoteAction.UNLOCK, BydProtocol.md5("123456"), 21, 15, ""));
        assertFalse(paths.contains("/control/remoteControl"));
    }

    private List<String> fixtures(String name) throws IOException {
        try (var reader = new BufferedReader(
                new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream("/" + name)), UTF_8))) {
            return reader.lines().toList();
        }
    }

    private BydClient scriptedClient(List<String> vectors, List<String> endpoints) throws Exception {
        return scriptedClient(vectors, endpoints, Map.of());
    }

    private BydClient scriptedClient(List<String> vectors, List<String> endpoints, Map<Integer, String> dates)
            throws Exception {
        return scriptedClient(vectors, endpoints, dates, new ArrayList<>());
    }

    private BydClient scriptedClient(List<String> vectors, List<String> endpoints, Map<Integer, String> dates,
            List<JsonObject> requests) throws Exception {
        AtomicInteger sequence = new AtomicInteger();
        HttpClient http = new ScriptedHttpClient(request -> {
            endpoints.add(request.uri().getPath());
            requests.add(decodeRequest(request));
            assertEquals("dilinkappoversea-eu.byd.auto", request.uri().getHost());
            if (sequence.get() == vectors.size()) {
                throw new HttpTimeoutException("Scripted timeout");
            }
            String date = dates.get(sequence.get());
            JsonObject body = new JsonObject();
            body.addProperty("response", vectors.get(sequence.getAndIncrement()));
            return new ScriptedResponse(request, date == null ? Map.of() : Map.of("Date", List.of(date)),
                    body.toString());
        });
        return new BydClient("owner@example.invalid", "test password", "", codec(), http);
    }

    private JsonObject decodeRequest(HttpRequest request) throws Exception {
        var body = HttpResponse.BodySubscribers.ofString(UTF_8);
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override
            public void onSubscribe(Flow.@Nullable Subscription subscription) {
                body.onSubscribe(subscription);
            }

            @Override
            public void onNext(ByteBuffer buffer) {
                body.onNext(List.of(buffer));
            }

            @Override
            public void onError(@Nullable Throwable throwable) {
                body.onError(throwable);
            }

            @Override
            public void onComplete() {
                body.onComplete();
            }
        });
        String wrapper = body.getBody().toCompletableFuture().get();
        String encoded = JsonParser.parseString(wrapper).getAsJsonObject().get("request").getAsString();
        return JsonParser.parseString(codec().decode(encoded)).getAsJsonObject();
    }

    private String fixtureKey(String login) throws Exception {
        var protocol = new BydProtocol("owner@example.invalid", "test password");
        String decoded = codec().decode(login).strip();
        JsonObject outer = JsonParser.parseString(decoded.startsWith("F{") ? decoded.substring(1) : decoded)
                .getAsJsonObject();
        JsonObject token = JsonParser
                .parseString(BydProtocol.decrypt(outer.get("respondData").getAsString(), protocol.loginKey()))
                .getAsJsonObject().getAsJsonObject("token");
        return BydProtocol.md5(token.get("encryToken").getAsString());
    }

    private String guestList(String key) throws Exception {
        Cipher aes = Cipher.getInstance("AES/CBC/PKCS5Padding");
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(HexFormat.of().parseHex(key), "AES"),
                new IvParameterSpec(new byte[16]));
        byte[] list = "[{\"vin\":\"guest-car\",\"empowerId\":\"42\"}]".getBytes(UTF_8);
        JsonObject result = new JsonObject();
        BydProtocol.put(result, "code", "0", "respondData", HexFormat.of().formatHex(aes.doFinal(list)));
        return codec().encode(result.toString());
    }

    private List<String> roles(List<JsonObject> requests) {
        return requests.stream().map(request -> request.has("userType") ? request.get("userType").getAsString() : "-")
                .toList();
    }

    @Test
    void signsVehicleRequestsWithListedRoleAndOmitsItOnAccountPinAndCharging() throws Exception {
        var v = fixtures("pybyd-responses.txt");
        var c = fixtures("control-responses.txt");
        for (boolean shared : List.of(false, true)) {
            List<JsonObject> requests = new ArrayList<>();
            String list = shared ? guestList(fixtureKey(v.get(0))) : v.get(1);
            var client = scriptedClient(List.of(v.get(0), list, v.get(2), v.get(3), v.get(3), v.get(3), v.get(3),
                    c.get(0), c.get(2), c.get(3)), new ArrayList<>(), Map.of(), requests);
            client.read("");
            client.read("serial");
            client.gps("");
            client.gps("serial");
            client.charging();
            client.control(RemoteAction.FLASH_LIGHTS, "hash", 21, 15, "");
            client.control(RemoteAction.FLASH_LIGHTS, "hash", 21, 15, "serial");
            String role = shared ? "1" : "0";
            assertEquals(List.of("-", "-", role, role, role, role, "-", "-", role, role), roles(requests));
        }
    }

    @Test
    void detectsNegativeEmpowerTypeWhenIdIsZero() {
        assertTrue(BydClient
                .isGuest(JsonParser.parseString("{\"empowerId\":\"0\",\"empowerType\":-1}").getAsJsonObject()));
        assertFalse(BydClient.isGuest(JsonParser.parseString("{\"empowerId\":0,\"empowerType\":1}").getAsJsonObject()));
    }

    @Test
    void correctsRoleInBothDirectionsAndRebuildsRequest() throws Exception {
        var v = fixtures("pybyd-responses.txt");
        String key = fixtureKey(v.get(0));
        for (boolean shared : List.of(false, true)) {
            List<JsonObject> requests = new ArrayList<>();
            var client = scriptedClient(List.of(v.get(0), shared ? guestList(key) : v.get(1),
                    error(shared ? "8003" : "1001"), v.get(2), v.get(3)), new ArrayList<>(), Map.of(), requests);
            client.read("");
            client.gps("");
            String corrected = shared ? "0" : "1";
            assertEquals(List.of("-", "-", shared ? "1" : "0", corrected, corrected), roles(requests));
            JsonObject first = requests.get(2);
            JsonObject second = requests.get(3);
            assertNotEquals(first.get("reqTimestamp"), second.get("reqTimestamp"));
            JsonObject a = JsonParser.parseString(BydProtocol.decrypt(first.get("encryData").getAsString(), key))
                    .getAsJsonObject();
            JsonObject b = JsonParser.parseString(BydProtocol.decrypt(second.get("encryData").getAsString(), key))
                    .getAsJsonObject();
            assertNotEquals(a.remove("random"), b.remove("random"));
            assertNotEquals(a.remove("timeStamp"), b.remove("timeStamp"));
            assertEquals(a, b);
        }
    }

    @Test
    void failedRoleSwitchPreservesFirstErrorAndIsScopedToEndpointAndSession() throws Exception {
        var v = fixtures("pybyd-responses.txt");
        List<JsonObject> requests = new ArrayList<>();
        var client = scriptedClient(
                List.of(v.get(0), v.get(1), error("1001"), error("8003"), error("1001"), error("1001"), v.get(3),
                        error("1011"), v.get(0), v.get(1), error("1001"), v.get(3)),
                new ArrayList<>(), Map.of(), requests);
        for (int i = 0; i < 2; i++) {
            var first = assertThrows(BydClient.BydApiException.class, () -> client.read(""));
            assertEquals("1001", first.code);
        }
        client.gps("");
        client.read("");
        assertEquals(List.of("-", "-", "0", "1", "0", "0", "1", "1", "-", "-", "0", "1"), roles(requests));
    }

    @Test
    void busyAfterRoleSwitchReportsBusyAndKeepsGuestRole() throws Exception {
        var v = fixtures("pybyd-responses.txt");
        var c = fixtures("control-responses.txt");
        List<JsonObject> requests = new ArrayList<>();
        var client = scriptedClient(List.of(v.get(0), v.get(1), c.get(0), error("1001"), error("6024"), v.get(3)),
                new ArrayList<>(), Map.of(), requests);
        var failure = assertThrows(BydClient.BydApiException.class,
                () -> client.control(RemoteAction.FLASH_LIGHTS, "hash", 21, 15, ""));
        assertEquals("6024", failure.code);
        client.read("");
        assertEquals(List.of("-", "-", "-", "0", "1", "1"), roles(requests));
    }

    @Test
    void onlyRoleSpecificRejectionBlocksFurtherSwitches() throws Exception {
        var v = fixtures("pybyd-responses.txt");
        for (boolean guest : List.of(false, true)) {
            for (boolean bothRejected : List.of(false, true)) {
                String list = guest ? guestList(fixtureKey(v.get(0))) : v.get(1);
                String first = guest ? "8003" : "1001";
                String opposite = guest ? "1001" : "8003";
                List<JsonObject> requests = new ArrayList<>();
                var client = scriptedClient(List.of(v.get(0), list, error(first),
                        error(bothRejected ? opposite : first), error(first), v.get(3)), new ArrayList<>(), Map.of(),
                        requests);
                var failure = assertThrows(BydClient.BydApiException.class, () -> client.read(""));
                assertEquals(first, failure.code);
                assertEquals(bothRejected ? 1 : 0, failure.getSuppressed().length);
                assertThrows(BydClient.BydApiException.class, () -> client.read(""));
                String initial = guest ? "1" : "0";
                String switched = guest ? "0" : "1";
                assertEquals(List.of("-", "-", initial, switched, bothRejected ? initial : switched), roles(requests));
            }
        }
    }

    @Test
    void expiredRoleProbeRelogsForTelemetryAndNeverSendsThirdTrigger() throws Exception {
        var v = fixtures("pybyd-responses.txt");
        var c = fixtures("control-responses.txt");
        for (boolean trigger : List.of(false, true)) {
            List<String> paths = new ArrayList<>();
            List<JsonObject> requests = new ArrayList<>();
            List<String> script = new ArrayList<>(List.of(v.get(0), v.get(1)));
            if (trigger) {
                script.add(c.get(0));
            }
            script.addAll(List.of(error("1001"), error("1011"), v.get(0), v.get(1), v.get(3)));
            var client = scriptedClient(script, paths, Map.of(), requests);
            if (trigger) {
                assertEquals("1011", assertThrows(BydClient.BydApiException.class,
                        () -> client.control(RemoteAction.FLASH_LIGHTS, "hash", 21, 15, "")).code);
                assertEquals(2, Collections.frequency(paths, "/control/remoteControl"));
            }
            assertTrue(Telemetry.ready(client.read("")));
            assertEquals(2, Collections.frequency(paths, "/app/account/login"));
            assertEquals(trigger ? List.of("-", "-", "-", "0", "1", "-", "-", "0")
                    : List.of("-", "-", "0", "1", "-", "-", "0"), roles(requests));
        }
    }

    @Test
    void expiredTriggerAndRoleRejectionDoNotCauseThreeSends() throws Exception {
        var v = fixtures("pybyd-responses.txt");
        var c = fixtures("control-responses.txt");
        List<String> paths = new ArrayList<>();
        var client = scriptedClient(
                List.of(v.get(0), v.get(1), c.get(0), error("1011"), v.get(0), v.get(1), c.get(0), error("1001")),
                paths);
        assertEquals("1001", assertThrows(BydClient.BydApiException.class,
                () -> client.control(RemoteAction.FLASH_LIGHTS, "hash", 21, 15, "")).code);
        assertEquals(2, Collections.frequency(paths, "/control/remoteControl"));
    }

    @Test
    void roleRejectedTriggerIsRetriedOnceAndLostFallbackIsUnconfirmed() throws Exception {
        var v = fixtures("pybyd-responses.txt");
        var c = fixtures("control-responses.txt");
        List<JsonObject> requests = new ArrayList<>();
        List<String> paths = new ArrayList<>();
        var client = scriptedClient(List.of(v.get(0), v.get(1), c.get(0), error("1001")), paths, Map.of(), requests);
        // A lost response is not a cloud rejection, so the handler reports the command as unconfirmed.
        var lost = assertThrows(IOException.class,
                () -> client.control(RemoteAction.FLASH_LIGHTS, "hash", 21, 15, ""));
        assertFalse(lost instanceof BydClient.BydApiException);
        assertEquals(2, Collections.frequency(paths, "/control/remoteControl"));
        assertEquals(List.of("-", "-", "-", "0", "1"), roles(requests));
    }

    @Test
    void loginVehicleSelectionPollingAndExpiredSessionRecovery() throws Exception {
        List<String> v = fixtures("pybyd-responses.txt");
        List<String> endpoints = new ArrayList<>();
        BydClient client = scriptedClient(
                List.of(v.get(0), v.get(1), v.get(2), v.get(3), v.get(4), v.get(0), v.get(1), v.get(3)), endpoints);
        String serial = client.read("").get("requestSerial").getAsString();
        var states = Telemetry.states(client.read(serial));
        // The fixture reports elecPercent 0, the placeholder of a sleeping car.
        assertFalse(states.containsKey("battery"));
        assertEquals("SCHEDULED", Objects.requireNonNull(states.get("chargingStatus")).toString());
        assertTrue(Telemetry.ready(client.read("")));
        String login = "/app/account/login";
        String list = "/app/account/getAllListByUserId";
        String trigger = "/vehicleInfo/vehicle/vehicleRealTimeRequest";
        assertEquals(List.of(login, list, trigger, "/vehicleInfo/vehicle/vehicleRealTimeResult", trigger, login, list,
                trigger), endpoints);
    }

    private String error(String code) throws IOException {
        JsonObject result = new JsonObject();
        result.addProperty("code", code);
        return codec().encode(result.toString());
    }

    @Test
    void retriesRejectedTriggerAndNeverRetriggersWhilePolling() throws Exception {
        var v = fixtures("pybyd-responses.txt");
        var c = fixtures("control-responses.txt");
        List<String> paths = new ArrayList<>();
        var client = scriptedClient(List.of(v.get(0), v.get(1), c.get(0), error("1011"), v.get(0), v.get(1), c.get(0),
                c.get(2), error("3003"), v.get(0), v.get(1), c.get(3)), paths);
        String key = BydProtocol.md5("123456");
        String serial = client.control(RemoteAction.LOCK, key, 21, 15, "").get("requestSerial").getAsString();
        assertEquals("CONFIRMED", RemoteAction.outcome(client.control(RemoteAction.LOCK, key, 21, 15, serial)));
        assertEquals(List.of("/app/account/login", "/app/account/getAllListByUserId",
                "/vehicle/vehicleswitch/verifyControlPassword", "/control/remoteControl", "/app/account/login",
                "/app/account/getAllListByUserId", "/vehicle/vehicleswitch/verifyControlPassword",
                "/control/remoteControl", "/control/remoteControlResult", "/app/account/login",
                "/app/account/getAllListByUserId", "/control/remoteControlResult"), paths);
    }

    @Test
    void retriesExtrasOnceAndPropagatesSecondRejection() throws Exception {
        var v = fixtures("pybyd-responses.txt");
        for (boolean gps : List.of(true, false)) {
            List<String> paths = new ArrayList<>();
            var client = scriptedClient(List.of(v.get(0), v.get(1), error("1030"), v.get(0), v.get(1), error("3001")),
                    paths);
            var failure = assertThrows(BydClient.BydApiException.class, () -> {
                if (gps)
                    client.gps("serial");
                else
                    client.charging();
            });
            assertEquals("3001", failure.code);
            assertEquals(2,
                    Collections.frequency(paths, gps ? "/control/getGpsInfoResult" : "/control/smartCharge/homePage"));
        }
    }

    @Test
    void loginFailureAndBusyTriggerAreNeverRetried() throws Exception {
        var v = fixtures("pybyd-responses.txt");
        var c = fixtures("control-responses.txt");
        List<String> paths = new ArrayList<>();
        var login = scriptedClient(List.of(error("1002")), paths);
        assertEquals("1002", assertThrows(BydClient.BydApiException.class, () -> login.read("")).code);
        assertEquals(List.of("/app/account/login"), paths);
        paths.clear();
        var busy = scriptedClient(List.of(v.get(0), v.get(1), c.get(0), error("6024")), paths);
        assertEquals("6024", assertThrows(BydClient.BydApiException.class,
                () -> busy.control(RemoteAction.LOCK, "hash", 21, 15, "")).code);
        assertEquals(1, Collections.frequency(paths, "/control/remoteControl"));
    }

    @Test
    void retriesClockErrorOnlyWithServerTime() throws Exception {
        var v = fixtures("pybyd-responses.txt");
        List<String> paths = new ArrayList<>();
        String date = ZonedDateTime.now(ZoneOffset.UTC).plusMinutes(10).format(DateTimeFormatter.RFC_1123_DATE_TIME);
        var client = scriptedClient(List.of(v.get(0), v.get(1), error("1003"), v.get(3)), paths, Map.of(2, date));
        assertTrue(Telemetry.ready(client.read("")));
        assertEquals(1, Collections.frequency(paths, "/app/account/login"));
        paths.clear();
        var missing = scriptedClient(List.of(v.get(0), v.get(1), error("1003")), paths);
        assertTrue(Objects
                .requireNonNull(assertThrows(BydClient.BydApiException.class, () -> missing.read("")).getMessage())
                .contains("system time"));
    }

    @Test
    void doesNotReplayTriggerOnClockErrorOrLostResponse() throws Exception {
        var v = fixtures("pybyd-responses.txt");
        var c = fixtures("control-responses.txt");
        String date = ZonedDateTime.now(ZoneOffset.UTC).plusMinutes(10).format(DateTimeFormatter.RFC_1123_DATE_TIME);
        List<String> paths = new ArrayList<>();
        var client = scriptedClient(List.of(v.get(0), v.get(1), c.get(0), error("1003")), paths, Map.of(3, date));
        assertEquals("1003", assertThrows(BydClient.BydApiException.class,
                () -> client.control(RemoteAction.LOCK, "hash", 21, 15, "")).code);
        assertEquals(1, Collections.frequency(paths, "/control/remoteControl"));
        paths.clear();
        var lost = scriptedClient(List.of(v.get(0), v.get(1), c.get(0)), paths);
        assertThrows(HttpTimeoutException.class,
                () -> lost.control(RemoteAction.LOCK, "hash", 21, 15, ""));
        assertEquals(1, Collections.frequency(paths, "/control/remoteControl"));
    }

    @Test
    void retriesLoginOnceAfterClockCorrection() throws Exception {
        var v = fixtures("pybyd-responses.txt");
        String login = "/app/account/login";
        var now = ZonedDateTime.now(ZoneOffset.UTC);
        String ahead = now.plusMinutes(10).format(DateTimeFormatter.RFC_1123_DATE_TIME);
        String behind = now.minusMinutes(10).format(DateTimeFormatter.RFC_1123_DATE_TIME);
        List<String> paths = new ArrayList<>();
        var client = scriptedClient(List.of(error("1003"), v.get(0), v.get(1), v.get(3)), paths, Map.of(0, ahead));
        assertTrue(Telemetry.ready(client.read("")));
        assertEquals(
                List.of(login, login, "/app/account/getAllListByUserId", "/vehicleInfo/vehicle/vehicleRealTimeRequest"),
                paths);
        paths.clear();
        var repeated = scriptedClient(List.of(error("1003"), error("1003")), paths, Map.of(0, ahead, 1, behind));
        assertEquals("1003", assertThrows(BydClient.BydApiException.class, () -> repeated.read("")).code);
        assertEquals(List.of(login, login), paths);
        paths.clear();
        var small = scriptedClient(List.of(error("1003")), paths,
                Map.of(0, now.plusSeconds(15).format(DateTimeFormatter.RFC_1123_DATE_TIME)));
        assertEquals("1003", assertThrows(BydClient.BydApiException.class, () -> small.read("")).code);
        assertEquals(List.of(login), paths);
    }

    @Test
    void serviceTimeUsesLocalClockWithCorrectedRequestTimestamp() throws Exception {
        BydProtocol protocol = new BydProtocol("owner@example.invalid", "test password");
        long before = System.currentTimeMillis();
        String corrected = Long.toString(before + 600_000);
        JsonObject request = protocol.login(corrected);
        long serviceTime = request.get("serviceTime").getAsLong();
        assertEquals(corrected, request.get("reqTimestamp").getAsString());
        assertTrue(serviceTime >= before && serviceTime <= System.currentTimeMillis());
    }

    @Test
    void loginOmitsAppName() throws Exception {
        // BYD answers code 1033 to a login that carries appName (since app 3.7.6, pyBYD #125)
        JsonObject request = new BydProtocol("owner@example.invalid", "test password")
                .login(Long.toString(System.currentTimeMillis()));
        assertFalse(request.has("appName"));
        assertEquals("pwdLogin", request.get("functionType").getAsString());
    }

    @FunctionalInterface
    private interface Exchange {
        HttpResponse<String> answer(HttpRequest request) throws Exception;
    }

    /**
     * Answers requests synchronously from a script.
     */
    private static class ScriptedHttpClient extends HttpClient {
        private final Exchange exchange;

        ScriptedHttpClient(Exchange exchange) {
            this.exchange = exchange;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> HttpResponse<T> send(@Nullable HttpRequest request,
                HttpResponse.@Nullable BodyHandler<T> handler) throws IOException {
            try {
                return (HttpResponse<T>) exchange.answer(Objects.requireNonNull(request));
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e);
            }
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(@Nullable HttpRequest request,
                HttpResponse.@Nullable BodyHandler<T> handler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(@Nullable HttpRequest request,
                HttpResponse.@Nullable BodyHandler<T> handler,
                HttpResponse.@Nullable PushPromiseHandler<T> pushPromiseHandler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<java.time.Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SSLParameters sslParameters() {
            return new SSLParameters();
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }
    }

    private record ScriptedResponse(HttpRequest request, Map<String, List<String>> headerMap,
            String body) implements HttpResponse<String> {
        @Override
        public int statusCode() {
            return 200;
        }

        @Override
        public Optional<HttpResponse<String>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(headerMap, (name, value) -> true);
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return request.uri();
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
