package localremote;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/** Rebuild the owned media session with another physical source and the same pairing state. */
final class SunshineDisplaySwitch {
    static final long CANVAS_TOPOLOGY_STABLE_MS = 1000;
    record Result(SunshineManagedProfile.Instance instance,SunshineRecovery recovery,boolean restarted) {}
    record CanvasLoss(SunshineManagedProfile.Instance instance,long owner,String remaining) {}
    enum Checkpoint { PRIVACY_RELEASED, OLD_SOURCE_STOPPED, NEW_SOURCE_COMMITTED }
    @FunctionalInterface interface Observer { void reached(Checkpoint checkpoint) throws Exception; }

    private SunshineDisplaySwitch() {}

    static Result apply(SunshineBackend backend,SunshinePrivacy privacy,SunshineManagedProfile.Instance expected,
                        String target,SunshineRecovery recovery)throws Exception{
        return apply(backend,privacy,expected,target,recovery,null);
    }

    static Result apply(SunshineBackend backend,SunshinePrivacy privacy,SunshineManagedProfile.Instance expected,
                        String target,SunshineRecovery recovery,Observer observer)throws Exception{
        return apply(backend,privacy,expected,target,recovery,null,observer);
    }

    static CanvasLoss observeCanvasLoss(SunshineManagedProfile.Instance instance,long owner)throws IOException{
        int session=InteractiveDesktopCheck.requireUnlockedDefault();
        var outputs=Win32DisplayTopology.inspect();
        if(session!=InteractiveDesktopCheck.requireUnlockedDefault())return null;
        String remaining=SunshineManagedProfile.remainingCanvasSelection(instance.displayTarget(),outputs);
        return remaining.isEmpty()?null:new CanvasLoss(instance,owner,remaining);
    }

    static Result recoverCanvas(SunshineBackend backend,SunshinePrivacy privacy,CanvasLoss loss,
                                SunshineRecovery recovery)throws Exception{
        var state=backend.status();
        if(backend.profile()!=loss.instance()||!state.managementReady()||state.ownedPid()!=loss.owner())return null;
        try{
            if(!loss.equals(observeCanvasLoss(loss.instance(),loss.owner())))return null;
        }catch(IOException unavailable){
            return null;
        }
        return apply(backend,privacy,loss.instance(),loss.remaining(),recovery);
    }

    static Result applyPick(SunshineBackend backend,SunshinePrivacy privacy,SunshineBackend.CanvasPick pick,
                            SunshineRecovery recovery)throws Exception{
        return applyPick(backend,privacy,pick,recovery,null);
    }

    static Result applyPick(SunshineBackend backend,SunshinePrivacy privacy,SunshineBackend.CanvasPick pick,
                            SunshineRecovery recovery,Observer observer)throws Exception{
        if(!SunshineManagedProfile.containsCanvasDisplay(pick.instance().displayTarget(),pick.target()))return null;
        return apply(backend,privacy,pick.instance(),pick.target(),recovery,pick,observer);
    }

    private static Result apply(SunshineBackend backend,SunshinePrivacy privacy,SunshineManagedProfile.Instance expected,
                                String target,SunshineRecovery recovery,SunshineBackend.CanvasPick pick,Observer observer)throws Exception{
        if(backend.profile()!=expected)throw new IOException("当前受控实例已更换。");
        if(expected.displayTarget().equals(target))return new Result(expected,recovery,false);
        SunshineManagedProfile.verifyDisplaySelection(expected,target);
        if(pick!=null&&!backend.confirmCanvasPick(pick))return null;

        boolean restart=backend.status().managedProcessAlive();
        boolean rearm=restart&&recovery!=null&&recovery.armed();
        boolean retainRecovery=rearm&&recovery.supportsPhysicalSwitch()
                &&!expected.virtualDisplay()&&!VirtualDisplayBinding.isVirtual(target);
        revokePrivacy(privacy);
        if(observer!=null)observer.reached(Checkpoint.PRIVACY_RELEASED);
        SunshineManagedProfile.PhysicalDisplayChange change=null;
        if(retainRecovery){
            change=SunshineManagedProfile.planPhysicalDisplayChange(expected,target);
            recovery.stagePhysicalSwitch(expected,change);
            if(pick!=null&&!backend.confirmCanvasPick(pick)){
                recovery.finishPhysicalSwitch(expected);
                return null;
            }
        }else if(recovery!=null){
            recovery.disarm();
        }
        if(restart&&backend.stopForDisplaySwitch().get(10,TimeUnit.SECONDS).managedProcessAlive()){
            throw new IOException("旧串流仍在运行，请先停止实例再切换显示源。");
        }
        if(observer!=null)observer.reached(Checkpoint.OLD_SOURCE_STOPPED);

        var updated=(change==null?backend.changeDisplay(expected,target):backend.changeDisplay(expected,change))
                .get(15,TimeUnit.SECONDS);
        if(observer!=null)observer.reached(Checkpoint.NEW_SOURCE_COMMITTED);
        if(!restart)return new Result(updated,null,false);
        var approval=new SunshineBackend.Approval(updated.id(),updated.executable().sha256(),true);
        if(!backend.status().integrationVerified()
                && !backend.verifyIntegration(approval).get(12,TimeUnit.SECONDS).integrationVerified()){
            throw new IOException("新显示源已保存，接口校验未通过。");
        }

        SunshineRecovery next=retainRecovery?recovery:rearm&&!updated.virtualDisplay()?SunshineRecovery.arm(updated):null;
        boolean started=false;
        try{
            started=backend.start(approval,updated).get(16,TimeUnit.SECONDS).managedProcessAlive();
            if(!started)throw new IOException("新显示源已保存，串流实例启动失败。");
            if(retainRecovery) recovery.finishPhysicalSwitch(updated);
            return new Result(updated,next,true);
        }finally{
            if(!started&&next!=null&&!retainRecovery)next.disarm();
        }
    }

    static void revokePrivacy(SunshinePrivacy privacy)throws IOException,InterruptedException{
        if(privacy==null)return;
        privacy.revoke();
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
        while(privacy.view().phase().mayHaveCover()){
            if(System.nanoTime()-deadline>=0)throw new IOException("尚未确认防窥遮罩已解除。");
            Thread.sleep(80);
        }
    }
}
