package localremote;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class TransferClipboardTest {
    private static final Path FILE=Path.of("synthetic","示例.zip");
    private static final AccountDevices.Device PEER=new AccountDevices.Device("peer","Test","100.64.5.10",47989,"",0);
    private static final class Mock extends TransferClipboard.Desktop {
        final AtomicInteger seq=new AtomicInteger(1),reads=new AtomicInteger();
        final CountDownLatch baseline=new CountDownLatch(1),prompt=new CountDownLatch(1);
        final LinkedBlockingQueue<List<File>> published=new LinkedBlockingQueue<>();
        boolean allow=true,changeDuringPrompt;
        @Override int revision(){int value=seq.get();baseline.countDown();return value;}
        @Override boolean hasFiles(){return true;}
        @Override List<Path> files(){
            if(reads.incrementAndGet()==1)throw new IllegalStateException("synthetic busy clipboard");
            return List.of(FILE);
        }
        @Override boolean confirm(String address,List<Path> paths){
            if(!address.equals(PEER.address())||!paths.equals(List.of(FILE)))throw new AssertionError();
            if(changeDuringPrompt)seq.incrementAndGet();
            prompt.countDown();
            return allow;
        }
        @Override void publish(List<File> values){published.add(values);}
        @Override void close(){}
    }

    public static void main(String[] args)throws Exception{
        for(int scenario=0;scenario<3;scenario++){
            Mock host=new Mock();
            host.allow=scenario!=1;
            host.changeDuringPrompt=scenario==2;
            var sent=new LinkedBlockingQueue<List<Path>>();
            try(var bridge=new TransferClipboard(()->true,host)){
                bridge.hostActive();
                check(host.baseline.await(3,TimeUnit.SECONDS),"baseline missing");
                bridge.offer(PEER,sent::add);
                Thread.sleep(350);
                check(host.reads.get()==0,"an existing clipboard must not be inspected");
                host.seq.incrementAndGet(); // input reaches Explorer after the authenticated request
                check(host.prompt.await(3,TimeUnit.SECONDS),"missed delayed copy");
                if(scenario==0)check(List.of(FILE).equals(sent.poll(2,TimeUnit.SECONDS)),"approved copy missing");
                else check(sent.poll(200,TimeUnit.MILLISECONDS)==null,"declined or superseded copy delivered");
            }
        }
        Mock viewer=new Mock();
        try(var bridge=new TransferClipboard(()->false,viewer)){
            String token=bridge.expect(PEER.id());
            bridge.delivered("different",token,FILE,1);
            bridge.delivered(PEER.id(),"stale",FILE,1);
            bridge.delivered(PEER.id(),token,FILE,2);
            check(viewer.published.poll(100,TimeUnit.MILLISECONDS)==null,"wrong token, peer or incomplete set");
            Path folder=Path.of("synthetic","folder");
            bridge.delivered(PEER.id(),token,folder,2);
            check(List.of(FILE.toFile(),folder.toFile()).equals(viewer.published.poll(2,TimeUnit.SECONDS)),"copy group");
            String next=bridge.expect(PEER.id());
            viewer.seq.incrementAndGet();
            bridge.delivered(PEER.id(),next,FILE,1);
            check(viewer.published.poll(200,TimeUnit.MILLISECONDS)==null,"newer local copy must win");
        }
        System.out.println("PASS file copy consent, delayed updates, grouping and revision conflicts (mock clipboard only)");
    }
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
}
