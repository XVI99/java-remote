package localremote;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Interactive, explicitly opt-in local check. Never called by application startup or unattended tests. */
public final class PrivacyCurtainSmoke {
    public static void main(String[] args) throws Exception {
        if(args.length!=1 || !"--confirm-four-second-curtain".equals(args[0]))
            throw new IllegalArgumentException("Requires local confirmation before covering displays");
        InteractiveDesktopCheck.requireUnlockedDefault();
        var outputs=Win32DisplayTopology.inspect();
        var primary=outputs.stream().map(Win32DisplayTopology.Output::desktop)
                .filter(NativeDisplays.Display::primary).findFirst().orElseThrow();
        var feed=new WorkerBridge.PrivacyFeed(1,primary.width(),primary.height(),null,
                Win32DisplayTopology.privacyTopologyProof(outputs));
        var child=new AtomicReference<Process>();
        try(var controller=new PrivacyController(true, source->{
            var process=PrivacyController.launchLocal(source);
            child.set(process);
            return process;
        })){
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            System.out.println("Testing physical curtain on "+outputs.size()+" display(s), Ctrl+Alt+Shift+F9 to restore");
            controller.enable(feed);
            while (controller.view().phase()==PrivacyController.Phase.STARTING && System.nanoTime()<until) {
                controller.sustain(feed);
                Thread.sleep(100);
            }
            if (controller.view().phase()!=PrivacyController.Phase.ON)
                throw new AssertionError("Curtain did not activate: "+controller.view());
            System.out.println("ON confirmed by native privacy guard");
            until=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while (System.nanoTime()<until && controller.view().phase()==PrivacyController.Phase.ON) {
                controller.sustain(feed);
                Thread.sleep(100);
            }
            controller.disable();
            if (!child.get().waitFor(4,TimeUnit.SECONDS)) throw new AssertionError("Curtain process did not exit");
            until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while (controller.view().phase()==PrivacyController.Phase.STOPPING && System.nanoTime()<until) Thread.sleep(50);
            if (controller.view().phase()!=PrivacyController.Phase.OFF)
                throw new AssertionError("Unexpected final curtain state "+controller.view());
            System.out.println("OFF confirmed, owned curtain process exited");
        }
    }
}
