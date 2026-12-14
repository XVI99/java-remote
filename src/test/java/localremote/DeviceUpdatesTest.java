package localremote;

import java.io.IOException;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Isolated fixtures. No application is launched and no installed release is changed. */
public final class DeviceUpdatesTest {
    private static final String OLD="20250101000000", NEXT="20250101000001";
    private static void check(boolean value,String scenario){
        if(!value)throw new AssertionError(scenario);
    }
    private static void waitFor(java.util.function.BooleanSupplier done)throws Exception{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(!done.getAsBoolean()&&System.nanoTime()<deadline)Thread.sleep(10);
        check(done.getAsBoolean(),"timed out");
    }
    private static void rejectRestart(DeviceUpdates updates)throws Exception{
        try{updates.verifiedRestart();throw new AssertionError("unexpected restart");}
        catch(IOException expected){}
    }
    private static DeviceUpdates.Release sign(Path file,PrivateKey key)throws Exception{
        var r=new DeviceUpdates.Release(NEXT,Files.size(file),SunshineManagedProfile.digest(file),"");
        var signer=Signature.getInstance("SHA256withRSA");
        signer.initSign(key);signer.update(r.body());
        return new DeviceUpdates.Release(NEXT,r.length(),r.digest(),Base64.getEncoder().encodeToString(signer.sign()));
    }
    public static void main(String[] args)throws Exception{
        var keys=KeyPairGenerator.getInstance("RSA");
        keys.initialize(2048);
        var pair=keys.generateKeyPair();
        Path root=Files.createTempDirectory("giants-update-test").toRealPath();
        Path entry=root.resolve("windows.json"), cache=root.resolve("windows.payload"), exe=root.resolve("fixture.exe");
        Path receipt=root.resolve("installed.json");
        try{
            Files.writeString(exe,"old");
            String original=SunshineManagedProfile.digest(exe);
            Files.writeString(cache,"next");
            var release=sign(cache,pair.getPrivate());
            Files.writeString(entry,Json.stringify(release.json()));
            for(boolean replaced:List.of(false,true)){
                Files.deleteIfExists(receipt);
                if(replaced){Files.copy(cache,exe,StandardCopyOption.REPLACE_EXISTING);Files.delete(cache);}
                try(var updates=new DeviceUpdates(exe,entry,original,OLD,pair.getPublic())){
                    updates.checkNow();
                    waitFor(()->updates.view().containsKey("digest"));
                    check(Boolean.TRUE.equals(updates.view().get("local")),"publisher should see its own update");
                    var broadcast=new HashMap<String,Object>();
                    updates.advertise(broadcast);
                    check(release.json().equals(broadcast.get("windowsRelease")),"published");
                    check(Files.readString(exe).equals(replaced?"next":"old"),"changed before consent");
                    rejectRestart(updates);
                    try{updates.confirm("0".repeat(64),null);throw new AssertionError("wrong digest");}
                    catch(IOException expected){}
                    updates.confirm(release.digest(),(address,digest,pos)->{throw new AssertionError("local fetch");});
                    waitFor(()->Boolean.TRUE.equals(updates.view().get("installed")));
                    check(updates.verifiedRestart().equals(exe),"verified restart");
                    Files.writeString(exe,"oops");
                    rejectRestart(updates);
                    Files.writeString(exe,"next");
                    Files.writeString(receipt,"{}");
                    rejectRestart(updates);
                }
            }
            try(var current=new DeviceUpdates(exe,entry,release.digest(),NEXT,pair.getPublic())){
                current.checkNow();
                waitFor(()->{var data=new HashMap<String,Object>();current.advertise(data);return !data.isEmpty();});
                check(!current.view().containsKey("digest"),"no repeat of installed release");
            }
            Files.writeString(exe,"old");
            try(var remote=new DeviceUpdates(exe,entry,original,OLD,pair.getPublic())){
                remote.observe("fixture",release.json());
                remote.confirm(release.digest(),(address,digest,pos)->Base64.getEncoder().encodeToString(new byte[4]));
                waitFor(()->Boolean.FALSE.equals(remote.view().get("busy")));
                check(Files.readString(exe).equals("old")&&!Boolean.TRUE.equals(remote.view().get("installed")),"bad bytes");
                rejectRestart(remote);
            }
            System.out.println("PASS signed publisher updates, alternate EXE, in-place replacement, consent and restart checks");
        }finally{
            for(Path path:List.of(entry,cache,receipt,exe,root))Files.deleteIfExists(path);
        }
    }
}
