package localremote;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

public final class WorkbenchSupervisorTest {
    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("--check-lock")) {
            expectBusy(Path.of(args[1]));
            return;
        }
        checkSingleInstance();
        int clean = WorkbenchSupervisor.CLEAN_EXIT;
        var delays = new ArrayList<Integer>();
        var clock = new AtomicLong();
        WorkbenchSupervisor.supervise(() -> clean, delays::add, clock::get);
        if (!delays.isEmpty()) throw new AssertionError("normal exit restarted");
        var runs = new AtomicInteger();
        WorkbenchSupervisor.supervise(() -> runs.getAndIncrement()==0 ? 0 : clean, delays::add, clock::get);
        if (runs.get()!=2 || !delays.equals(List.of(3))) throw new AssertionError("forced zero exit");
        WorkbenchSupervisor.supervise(() -> runs.incrementAndGet(), ignored -> false, clock::get);
        if (runs.get()!=3) throw new AssertionError("cancel");
        delays.clear();
        try {
            WorkbenchSupervisor.supervise(() -> -1, delays::add, clock::get);
            throw new AssertionError("unbounded restarts");
        } catch (IOException expected) {
            if (!delays.equals(List.of(3,6,12))) throw new AssertionError("restart cap");
        }
        delays.clear();
        WorkbenchSupervisor.supervise(() -> {
            clock.addAndGet(WorkbenchSupervisor.WINDOW_MS);
            return delays.size()<5 ? 1 : clean;
        }, delays::add, clock::get);
        if (!delays.equals(List.of(3,3,3,3,3))) throw new AssertionError("healthy session reset");
        System.out.println("WorkbenchSupervisorTest PASS");
    }

    private static void checkSingleInstance() throws Exception {
        Path base = Files.createTempDirectory("jrc-workbench-supervisor-");
        Path root = base.resolve("JavaRemote");
        try {
            checkLegacyClients(root);
            try (var lease = WorkbenchSupervisor.claim(root)) {
                expectBusy(root);
                String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
                Process contender = new ProcessBuilder(java, "-Djava.awt.headless=true", "-cp",
                        System.getProperty("java.class.path"), WorkbenchSupervisorTest.class.getName(),
                        "--check-lock", root.toString()).inheritIO().start();
                if (!contender.waitFor(15, TimeUnit.SECONDS) || contender.exitValue() != 0)
                    throw new AssertionError("another JVM did not observe the lock");
                var launches = new AtomicInteger();
                WorkbenchSupervisor.supervise(() -> {
                    expectBusy(root);
                    return launches.getAndIncrement() == 0 ? -1 : WorkbenchSupervisor.CLEAN_EXIT;
                }, delay -> {
                    try { expectBusy(root); }
                    catch (IOException e) { throw new AssertionError(e); }
                    return true;
                }, () -> 0);
                if (launches.get() != 2) throw new AssertionError("restart did not retain the lock");
            }
            try (var next = WorkbenchSupervisor.claim(root)) {
                if (!next.isOpen()) throw new AssertionError("lock not released on exit");
            }
        } finally {
            Files.deleteIfExists(root.resolve("workbench.lock"));
            Files.deleteIfExists(root);
            Files.deleteIfExists(base);
        }
    }

    private static void expectBusy(Path root) throws IOException {
        try (var unexpected = WorkbenchSupervisor.claim(root)) {
            throw new AssertionError("duplicate workbench allowed");
        } catch (IOException expected) {
            String message = expected.getMessage();
            if (!message.contains("退出应用") || !message.contains("系统托盘") || !message.contains("右键"))
                throw expected;
        }
    }

    private static void checkLegacyClients(Path root) {
        String image = "Client/JavaRemoteClient.exe";
        Path client = root.resolve("unpacked").resolve(image);
        Path packages = root.resolve("packages");
        String hash = "afB9".repeat(16);
        Path app = packages.resolve(hash);
        Path old = app.resolve(image);
        if (!WorkbenchSupervisor.matchesClient(root, client, client)
                || !WorkbenchSupervisor.matchesClient(root, client, old))
            throw new AssertionError("same client or older version missed");
        for (Path other : List.of(root.resolve("qa").resolve(image),
                root.resolveSibling("other-user").resolve("packages").resolve(hash).resolve(image),
                packages.resolve(hash.substring(1)).resolve(image), packages.resolve("g".repeat(64)).resolve(image),
                packages.resolve(hash + ".previous").resolve(image), app.resolve("extra").resolve(image),
                app.resolve("JavaRemote.exe"), app.resolve("Client/JavaRemoteClient.exe.bak"),
                app.resolve("QA/JavaRemoteClient.exe"), Path.of(image))) {
            if (WorkbenchSupervisor.matchesClient(root, client, other))
                throw new AssertionError("unrelated image treated as workbench: " + other);
        }
        Path launcher = app.resolve("JavaRemote.exe");
        if (!WorkbenchSupervisor.isMainClient(old, new String[0], Stream.empty())
                || !WorkbenchSupervisor.isMainClient(old, null, Stream.of(launcher))
                || !WorkbenchSupervisor.isMainClient(old, null, Stream.of(app.resolve("JavaRemote/JavaRemote.exe"))))
            throw new AssertionError("main client not detected");
        if (WorkbenchSupervisor.isMainClient(old, new String[]{"stream", "fixture", "Desktop"}, Stream.of(launcher))
                || WorkbenchSupervisor.isMainClient(old, new String[]{"--workbench-local-access"}, Stream.of(launcher))
                || WorkbenchSupervisor.isMainClient(old, null, Stream.of(old))
                || WorkbenchSupervisor.isMainClient(old, null, Stream.of(root.resolve("qa/JavaRemote.exe")))
                || WorkbenchSupervisor.isMainClient(old, null, Stream.empty()))
            throw new AssertionError("worker or unrelated process blocked startup");
    }
}
