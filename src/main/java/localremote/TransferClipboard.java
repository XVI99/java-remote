package localremote;

import com.sun.jna.Native;
import com.sun.jna.win32.StdCallLibrary;
import java.awt.EventQueue;
import java.awt.Toolkit;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javax.swing.JDialog;
import javax.swing.JOptionPane;
import javax.swing.Timer;

/** Reverse copy is opt-in. No peer can specify a local path or read a pre-existing clipboard. */
final class TransferClipboard implements AutoCloseable {
    private interface User32 extends StdCallLibrary {
        User32 INSTANCE=Native.load(NativeDisplays.systemDll("user32"),User32.class);
        int GetClipboardSequenceNumber();
        boolean IsClipboardFormatAvailable(int format);
    }
    private final BooleanSupplier activeCapture;
    private final Desktop desktop;
    private final java.util.concurrent.ScheduledExecutorService events=
            Executors.newSingleThreadScheduledExecutor(WorkerBridge.daemon("file-copy"));
    private final AtomicBoolean prompting=new AtomicBoolean();
    private volatile boolean closed;
    private volatile long hostUntil;
    private int observed;
    private long changed;
    private String expected="",peer="";
    private long requested;
    private int revision;
    private final List<File> received=new ArrayList<>();

    TransferClipboard(BooleanSupplier activeCapture) {this(activeCapture,new Desktop());}
    TransferClipboard(BooleanSupplier activeCapture,Desktop desktop) {
        this.activeCapture=activeCapture;
        this.desktop=desktop;
        events.scheduleWithFixedDelay(this::observe,0,180,TimeUnit.MILLISECONDS);
    }

    void hostActive(){hostUntil=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);}
    // Observe only a revision counter while a desktop is being shared. Never poll file contents.
    private void observe(){
        if(System.nanoTime()>hostUntil){observed=0;changed=0;return;}
        int next=desktop.revision();
        if(observed!=0&&next!=observed)changed=System.nanoTime();
        observed=next;
    }

    synchronized String expect(String sender){
        peer=sender;
        requested=System.nanoTime();
        revision=desktop.revision();
        received.clear();
        return expected=UUID.randomUUID().toString();
    }

    void offer(AccountDevices.Device device,Consumer<List<Path>> confirmed){
        if(closed||System.nanoTime()>hostUntil||!prompting.compareAndSet(false,true))return;
        events.schedule(()->{
            try{
                // Viewer key input and the signed request use different channels. Explorer can
                // update CF_HDROP after the request arrives, or hold the clipboard briefly.
                long end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(1600);
                while(!closed){
                    observe();
                    if(changed!=0&&System.nanoTime()-changed<TimeUnit.SECONDS.toNanos(3)&&desktop.hasFiles())break;
                    if(System.nanoTime()>=end||System.nanoTime()>hostUntil)return;
                    Thread.sleep(75);
                }
                if(closed||!activeCapture.getAsBoolean())return;
                int when=observed;
                changed=0;
                List<Path> paths;
                for(;;){
                    if(closed||when!=desktop.revision())return;
                    try{paths=desktop.files();break;}
                    catch(IllegalStateException busy){if(System.nanoTime()>=end)return;Thread.sleep(75);}
                }
                if(paths.isEmpty()||paths.size()>32||when!=desktop.revision()||closed)return;
                if(desktop.confirm(device.address(),paths)&&!closed&&when==desktop.revision()&&activeCapture.getAsBoolean())
                    confirmed.accept(paths);
            }catch(Exception ignored){/* Busy or superseded clipboard: do not copy. */}
            finally{prompting.set(false);}
        },120,TimeUnit.MILLISECONDS);
    }

    // Only a recent request by this viewer can publish files locally. A newer local copy wins.
    synchronized void delivered(String sender,String token,Path file,long count){
        if(closed||count<1||count>32||!peer.equals(sender)||!expected.equals(token)
                ||System.nanoTime()-requested>TimeUnit.MINUTES.toNanos(30))return;
        received.add(file.toFile());
        if(received.size()!=count)return;
        var files=List.copyOf(received);
        events.execute(()->{
            synchronized(this){
                if(closed||!token.equals(expected)||revision!=desktop.revision())return;
                expected="";
                try{desktop.publish(files);}catch(IllegalStateException busy){/* Files are always in the inbox. */}
            }
        });
    }
    @Override public void close(){
        closed=true;
        events.shutdownNow();
        desktop.close();
    }

    /** Test doubles can exercise protocol and consent without opening the user's clipboard. */
    static class Desktop {
        private volatile JDialog dialog;
        private volatile boolean closed;
        int revision(){return User32.INSTANCE.GetClipboardSequenceNumber();}
        boolean hasFiles(){return User32.INSTANCE.IsClipboardFormatAvailable(15);}
        List<Path> files()throws Exception{
            Object data=Toolkit.getDefaultToolkit().getSystemClipboard().getData(DataFlavor.javaFileListFlavor);
            if(!(data instanceof List<?> items)||items.size()>32)return List.of();
            return items.stream().map(file->((File)file).toPath().normalize()).toList();
        }
        boolean confirm(String address,List<Path> paths)throws Exception{
            var approved=new AtomicBoolean();
            EventQueue.invokeAndWait(()->{
                if(closed)return;
                Object[] options={"取消","发送"};
                var prompt=new JOptionPane("将刚复制的 "+paths.size()+" 个项目发送到 "+address+"？\n"
                        +"首项为 "+paths.get(0).getFileName()+"。仅在你刚刚发起复制时允许。",
                        JOptionPane.QUESTION_MESSAGE,JOptionPane.YES_NO_OPTION,null,options,options[0]);
                var window=prompt.createDialog("giantsRemote · 确认文件传输");
                dialog=window;
                window.setAlwaysOnTop(true);
                Timer timer=new Timer(30_000,event->window.dispose());
                timer.setRepeats(false);timer.start();
                try{if(!closed)window.setVisible(true);approved.set(options[1].equals(prompt.getValue()));}
                finally{timer.stop();window.dispose();dialog=null;}
            });
            return approved.get();
        }
        void publish(List<File> files){
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new Transferable(){
                public DataFlavor[] getTransferDataFlavors(){return new DataFlavor[]{DataFlavor.javaFileListFlavor};}
                public boolean isDataFlavorSupported(DataFlavor f){return f.equals(DataFlavor.javaFileListFlavor);}
                public Object getTransferData(DataFlavor f)throws UnsupportedFlavorException{
                    if(!isDataFlavorSupported(f))throw new UnsupportedFlavorException(f);
                    return files;
                }
            },null);
        }
        void close(){
            closed=true;
            var current=dialog;
            if(current!=null)EventQueue.invokeLater(current::dispose);
        }
    }
}
