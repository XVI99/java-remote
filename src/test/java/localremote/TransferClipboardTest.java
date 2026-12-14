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
    private static final class Mock extends TransferClipboard.Desktop {
        final AtomicInteger seq=new AtomicInteger(1),reads=new AtomicInteger();
        final CountDownLatch baseline=new CountDownLatch(1),checked=new CountDownLatch(1);
        final LinkedBlockingQueue<List<File>> published=new LinkedBlockingQueue<>();
        boolean allow=true,changeDuringCheck;
        @Override int revision(){int value=seq.get();baseline.countDown();return value;}
        @Override boolean hasFiles(){return true;}
        @Override List<Path> files(){
            if(reads.incrementAndGet()==1)throw new IllegalStateException("synthetic busy clipboard");
            return List.of(FILE);
        }
        void verify() throws java.io.IOException {
            if(reads.get()<2)return;
            if(changeDuringCheck)seq.incrementAndGet();
            checked.countDown();
            if(!allow)throw new java.io.IOException();
        }
        @Override void publish(List<File> values){published.add(values);}
        @Override void close(){}
    }

    public static void main(String[] args)throws Exception{
        for(int scenario=0;scenario<3;scenario++){
            Mock host=new Mock();
            host.allow=scenario!=1;
            host.changeDuringCheck=scenario==2;
            var sent=new LinkedBlockingQueue<List<Path>>();
            try(var bridge=new TransferClipboard(()->true,host)){
                bridge.hostActive();
                check(host.baseline.await(3,TimeUnit.SECONDS),"baseline missing");
                bridge.offer(host::verify,sent::add);
                Thread.sleep(350);
                check(host.reads.get()==0,"an existing clipboard must not be inspected");
                host.seq.incrementAndGet(); // input reaches Explorer after the authenticated request
                check(host.checked.await(3,TimeUnit.SECONDS),"missed delayed copy");
                if(scenario==0)check(List.of(FILE).equals(sent.poll(2,TimeUnit.SECONDS)),"approved copy missing");
                else check(sent.poll(200,TimeUnit.MILLISECONDS)==null,"revoked or superseded copy delivered");
            }
        }
        Mock viewer=new Mock();
        try(var bridge=new TransferClipboard(()->false,viewer)){
            String token=bridge.expect("peer");
            bridge.delivered("different",token,FILE,1);
            bridge.delivered("peer","stale",FILE,1);
            bridge.delivered("peer",token,FILE,2);
            check(viewer.published.poll(100,TimeUnit.MILLISECONDS)==null,"wrong token, peer or incomplete set");
            Path folder=Path.of("synthetic","folder");
            bridge.delivered("peer",token,folder,2);
            check(List.of(FILE.toFile(),folder.toFile()).equals(viewer.published.poll(2,TimeUnit.SECONDS)),"copy group");
            String next=bridge.expect("peer");
            viewer.seq.incrementAndGet();
            bridge.delivered("peer",next,FILE,1);
            check(viewer.published.poll(200,TimeUnit.MILLISECONDS)==null,"newer local copy must win");
        }
        System.out.println("PASS file copy access recheck, delayed updates, grouping and revision conflicts (mock clipboard only)");
    }
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
}
