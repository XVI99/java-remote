package localremote;

import javax.crypto.AEADBadTagException;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Narrow local BFF: no arbitrary URL/method/body proxy, exact owned TLS cert, no redirects/global TLS override. */
final class SunshineAdminClient {
    record Reply(int status,byte[] body){}
    record Management(boolean ready,int pairedDevices){}
    record PhysicalCapture(long session,long epoch) {}
    record PrivacyState(PhysicalCapture capture,long grant,long request,boolean enabled) {}
    record CaptureState(PrivacyState privacy,String canvasPick) {
        PhysicalCapture capture(){return privacy.capture();}
    }
    record PendingPairing(String id, String name, String address,String certificate) {}
    record Client(String id, String name, boolean enabled, String fingerprint) {
        Client(String id,String name,boolean enabled) { this(id,name,enabled,""); }
    }
    record Devices(List<PendingPairing> pending, List<Client> clients) {}

    private enum Route {
        CLIENTS("GET", "/api/clients/list"),
        PENDING("GET", "/api/pin"),
        CSRF("GET", "/api/csrf-token"),
        PHYSICAL_CAPTURE("GET", "/api/jrc/physical-capture", 900),
        PRIVACY_AUTHORIZATION("POST", "/api/jrc/privacy-authorization", 900),
        PRIVACY_STATE("POST", "/api/jrc/privacy-state", 500),
        APPROVE("POST", "/api/pin", 13000),
        DECLINE("DELETE", "/api/pin"),
        DISABLE("POST", "/api/clients/update"),
        UNPAIR("POST", "/api/clients/unpair"),
        SHUTDOWN("POST", "/api/jrc/shutdown"),
        DISPLAY_SWITCH_SHUTDOWN("POST", "/api/jrc/shutdown-for-display-switch");

        final String method, path;
        final int timeout;

        Route(String method, String path) { this(method, path, 2000); }
        Route(String method, String path, int timeout) {
            this.method = method;
            this.path = path;
            this.timeout = timeout;
        }
    }

    @FunctionalInterface interface Transport {
        Reply send(SunshineManagedProfile.Instance instance, String method, String path, String authorization,
                   String csrf, byte[] body, int readTimeout) throws IOException;
    }
    private final SunshineSecretStore secrets;
    private final Transport transport;
    SunshineAdminClient(SunshineSecretStore secrets){this(secrets,SunshineAdminClient::https);}
    SunshineAdminClient(SunshineSecretStore secrets,Transport transport){this.secrets=secrets;this.transport=transport;}

    Management probe(SunshineManagedProfile.Instance instance)throws IOException{
        Map<String,Object> data=object(request(instance, Route.CLIENTS, null, null));
        if(!Boolean.TRUE.equals(data.get("status")))
            throw new IOException("管理接口响应格式未通过核对。");
        return new Management(true, rows(data, "named_certs").size());
    }

    PhysicalCapture physicalCapture(SunshineManagedProfile.Instance instance)throws IOException{
        return captureDetails(instance).capture();
    }

    PrivacyState captureState(SunshineManagedProfile.Instance instance)throws IOException{
        return captureDetails(instance).privacy();
    }

    CaptureState captureDetails(SunshineManagedProfile.Instance instance)throws IOException{
        var data=object(request(instance,Route.PHYSICAL_CAPTURE,null,null));
        if(!Boolean.TRUE.equals(data.get("status"))||!(data.get("session") instanceof Long session)
                ||!(data.get("captureEpoch") instanceof Long epoch)||session<0||session>0xffff_ffffL||epoch<0
                ||(session==0)!=(epoch==0)) throw new IOException("显示源串流状态格式无效。");
        var capture=session==0?null:new PhysicalCapture(session,epoch);
        String pick="";
        if(capture!=null&&instance.supportsCanvasPick()&&data.get("canvasPick") instanceof String target
                &&SunshineManagedProfile.containsCanvasDisplay(instance.displayTarget(),target))pick=target;
        if(!data.containsKey("privacyGrant")&&!data.containsKey("privacyRequest")&&!data.containsKey("privacyEnabled"))
            return new CaptureState(new PrivacyState(capture,0,0,false),pick);
        if(!(data.get("privacyGrant") instanceof Long grant)||!(data.get("privacyRequest") instanceof Long intent)
                ||!(data.get("privacyEnabled") instanceof Boolean enabled)||grant<0||intent<0
                ||(grant==0&&(intent!=0||enabled))||(enabled&&intent==0)||(capture==null&&grant!=0)){
            throw new IOException("防窥会话状态格式无效。");
        }
        return new CaptureState(new PrivacyState(capture,grant,intent,enabled),pick);
    }

    long privacyAuthorization(SunshineManagedProfile.Instance instance,PhysicalCapture scope,long grant)throws IOException{
        byte[] body=Json.stringify(Map.of("session",scope.session(),"captureEpoch",scope.epoch(),"grant",grant))
                .getBytes(StandardCharsets.UTF_8);
        var data=object(request(instance,Route.PRIVACY_AUTHORIZATION,csrf(instance),body));
        if(!Boolean.TRUE.equals(data.get("status"))||!(data.get("grant") instanceof Long result)
                ||(grant==0?result<=0:result!=0))throw new IOException("当前串流会话无法确认防窥授权。");
        return result;
    }

    void reportPrivacy(SunshineManagedProfile.Instance instance,PhysicalCapture scope,long grant,long request,String phase)throws IOException{
        if(!phase.matches("off|starting|on|stopping|failed"))throw new IOException("隐私屏状态无效。");
        var body=Json.stringify(Map.of("session",scope.session(),"captureEpoch",scope.epoch(),"grant",grant,"request",request,"phase",phase)).getBytes(StandardCharsets.UTF_8);
        var data=object(request(instance,Route.PRIVACY_STATE,csrf(instance),body));
        if(!Boolean.TRUE.equals(data.get("status")))throw new IOException("隐私屏状态回报已过期。");
    }

    Devices devices(SunshineManagedProfile.Instance instance) throws IOException {
        var pending = new ArrayList<PendingPairing>();
        for (Object value : rows(object(request(instance, Route.PENDING, null, null)), "pairings")) {
            if (!(value instanceof Map<?, ?> row) || !(row.get("id") instanceof String id) || !validPairingId(id)
                    || !(row.get("name") instanceof String name) || !(row.get("address") instanceof String address)) {
                throw new IOException("配对请求格式无效。");
            }
            String certificate=row.get("certificate") instanceof String fingerprint&&fingerprint.matches("[A-Fa-f0-9]{64}")?fingerprint.toLowerCase(java.util.Locale.ROOT):"";
            pending.add(new PendingPairing(id, name, address,certificate));
        }
        return new Devices(List.copyOf(pending), clients(instance));
    }

    Client approvePairing(SunshineManagedProfile.Instance instance, String pairingId, char[] pin, String name)
            throws IOException {
        requirePairingId(pairingId);
        String code = new String(pin);
        String label = name.strip();
        if (!code.matches("[0-9]{4}") || label.isEmpty() || label.getBytes(StandardCharsets.UTF_8).length > 128
                || label.codePoints().anyMatch(Character::isISOControl)) {
            throw new IOException("请输入四位配对码和 1–128 字节的设备名。");
        }
        List<Client> before = clients(instance);
        if (!mutate(instance, Route.APPROVE, Map.of("pairing_id", pairingId, "pin", code, "name", label))) {
            throw new IOException("配对未完成，请核对配对码或在控制端重新发起。");
        }
        return clients(instance).stream()
                .filter(client -> client.enabled() && label.equals(client.name())
                        && before.stream().noneMatch(old -> old.id().equals(client.id())))
                .findFirst().orElseThrow(() -> new IOException("握手已应答，尚未确认新设备写入配对列表。"));
    }

    void declinePairing(SunshineManagedProfile.Instance instance, String pairingId) throws IOException {
        requirePairingId(pairingId);
        if (!mutate(instance, Route.DECLINE, Map.of("pairing_id", pairingId))) {
            throw new IOException("该配对请求已过期或正在处理。");
        }
    }

    void revoke(SunshineManagedProfile.Instance instance, String clientId) throws IOException {
        if (!validClientId(clientId)) throw new IOException("设备标识无效。");
        if (clients(instance).stream().noneMatch(client -> client.id().equals(clientId))) return;
        // Disabling terminates matching active RTSP sessions. Unpairing then removes the stored certificate.
        if (!mutate(instance, Route.DISABLE, Map.of("uuid", clientId, "enabled", false))) {
            throw new IOException("未能关闭此设备的访问。");
        }
        if (!mutate(instance, Route.UNPAIR, Map.of("uuid", clientId))
                || clients(instance).stream().anyMatch(client -> client.id().equals(clientId))) {
            throw new IOException("设备访问已关闭，配对记录的移除未确认。");
        }
    }

    private List<Client> clients(SunshineManagedProfile.Instance instance) throws IOException {
        var data = object(request(instance, Route.CLIENTS, null, null));
        if (!Boolean.TRUE.equals(data.get("status"))) throw new IOException("未能读取配对设备。");
        var clients = new ArrayList<Client>();
        for (Object value : rows(data, "named_certs")) {
            if (!(value instanceof Map<?, ?> row) || !(row.get("uuid") instanceof String id) || !validClientId(id)
                    || !(row.get("name") instanceof String name) || !(row.get("enabled") instanceof Boolean enabled)) {
                throw new IOException("配对设备记录格式无效。");
            }
            String fingerprint = row.get("certificate") instanceof String hash && hash.matches("[A-Fa-f0-9]{64}")
                    ? hash.toLowerCase(java.util.Locale.ROOT) : "";
            clients.add(new Client(id, name, enabled, fingerprint));
        }
        return List.copyOf(clients);
    }

    private static List<?> rows(Map<String, Object> data, String property) throws IOException {
        if (!(data.get(property) instanceof List<?> rows) || rows.size() > 1024) {
            throw new IOException("管理接口列表格式无效。");
        }
        return rows;
    }

    private static boolean validPairingId(String id) { return id != null && id.matches("[0-9a-fA-F]{32}"); }

    private static boolean validClientId(String id) {
        return id != null && id.matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    }

    private static void requirePairingId(String id) throws IOException {
        if (!validPairingId(id)) throw new IOException("配对请求标识无效。");
    }

    private boolean mutate(SunshineManagedProfile.Instance instance, Route route, Map<String, ?> args) throws IOException {
        byte[] body = Json.stringify(args).getBytes(StandardCharsets.UTF_8);
        try {
            return Boolean.TRUE.equals(object(request(instance, route, csrf(instance), body)).get("status"));
        } finally {
            Arrays.fill(body, (byte) 0);
        }
    }

    synchronized void requestShutdown(SunshineManagedProfile.Instance instance,boolean switchingDisplay)throws IOException{
        var route=switchingDisplay&&instance.supportsDisplaySwitchReconnect()?Route.DISPLAY_SWITCH_SHUTDOWN:Route.SHUTDOWN;
        String token=csrf(instance);
        Reply reply=request(instance,route,token,null);
        if(reply.status()==400){token=csrf(instance);reply=request(instance,route,token,null);}
        Map<String,Object> accepted=object(reply);
        if(!Boolean.TRUE.equals(accepted.get("status")))throw new IOException("受控停止未被接受。");
        // This method only requests shutdown. The backend MUST observe its owned process exiting.
    }
    private String csrf(SunshineManagedProfile.Instance instance)throws IOException{
        Object value=object(request(instance,Route.CSRF,null,null)).get("csrf_token");
        if(!(value instanceof String token)||!token.matches("[\\x21-\\x7e]{32}"))throw new IOException("CSRF令牌格式无效。");
        return token;
    }
    private Reply request(SunshineManagedProfile.Instance instance, Route route, String csrf, byte[] body)throws IOException{
        if(Files.size(instance.protectedSecret())>65536)throw new IOException("秘密文件超限。");
        byte[] encrypted=Files.readAllBytes(instance.protectedSecret());
        final String authorization;
        try{authorization=SunshineCredentials.authorization(encrypted,instance.id(),secrets);}
        finally{Arrays.fill(encrypted,(byte)0);}
        try {
            return transport.send(instance,route.method,route.path,authorization,csrf,body,route.timeout);
        } catch (SSLException unreadableRecord) {
            // Retry the read on a fresh pinned TLS connection after a record fails integrity verification.
            if (!route.method.equals("GET") || body != null ||
                    !(unreadableRecord.getCause() instanceof AEADBadTagException)) {
                throw unreadableRecord;
            }
            try {
                return transport.send(instance,route.method,route.path,authorization,csrf,null,route.timeout);
            } catch (IOException retryFailed) {
                if (retryFailed != unreadableRecord) retryFailed.addSuppressed(unreadableRecord);
                throw retryFailed;
            }
        }
    }
    private static Map<String,Object> object(Reply reply)throws IOException{
        if(reply.status()!=200)throw new IOException("本机管理接口HTTP "+reply.status()+"，未验证就绪。");
        if(reply.body().length==0||reply.body().length>65536)throw new IOException("管理接口响应长度无效。");
        try{return Json.object(new String(reply.body(),StandardCharsets.UTF_8));}
        catch(IllegalArgumentException invalid){throw new IOException("管理接口不是受支持的JSON响应。");}
    }
    private static Reply https(SunshineManagedProfile.Instance instance,String method,String path,String authorization,
                               String csrf,byte[] body,int readTimeout)throws IOException{
        PathChecks.verifyCertificate(instance);
        final X509Certificate expected;
        try(InputStream in=Files.newInputStream(instance.certificate())){
            expected=(X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(in);expected.checkValidity();
        }catch(Exception invalid){throw new IOException("隔离实例证书不可用，尚未建立可信管理连接。");}
        SSLContext context;
        try{
            context=SSLContext.getInstance("TLS");
            context.init(null,new TrustManager[]{new X509TrustManager(){
                @Override public X509Certificate[] getAcceptedIssuers(){return new X509Certificate[]{expected};}
                @Override public void checkClientTrusted(X509Certificate[] chain,String type)throws CertificateException{throw new CertificateException("not a server");}
                @Override public void checkServerTrusted(X509Certificate[] chain,String type)throws CertificateException{
                    if(chain==null||chain.length==0)throw new CertificateException("missing server certificate");
                    chain[0].checkValidity();
                    if(!MessageDigest.isEqual(expected.getEncoded(),chain[0].getEncoded()))throw new CertificateException("owned certificate pin mismatch");
                }
            }},new SecureRandom());
        }catch(Exception unavailable){throw new IOException("无法建立实例专用TLS信任。");}
        HttpsURLConnection connection=(HttpsURLConnection)new URL("https://127.0.0.1:"+instance.adminPort()+path).openConnection(java.net.Proxy.NO_PROXY);
        connection.setSSLSocketFactory(context.getSocketFactory());
        connection.setHostnameVerifier((host,session)->host.equals("127.0.0.1")); // Certificate identity is independently pinned above.
        connection.setInstanceFollowRedirects(false);connection.setConnectTimeout(1500);connection.setReadTimeout(readTimeout);
        connection.setUseCaches(false);connection.setRequestMethod(method);connection.setRequestProperty("Authorization",authorization);
        connection.setRequestProperty("Accept","application/json");
        if(csrf!=null)connection.setRequestProperty("X-CSRF-Token",csrf);
        boolean output = method.equals("POST") || body != null;
        if(output){connection.setDoOutput(true);connection.setFixedLengthStreamingMode(body==null?0:body.length);}
        if(body!=null)connection.setRequestProperty("Content-Type","application/json");
        try{
            if(output)try(var out=connection.getOutputStream()){if(body!=null)out.write(body);}
            int status=connection.getResponseCode();InputStream stream=status>=400?connection.getErrorStream():connection.getInputStream();
            byte[] replyBody;
            try(InputStream input=stream){replyBody=input==null?new byte[0]:input.readNBytes(65537);}
            if(replyBody.length>65536)throw new IOException("本机管理响应超限。");
            return new Reply(status,replyBody);
        }finally{connection.disconnect();}
    }
    private static final class PathChecks {
        static void verifyCertificate(SunshineManagedProfile.Instance instance)throws IOException{
            var cert=instance.certificate();
            if(!Files.isRegularFile(cert,LinkOption.NOFOLLOW_LINKS)||!cert.toRealPath().equals(cert)
                    ||!cert.startsWith(instance.root().resolve("config"))||Files.size(cert)>65536)
                throw new IOException("证书不是当前隔离实例的常规文件。");
        }
    }
}
