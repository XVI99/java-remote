package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.win32.StdCallLibrary;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongPredicate;
import java.util.regex.Pattern;

/** A read-only Windows socket lookup for the synthetic, same-machine browser sender. No network listener. */
final class TailnetRtcCandidates {
    static final String VERIFIED = "tailnet_verified", UNVERIFIED = "tailnet_unverified";
    private static final Pattern MDNS = Pattern.compile("[a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.local", Pattern.CASE_INSENSITIVE);
    private static final Set<String> BROWSERS = Set.of("msedge.exe","chrome.exe","chromium.exe","brave.exe","firefox.exe","browseros.exe");
    private static final int AF_INET = 2, AF_INET6 = 23, UDP_TABLE_OWNER_PID = 1, BUFFER_SMALL = 122;
    private static final int MAX_TABLE_BYTES = 2 * 1024 * 1024;
    // No queued work. If IP Helper ever stalls, only a single daemon may stay blocked, not HTTP or lease threads.
    private static final ThreadPoolExecutor LOOKUP = new ThreadPoolExecutor(0,1,30,TimeUnit.SECONDS,
            new SynchronousQueue<>(),WorkerBridge.daemon("synthetic-rtc-socket-map"),new ThreadPoolExecutor.AbortPolicy());
    record Endpoint(String ipv4, int port, long owner) { }
    record Selection(String sdp,String path) { }

    private TailnetRtcCandidates() { }

    /** boundSelf is supplied only when the HTTP client and the private listener use the same local address. */
    static Selection forLocalSender(String sdp, InetAddress boundSelf) {
        if (!(boundSelf instanceof Inet4Address)) return new Selection(sdp,null);
        byte[] ip = boundSelf.getAddress();
        if ((ip[0]&255)!=100 || (ip[1]&255)<64 || (ip[1]&255)>127
                || !System.getProperty("os.name","").startsWith("Windows")) return new Selection(sdp,null);
        String address = boundSelf.getHostAddress();
        Set<Integer> wanted = new HashSet<>();
        for (String line : sdp.split("\\r?\\n")) {
            Candidate c = candidate(line,address);
            if (c!=null) wanted.add(c.port);
        }
        if (wanted.isEmpty()) return new Selection(sdp,UNVERIFIED);
        Future<Selection> job = null;
        try {
            job=LOOKUP.submit(() -> select(sdp,address,read(wanted),TailnetRtcCandidates::browser));
            return job.get(750,TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException | RejectedExecutionException unavailable) {
            // Never guess an interface or port.
        } finally {
            if(job!=null&&!job.isDone())job.cancel(true);
        }
        return new Selection(sdp,UNVERIFIED);
    }

    private static boolean browser(long pid) {
        return pid > 0 && ProcessHandle.of(pid).filter(ProcessHandle::isAlive).flatMap(p -> p.info().command())
                .map(path -> BROWSERS.contains(Path.of(path).getFileName().toString().toLowerCase(Locale.ROOT))).orElse(false);
    }

    private record Candidate(String[] parts,int port,boolean mdns) { }
    private static Candidate candidate(String line,String address) {
        if (!line.startsWith("a=candidate:")) return null;
        String[] parts = line.split("\\s+");
        if(parts.length<8||!parts[1].equals("1")||!parts[2].equalsIgnoreCase("udp")
                ||!parts[5].matches("[1-9][0-9]{0,4}")||!parts[6].equals("typ")||!parts[7].equalsIgnoreCase("host"))return null;
        int port = Integer.parseInt(parts[5]);
        boolean mdns = MDNS.matcher(parts[4]).matches();
        if (port>65535||(!mdns&&!address.equals(parts[4]))) return null;
        return new Candidate(parts,port,mdns);
    }

    /** Package-visible pure selection: no dialing, no fabricated ports and no substitute on ambiguity. */
    static Selection select(String sdp,String address,List<Endpoint> endpoints,LongPredicate browser) {
        Map<Integer,Endpoint> byPort = new HashMap<>();
        Set<Integer> ambiguous = new HashSet<>();
        for (Endpoint row : endpoints) if (byPort.putIfAbsent(row.port,row)!=null) ambiguous.add(row.port);
        String[] lines = sdp.split("\\r?\\n");
        Map<Integer,Integer> announced = new HashMap<>();
        for (String line:lines) if(line.startsWith("a=candidate:")) {
            String[] fields=line.split("\\s+");
            if(fields.length>=6&&fields[5].matches("[0-9]{1,5}")) announced.merge(Integer.parseInt(fields[5]),1,Integer::sum);
        }
        List<String> normalized = new ArrayList<>(lines.length);
        int verified = 0;
        for (String line : lines) {
            if (!line.startsWith("a=candidate:")) { normalized.add(line); continue; }
            Candidate c = candidate(line,address);
            if (c==null || ambiguous.contains(c.port)) continue;
            Endpoint row = byPort.get(c.port);
            if (row==null || !address.equals(row.ipv4) || (c.mdns&&announced.getOrDefault(c.port,0)!=1) || !browser.test(row.owner)) continue;
            // Use only the address the receiver already used for HTTP, and the exact original browser port.
            c.parts[4]=address;
            normalized.add(String.join(" ",c.parts));
            verified++;
        }
        return verified==0 ? new Selection(sdp,UNVERIFIED) : new Selection(String.join("\r\n",normalized)+"\r\n",VERIFIED);
    }

    static List<Endpoint> read(Set<Integer> ports) throws IOException {
        List<Endpoint> rows = new ArrayList<>();
        readFamily(AF_INET,12,4,8,ports,rows);
        // A reused IPv6 port is also ambiguity for an address-less .local alias.
        readFamily(AF_INET6,28,20,24,ports,rows);
        return rows;
    }

    private static void readFamily(int family,int stride,int portOffset,int pidOffset,Set<Integer> ports,List<Endpoint> rows)
            throws IOException {
        try (Memory bytes = new Memory(4)) {
            bytes.setInt(0,0);
            if (IpHelper.API.GetExtendedUdpTable(null,bytes,0,family,UDP_TABLE_OWNER_PID,0)!=BUFFER_SMALL)
                throw new IOException("UDP endpoint table unavailable");
            for (int attempt=0;attempt<3;attempt++) {
                int capacity=bytes.getInt(0);
                if (capacity<4||capacity>MAX_TABLE_BYTES) throw new IOException("UDP endpoint table bounds");
                try (Memory table=new Memory(capacity)) {
                    int result=IpHelper.API.GetExtendedUdpTable(table,bytes,0,family,UDP_TABLE_OWNER_PID,0);
                    if(result==BUFFER_SMALL)continue;
                    if(result!=0)throw new IOException("UDP endpoint table unavailable");
                    int count=table.getInt(0);
                    if(count<0||4L+(long)count*stride>Math.min(capacity,bytes.getInt(0)))throw new IOException("UDP endpoint table layout");
                    for(int i=0;i<count;i++) {
                        long offset=4L+(long)i*stride;
                        // dwLocalPort contains a 16-bit network-order port; ignore its high padding bytes.
                        int port=((table.getByte(offset+portOffset)&255)<<8)|(table.getByte(offset+portOffset+1)&255);
                        if(!ports.contains(port))continue;
                        String address=family==AF_INET ? (table.getByte(offset)&255)+"."+(table.getByte(offset+1)&255)+"."
                                +(table.getByte(offset+2)&255)+"."+(table.getByte(offset+3)&255) : null;
                        rows.add(new Endpoint(address,port,Integer.toUnsignedLong(table.getInt(offset+pidOffset))));
                    }
                    return;
                }
            }
        }
        throw new IOException("UDP endpoint table is changing");
    }

    private interface IpHelper extends StdCallLibrary {
        IpHelper API = Native.load(NativeDisplays.systemDll("iphlpapi"),IpHelper.class);
        int GetExtendedUdpTable(Pointer table,Pointer length,int ordered,int family,int tableClass,int reserved);
    }
}
