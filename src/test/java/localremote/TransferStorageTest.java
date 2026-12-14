package localremote;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import localremote.TransferStorage.Entry;

public final class TransferStorageTest {
    private static int checks;
    private static final String ID = "1".repeat(64);

    public static void main(String[] args) throws Exception {
        var temp = Files.createTempDirectory("jrc-transfer-storage-");
        try {
            roundTrip(temp);
            resume(temp.resolve("resume"));
            invalid(temp.resolve("invalid"));
            stale(temp.resolve("stale"));
            links(temp);
            customDirectory(temp.toRealPath());
            pullRoutes(temp.toRealPath());
            if (Arrays.asList(args).contains("--sparse")) largeResume(temp.resolve("sparse"));
        } finally {
            try (var paths = Files.walk(temp)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("PASS " + checks + " transfer storage checks (isolated synthetic data)");
    }

    private static void roundTrip(Path temp) throws Exception {
        var source = temp.resolve("测试 文件夹 📁");
        Files.createDirectories(source.resolve("abc/空目录"));
        Files.createFile(source.resolve("abc/empty"));
        var document = Files.writeString(source.resolve("文件.txt"), "Hello ☀");
        List<Entry> entries = TransferStorage.scan(source);
        String id = TransferStorage.id("B", entries);
        check(entries.size() == 5 && entries.get(0).directory(), "directories, empty files and Unicode names");
        check(id.equals(TransferStorage.id("B", TransferStorage.scan(source))) && !id.equals(TransferStorage.id("C", entries)),
                "deterministic peer-specific id");
        var inbox = temp.resolve("inbox");
        Files.createDirectories(inbox.resolve(source.getFileName()));
        try (var storage = new TransferStorage(inbox, "A", id)) {
            for (var item : entries) {
                check(storage.begin(item) == 0, "fresh entry");
                if (!item.directory()) {
                    try (var in = TransferStorage.open(source, item, 0)) {
                        byte[] data = in.readAllBytes();
                        storage.write(0, data);
                        storage.finish(hash(data));
                    }
                }
            }
            var posted = storage.publish();
            check(posted.equals(inbox.resolve(source.getFileName() + " (1)")), "empty directory not overwritten");
            check(Files.isDirectory(posted.resolve("abc/空目录")) && Files.size(posted.resolve("abc/empty")) == 0
                    && Files.mismatch(document, posted.resolve("文件.txt")) == -1, "complete hierarchy published");
            storage.cancel();
            check(Files.exists(posted), "cancel after completion leaves delivered files alone");
        }
        var selected = TransferStorage.scan(document).get(0);
        try (var in = TransferStorage.open(document, selected, 2)) {
            check(in.read() == 'l', "file offset");
        }
        reject(() -> TransferStorage.open(document, selected, selected.size() + 1));
        reject(() -> TransferStorage.open(document, new Entry("../other", false, 0, 0), 0));
        var open = TransferStorage.open(document, selected, 0);
        Files.writeString(document, "changed");
        reject(open::close);
        reject(() -> TransferStorage.open(document, selected, 0));
    }

    private static void resume(Path inbox) throws Exception {
        byte[] data = new byte[673_142];
        new Random(12345).nextBytes(data);
        var item = new Entry("a.bin", false, data.length, 5);
        int split = 300_003;
        try (var first = new TransferStorage(inbox, "A", ID)) {
            check(first.begin(item) == 0, "initial offset zero");
            check(first.prepare(), "fresh file has no prefix");
            reject(() -> first.write(-1, new byte[1]));
            first.write(0, Arrays.copyOf(data, split));
            reject(() -> first.write(0, new byte[1]));
            reject(() -> first.write(split, data));
            reject(() -> first.finish(hash(data)));
            reject(first::publish);
        }
        check(Files.notExists(inbox.resolve("a.bin")), "partial hidden from final path");
        try (var other = new TransferStorage(inbox, "B", ID)) {
            check(other.begin(item) == 0, "other peer cannot claim a partial");
            other.cancel();
        }
        Files.writeString(inbox.resolve("a.bin"), "existing");
        try (var next = new TransferStorage(inbox, "A", ID)) {
            check(next.begin(item) == split, "resume at exact byte offset");
            while (!next.prepare()) { /* Poll as the sender would. */ }
            check(next.prepare(), "prefix verification idempotent");
            next.write(split, Arrays.copyOfRange(data, split, data.length));
            reject(() -> next.finish(hash(Arrays.copyOfRange(data, split, data.length))));
            check(next.begin(item) == 0, "bad hash discarded, retry starts from zero");
            next.write(0, data);
            next.finish(hash(data));
        }
        try (var finalAttempt = new TransferStorage(inbox, "A", ID)) {
            check(finalAttempt.begin(item) == data.length, "resume after full file before publish");
            finalAttempt.finish(hash(data));
            var posted = finalAttempt.publish();
            check(posted.equals(inbox.resolve("a (1).bin")) && Arrays.equals(data, Files.readAllBytes(posted))
                    && Files.readString(inbox.resolve("a.bin")).equals("existing"), "preserve both files");
        }
    }

    private static void invalid(Path inbox) throws Exception {
        reject(() -> new TransferStorage(inbox, "A", "../../other"));
        try (var storage = new TransferStorage(inbox, "A", ID)) {
            for (String name : List.of("", ".", "..", "../other", "a/../b", "a//b", "/absolute",
                    "C:/Windows", "\\\\host\\share", "nul.txt", "CON .log", "Lpt¹", "COM4", "conout$",
                    "odd.", "odd ", "file:stream", "bad\0name", "a\\b", "first/child", "a".repeat(256))) {
                reject(() -> storage.begin(new Entry(name, false, 0, 0)));
            }
            reject(() -> storage.begin(new Entry("bad", false, -1, 0)));
            reject(() -> storage.begin(new Entry("bad", true, 1, 0)));
            storage.begin(new Entry("root", true, 0, 0));
            reject(() -> storage.begin(new Entry("root", true, 0, 0)));
            reject(() -> storage.begin(new Entry("unrelated", true, 0, 0)));
            var child = new Entry("root/large", false, 6_000_000_000L, 0);
            storage.begin(child);
            storage.write(0, new byte[5]);
            storage.cancel();
            reject(storage::publish);
        }
        try (var paths = Files.list(inbox.resolve(".JavaRemote-partials"))) {
            check(paths.findAny().isEmpty(), "cancel removes only the isolated job");
        }
    }

    // Optional Windows NTFS test. Check sparse allocation before extending past the 32-bit boundary.
    private static void largeResume(Path inbox) throws Exception {
        long prefix = (1L << 31) + 101;
        byte[] tail = {5, 4, 3, 2, 1};
        var item = new Entry("large.bin", false, prefix + tail.length, 0);
        try (var storage = new TransferStorage(inbox, "A", ID);
             var paths = Files.list(inbox.resolve(".JavaRemote-partials"))) {
            Path partial = paths.findFirst().orElseThrow().resolve(item.path());
            try (var channel = Files.newByteChannel(partial, java.nio.file.StandardOpenOption.WRITE,
                    java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.SPARSE)) {
                check(((int) Files.getAttribute(partial, "dos:attributes") & 0x200) != 0, "sparse file allocated");
                channel.position(prefix - 1).write(java.nio.ByteBuffer.wrap(new byte[1]));
            }
            check(storage.begin(item) == prefix, "64-bit offset recovered");
            int polls = 1;
            while (!storage.prepare()) polls++;
            System.out.println("2 GiB partial hashed in " + polls + " requests");
            storage.write(prefix, tail);
            var hash = MessageDigest.getInstance("SHA-256");
            byte[] zeroes = new byte[256 * 1024];
            for (long at = 0; at < prefix; at += zeroes.length)
                hash.update(zeroes, 0, (int) Math.min(zeroes.length, prefix - at));
            hash.update(tail);
            storage.finish(HexFormat.of().formatHex(hash.digest()));
            Path result = storage.publish();
            check(Files.size(result) == item.size(), "64-bit file size intact");
            try (var in = TransferStorage.open(result, TransferStorage.scan(result).get(0), prefix)) {
                check(Arrays.equals(in.readAllBytes(), tail), "tail bytes beyond 2 GiB");
            }
        }
    }

    private static void stale(Path inbox) throws Exception {
        try (var storage = new TransferStorage(inbox, "A", ID)) {
            storage.begin(new Entry("root", true, 0, 0));
            storage.begin(new Entry("root/old", true, 0, 0));
        }
        try (var retry = new TransferStorage(inbox, "A", ID)) {
            retry.begin(new Entry("root", true, 0, 0));
            reject(retry::publish);
            retry.cancel();
        }
        try (var storage = new TransferStorage(inbox, "A", ID)) {
            storage.begin(new Entry("post-check.bin", false, 1, 0));
            storage.write(0, new byte[]{1});
            storage.finish(hash(new byte[]{1}));
            try (var paths = Files.list(inbox.resolve(".JavaRemote-partials"))) {
                var partial = paths.findFirst().orElseThrow().resolve("post-check.bin");
                Files.write(partial, new byte[]{2});
                Files.setLastModifiedTime(partial, java.nio.file.attribute.FileTime.fromMillis(1_000_000_000_000L));
            }
            reject(storage::publish);
            storage.cancel();
        }
    }

    private static void links(Path temp) throws Exception {
        var outside = Files.writeString(temp.resolve("outside"), "original");
        var inbox = temp.resolve("links");
        try (var storage = new TransferStorage(inbox, "A", ID)) {
            Path job;
            try (var paths = Files.list(inbox.resolve(".JavaRemote-partials"))) {
                job = paths.findFirst().orElseThrow();
            }
            Files.createLink(job.resolve("linked"), outside);
            reject(() -> storage.begin(new Entry("linked", false, 1, 0)));
            storage.cancel();
            check(Files.readString(outside).equals("original"), "resuming cannot truncate an unrelated hard link");
        }
        var symbolic = temp.resolve("symbolic");
        try {
            Files.createSymbolicLink(symbolic, inbox);
        } catch (java.nio.file.FileSystemException | UnsupportedOperationException disabled) {
            System.out.println("SKIP symbolic link creation unavailable");
            return;
        }
        reject(() -> TransferStorage.inboxIdentity(symbolic));
        reject(() -> TransferStorage.inboxIdentity(symbolic.resolve(".JavaRemote-partials")));
        reject(() -> TransferStorage.scan(symbolic));
        reject(() -> new TransferStorage(symbolic.resolve("subdirectory"), "A", ID));
        check(Files.notExists(inbox.resolve("subdirectory")), "link parents rejected before creation");
    }

    private static void customDirectory(Path root) throws Exception {
        var folder = Files.createDirectory(root.resolve("chosen"));
        var identity = TransferStorage.inboxIdentity(folder);
        var entry = new Entry("a.bin", false, 1, 0);
        Path stage;
        try (var storage = new TransferStorage(folder, "A", ID, identity)) {
            try (var paths = Files.list(folder.resolve(".JavaRemote-partials"))) {
                stage = paths.findFirst().orElseThrow();
            }
            reject(() -> TransferStorage.inboxIdentity(stage));
            reject(() -> TransferStorage.inboxIdentity(folder.resolve("../links")));
            storage.begin(entry);
            storage.write(0, new byte[]{1});
            storage.finish(hash(new byte[]{1}));
            Files.move(folder, root.resolve("old"));
            Files.createDirectories(stage);
            Path unrelated = Files.writeString(stage.resolve("unrelated"), "keep");
            reject(storage::publish);
            reject(storage::cancel);
            reject(() -> storage.begin(entry));
            reject(() -> new TransferStorage(folder, "A", ID, identity));
            check(Files.readString(unrelated).equals("keep"), "a replacement directory is never written or cleaned");
        }
    }

    private static void pullRoutes(Path root) throws Exception {
        var now=new java.util.concurrent.atomic.AtomicLong();
        var sender=new AccountDevices.Device(java.util.UUID.randomUUID().toString(),"Fixture","100.64.5.21",47989,ID,0);
        var other=new AccountDevices.Device(sender.id(),"Fixture","100.64.5.22",47989,ID,0);
        var folder=new TransferInboxes(root).current();
        var start=java.util.Map.<String,Object>of("copy","");
        var files=List.of(root.getRoot().resolve("first.bin").toString(),root.getRoot().resolve("second.bin").toString());
        try(var browser=new TransferBrowser(now::get)){
            var active=browser.reserve(sender.id(),sender.address(),files,folder);
            var idle=browser.reserve(sender.id(),sender.address(),files,folder);
            var token=active.get(0);
            reject(()->browser.pending(sender,"other.bin",token,start));
            reject(()->browser.pending(other,"first.bin",token,start));
            reject(()->browser.pending(sender,"first.bin",token,java.util.Map.of("copy","clipboard")));
            var selected=browser.pending(sender,"first.bin",token,start);
            check(selected.folder().equals(folder)&&selected==browser.pending(sender,"first.bin",token,start),
                    "transient cleanup does not consume the pinned destination");
            check(browser.claim(token,selected)&&!browser.claim(token,selected),"single-use return route");
            reject(()->browser.pending(sender,"first.bin",token,start));
            now.set(java.util.concurrent.TimeUnit.MINUTES.toNanos(9));
            selected.batch().advanced(now.get());
            now.set(java.util.concurrent.TimeUnit.MINUTES.toNanos(11));
            reject(()->browser.pending(sender,"first.bin",idle.get(0),start));
            check(browser.pending(sender,"second.bin",active.get(1),start).folder().equals(folder),
                    "progress of a large first file retains only the matching batch");
            now.set(java.util.concurrent.TimeUnit.MINUTES.toNanos(19));
            selected.batch().advanced(now.get());
            reject(()->browser.pending(sender,"second.bin",active.get(1),start));
            var dropped=browser.reserve(sender.id(),sender.address(),files,folder);
            var reservation=browser.pending(sender,"first.bin",dropped.get(0),start);
            browser.release(dropped);
            check(!browser.claim(dropped.get(0),reservation),"released route cannot become active");
        }
    }

    private static String hash(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private interface Attempt { void run() throws Exception; }
    private static void reject(Attempt attempt) throws Exception {
        try { attempt.run(); } catch (IOException expected) { checks++; return; }
        throw new AssertionError("expected rejection");
    }
    private static void check(boolean result, String reason) {
        checks++;
        if (!result) throw new AssertionError(reason);
    }
}
