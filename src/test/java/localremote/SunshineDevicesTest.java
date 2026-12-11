package localremote;

import javax.crypto.AEADBadTagException;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class SunshineDevicesTest {
    private static final String PAIRING_ID = "0123456789abcdef0123456789abcdef";
    private static final String DEVICE_ID = "284bbde4-39b1-4dc4-aeaf-aa6c45d3fea2";
    private static int checks;

    public static void main(String[] args) throws Exception {
        var root = SunshineTestFixture.temporary();
        var build = SunshineTestFixture.build(Files.createDirectory(root.resolve("build")));
        var instance = SunshineTestFixture.stage(build, root.resolve("instance"), build.manifestSha256(), "127.0.0.1", 47989);
        var fake = new Fake();
        var admin = new SunshineAdminClient(SunshineTestFixture.IDENTITY_STORE, fake);
        var before = admin.devices(instance);
        check(before.pending().get(0).id().equals(PAIRING_ID) && before.clients().isEmpty(), "pending and paired lists stay distinct");
        fake.calls.clear();
        reject(() -> admin.approvePairing(instance, PAIRING_ID, "xx90".toCharArray(), "Windows"), "invalid PIN rejected before any request");
        check(fake.calls.isEmpty(), "invalid approval sends no request");
        fake.ackOnly = true;
        reject(() -> admin.approvePairing(instance, PAIRING_ID, "0123".toCharArray(), "Windows"), "positive reply alone does not establish pairing");
        fake.ackOnly = false;
        var client = admin.approvePairing(instance, PAIRING_ID, "0123".toCharArray(), "Windows");
        check(client.enabled() && client.id().equals(DEVICE_ID), "new certificate is confirmed from the device list");
        check(fake.pinTimeout > 10000, "approve waits for the upstream handshake");
        fake.calls.clear();
        admin.revoke(instance, DEVICE_ID);
        check(!fake.enabled && !fake.paired, "device disabled and certificate removed");
        check(fake.calls.indexOf("POST /api/clients/update") < fake.calls.indexOf("POST /api/clients/unpair"),
                "terminate access before removing the certificate");
        check(fake.calls.get(fake.calls.size() - 1).equals("GET /api/clients/list"), "revoke proves absence from the device list");
        admin.declinePairing(instance, PAIRING_ID);
        check(fake.calls.contains("DELETE /api/pin"), "decline targets only the selected pending handshake");
        reject(() -> admin.revoke(instance, "anything/else"), "invalid client identifier rejected");
        fake.capture = "{\"status\":true,\"session\":11,\"captureEpoch\":2}";
        check(admin.physicalCapture(instance).equals(new SunshineAdminClient.PhysicalCapture(11, 2)),
                "capture lease preserves the live session and source generation");
        fake.capture = "{\"status\":true,\"session\":0,\"captureEpoch\":0}";
        check(admin.physicalCapture(instance) == null, "idle capture status yields no lease");
        fake.capture = "{\"status\":true,\"session\":11,\"captureEpoch\":0}";
        reject(() -> admin.physicalCapture(instance), "a session without a capture epoch yields no lease");
        var scope=new SunshineAdminClient.PhysicalCapture(11,2);
        long grant=admin.privacyAuthorization(instance,scope,0);
        check(grant==41&&admin.privacyAuthorization(instance,scope,grant)==0,"grant and revoke preserve the issued identifier");
        fake.capture="{\"status\":true,\"session\":11,\"captureEpoch\":2,\"privacyGrant\":41,\"privacyRequest\":1,\"privacyEnabled\":true}";
        check(admin.captureState(instance).equals(new SunshineAdminClient.PrivacyState(scope,41,1,true)),"a live intent is bound to its grant and source");
        fake.capture="{\"status\":true,\"session\":11,\"captureEpoch\":2,\"privacyGrant\":0,\"privacyRequest\":1,\"privacyEnabled\":true}";
        reject(()->admin.captureState(instance),"an intent without a local grant is rejected");
        retryTlsRead(instance, admin, fake, scope);
        System.out.println("PASS " + checks + " Sunshine device management checks");
    }

    private static void retryTlsRead(SunshineManagedProfile.Instance instance, SunshineAdminClient admin, Fake fake,
                                     SunshineAdminClient.PhysicalCapture scope) throws IOException {
        String captureRoute = "GET /api/jrc/physical-capture";
        String csrfRoute = "GET /api/csrf-token";
        String privacyRoute = "POST /api/jrc/privacy-authorization";
        fake.capture = "{\"status\":true,\"session\":11,\"captureEpoch\":2}";
        fake.fail(captureRoute, 1, new SSLException(new AEADBadTagException("Tag mismatch")));
        check(scope.equals(admin.physicalCapture(instance)), "one TLS record failure can reacquire the live capture");
        check(fake.calls.equals(List.of(captureRoute, captureRoute)), "one read retry uses the same route");

        fake.fail(captureRoute, 3, new SSLException(new AEADBadTagException("Tag mismatch")));
        reject(() -> admin.captureState(instance), "two bad TLS records do not supply a privacy lease");
        check(fake.calls.equals(List.of(captureRoute, captureRoute)), "the read retry is bounded to one");

        var badCertificate = new SSLHandshakeException("certificate rejected");
        badCertificate.initCause(new java.security.cert.CertificateException("pin mismatch"));
        fake.fail(captureRoute, 1, badCertificate);
        reject(() -> admin.captureState(instance), "a certificate failure cannot supply a live capture");
        check(fake.calls.equals(List.of(captureRoute)), "certificate failures are not retried");

        fake.fail(csrfRoute, 1, new SSLException(new AEADBadTagException("Tag mismatch")));
        check(admin.privacyAuthorization(instance, scope, 0) == 41, "CSRF read retries before authorizing privacy");
        check(fake.calls.equals(List.of(csrfRoute, csrfRoute, privacyRoute)), "privacy is authorized only once");

        fake.fail(privacyRoute, 1, new SSLException(new AEADBadTagException("Tag mismatch")));
        reject(() -> admin.privacyAuthorization(instance, scope, 41), "a failed privacy write remains unconfirmed");
        check(fake.calls.equals(List.of(csrfRoute, privacyRoute)), "the TLS read retry cannot replay a mutation");
    }

    private static final class Fake implements SunshineAdminClient.Transport {
        final List<String> calls = new ArrayList<>();
        boolean paired, enabled, ackOnly;
        int pinTimeout;
        String capture;
        String failedRoute;
        int failuresRemaining;
        IOException tlsFailure;

        void fail(String route, int count, IOException failure) {
            calls.clear();
            failedRoute = route;
            failuresRemaining = count;
            tlsFailure = failure;
        }

        @Override public SunshineAdminClient.Reply send(SunshineManagedProfile.Instance instance, String method, String path,
                                                        String authorization, String csrf, byte[] body, int timeout) throws IOException {
            String route = method + " " + path;
            calls.add(route);
            if (route.equals(failedRoute) && failuresRemaining > 0) {
                failuresRemaining--;
                throw tlsFailure;
            }
            String value = switch (route) {
                case "GET /api/jrc/physical-capture" -> capture;
                case "GET /api/pin" -> Json.stringify(Map.of("pairings",
                        List.of(Map.of("id", PAIRING_ID, "name", "Windows", "address", "127.0.0.1"))));
                case "GET /api/clients/list" -> Json.stringify(Map.of("status", true,
                        "named_certs", paired ? List.of(Map.of("name", "Windows", "uuid", DEVICE_ID, "enabled", enabled)) : List.of()));
                case "GET /api/csrf-token" -> Json.stringify(Map.of("csrf_token", PAIRING_ID));
                case "POST /api/jrc/privacy-authorization" -> {
                    var request=Json.object(new String(body,StandardCharsets.UTF_8));
                    check(csrf.equals(PAIRING_ID)&&request.get("session").equals(11L)
                            &&request.get("captureEpoch").equals(2L),"authorization requires CSRF and the exact current capture scope");
                    yield Json.stringify(Map.of("status",true,"grant",request.get("grant").equals(0L)?41:0));
                }
                case "POST /api/pin" -> {
                    check(csrf.equals(PAIRING_ID), "approval includes the local CSRF token");
                    check(Json.object(new String(body, StandardCharsets.UTF_8)).equals(
                            Map.of("pairing_id", PAIRING_ID, "pin", "0123", "name", "Windows")), "approval targets the selected pairing");
                    pinTimeout = timeout;
                    if (!ackOnly) paired = enabled = true;
                    yield "{\"status\":true}";
                }
                case "POST /api/clients/update" -> {
                    check(Json.object(new String(body, StandardCharsets.UTF_8)).equals(Map.of("uuid", DEVICE_ID, "enabled", false)),
                            "disable targets a single device");
                    enabled = false;
                    yield "{\"status\":true}";
                }
                case "POST /api/clients/unpair" -> {
                    paired = false;
                    yield "{\"status\":true}";
                }
                case "DELETE /api/pin" -> {
                    check(Json.object(new String(body, StandardCharsets.UTF_8)).equals(Map.of("pairing_id", PAIRING_ID)),
                            "the decline body is scoped to one pairing");
                    yield "{\"status\":true}";
                }
                default -> throw new AssertionError("Unapproved management route " + route);
            };
            return new SunshineAdminClient.Reply(200, value.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void check(boolean result, String label) {
        checks++;
        if (!result) throw new AssertionError(label);
    }

    @FunctionalInterface private interface Action { void run() throws IOException; }

    private static void reject(Action action, String label) throws IOException {
        try {
            action.run();
        } catch (IOException expected) {
            checks++;
            return;
        }
        throw new AssertionError(label);
    }
}
