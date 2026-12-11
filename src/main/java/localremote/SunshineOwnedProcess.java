package localremote;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Anonymous job + read-only immutable-file leases. Never controls a service or a process found by name. */
record SunshineOwnedProcess(Process process,long pid,AutoCloseable guard) implements AutoCloseable {
    @Override public void close(){try{guard.close();}catch(Exception ignored){/* Backend still observes actual process exit. */}}
    static SunshineOwnedProcess fake(Process process){return new SunshineOwnedProcess(process,0,()->{});}

    static SunshineOwnedProcess launch(SunshineManagedProfile.Instance instance,List<String> command)throws IOException{
        if(!NativeDisplays.supportsPlatform())throw new IOException("此集成只在Windows x64启用。");
        if(command.size()!=2||!command.get(0).equals(instance.executable().path().toString())
                ||!command.get(1).equals("--jrc-capabilities")&&!command.get(1).equals(instance.config().toString()))
            throw new IOException("只允许固定的能力探测或受控配置启动。");
        var files=new ArrayList<Pointer>();WindowsJob job=null;Process child=null;
        FileChannel instanceLease = null;
        try{
            instanceLease = claimInstance(instance);
            var paths=new ArrayList<Path>();
            for(var file:instance.runtimeFiles())paths.add(instance.root().resolve(file.path()));
            paths.add(instance.config());paths.add(instance.root().resolve("config/credentials.json"));paths.add(instance.protectedSecret());
            paths.add(instance.root().resolve("jrc-instance.json"));
            for(Path path:paths){
                Pointer handle=Kernel.API.CreateFileW(new WString(path.toString()),0x80000000,1,null,3,0x00200000,null);
                if(invalid(handle))throw new IOException("无法锁定已批准的运行文件。");
                files.add(handle);
                try(Memory info=new Memory(52)){
                    info.clear();
                    if(Kernel.API.GetFileInformationByHandle(handle,info)==0||(info.getInt(0)&0x400)!=0||info.getInt(40)!=1)
                        throw new IOException("运行文件存在重解析或硬链接，拒绝执行。");
                }
            }
            instance.revalidate(); // Hash while write/delete sharing is denied on immutable files.
            if (!command.get(1).equals("--jrc-capabilities")) instance.requireLiveVirtualDisplay();
            job=WindowsJob.create();
            String mode = command.get(1).equals("--jrc-capabilities") ? "capabilities" : "instance";
            String java = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
            child = new ProcessBuilder(java, "-Dfile.encoding=UTF-8", "-cp", System.getProperty("java.class.path"),
                    SunshineLaunchGate.class.getName(), mode, instance.root().toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            job.assign(child);
            // Until this write, the helper can only wait or exit on EOF. Any Sunshine child now inherits the job.
            try (var permission = child.getOutputStream()) {
                permission.write(SunshineLaunchGate.START);
            }
            long pid = awaitSunshinePid(child);
            WindowsJob ownedJob=job;job=null;var held=List.copyOf(files);files.clear();var closed=new AtomicBoolean();
            FileChannel ownedLease=instanceLease;instanceLease=null;
            return new SunshineOwnedProcess(child,pid,()->{
                if(closed.compareAndSet(false,true)){
                    try {
                        ownedJob.close();
                        for(Pointer file:held)Kernel.API.CloseHandle(file);
                    } finally {
                        ownedLease.close();
                    }
                }
            });
        }catch(RuntimeException|LinkageError unavailable){throw new IOException("Windows自有进程保护不可用。",unavailable);}
        finally{
            if(job!=null)job.close();
            for(Pointer file:files)Kernel.API.CloseHandle(file);
            // Non-null resources below indicate no successfully returned guard.
            if((job!=null||!files.isEmpty())&&child!=null&&child.isAlive())child.destroyForcibly();
            if (instanceLease != null) instanceLease.close();
        }
    }

    static FileChannel claimInstance(SunshineManagedProfile.Instance instance) throws IOException {
        Path lockPath = instance.root().resolve("config/jrc-process.lock");
        FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        boolean acquired = false;
        try {
            try { acquired = channel.tryLock() != null; }
            catch (OverlappingFileLockException alreadyOwned) { /* Another controller in this JVM holds the lease. */ }
            if (!acquired) throw new IOException("这个 Sunshine 实例已由另一个启动器使用。");
            return channel;
        } finally {
            if (!acquired) channel.close();
        }
    }

    private static long awaitSunshinePid(Process child) throws IOException {
        var announcement = new FutureTask<>(() -> new DataInputStream(child.getInputStream()).readLong());
        WorkerBridge.daemon("sunshine-launch-pid").newThread(announcement).start();
        try {
            long pid = announcement.get(8, TimeUnit.SECONDS);
            if (pid <= 0 || pid > 0xffffffffL) throw new IOException("受控启动返回了无效的进程号。");
            return pid;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("等待受控启动时被中断。", interrupted);
        } catch (ExecutionException | TimeoutException failed) {
            throw new IOException("未确认 Sunshine 已在受控作业中启动。", failed);
        } finally {
            announcement.cancel(true);
        }
    }
    private static boolean invalid(Pointer handle){return handle==null||Pointer.nativeValue(handle)==-1L;}

    static final class WindowsJob implements AutoCloseable {
        private final Pointer handle;

        private WindowsJob(Pointer handle) { this.handle = handle; }

        static WindowsJob create() throws IOException {
            Pointer handle = Kernel.API.CreateJobObjectW(null, null);
            if (invalid(handle)) throw new IOException("无法创建专用进程作业。");
            boolean configured = false;
            try (Memory limits = new Memory(144)) {
                limits.clear();
                limits.setInt(16, 0x2000); // JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
                if (Kernel.API.SetInformationJobObject(handle, 9, limits, (int) limits.size()) == 0) {
                    throw new IOException("无法设置进程回收边界。");
                }
                configured = true;
                return new WindowsJob(handle);
            } finally {
                if (!configured) Kernel.API.CloseHandle(handle);
            }
        }

        void assign(Process process) throws IOException {
            Pointer child = Kernel.API.OpenProcess(0x0101, 0, (int) process.pid());
            if (invalid(child)) throw new IOException("无法确认自有子进程句柄。");
            try {
                if (Kernel.API.AssignProcessToJobObject(handle, child) == 0) {
                    throw new IOException("无法将子进程放入专用回收作业。");
                }
            } finally {
                Kernel.API.CloseHandle(child);
            }
        }

        @Override public void close() { Kernel.API.CloseHandle(handle); }
    }

    private interface Kernel extends StdCallLibrary {
        Kernel API=Native.load(NativeDisplays.systemDll("kernel32"),Kernel.class);
        Pointer CreateFileW(WString name,int access,int share,Pointer security,int disposition,int flags,Pointer template);
        int GetFileInformationByHandle(Pointer handle,Pointer info);
        Pointer CreateJobObjectW(Pointer security,WString name);
        int SetInformationJobObject(Pointer job,int info,Pointer value,int bytes);
        Pointer OpenProcess(int access,int inherit,int id);
        int AssignProcessToJobObject(Pointer job,Pointer process);
        int CloseHandle(Pointer handle);
    }
}
