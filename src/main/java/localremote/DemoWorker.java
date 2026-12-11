package localremote;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;

/** Synthetic source: no desktop APIs. Pointer commands only move a marker on the test card. */
public final class DemoWorker {
    private static final int WIDTH = 640, HEIGHT = 360, TILE = 256;
    private static final List<DisplayCatalog.Source> SCREENS=List.of(
            new DisplayCatalog.Source("demo-main",0,0,WIDTH,HEIGHT,96,96,true),
            new DisplayCatalog.Source("demo-left",-WIDTH,0,WIDTH,HEIGHT,144,144,false));
    private record Mark(int x, int y) { }
    private record View(long epoch,long command,String display,Mark marker,long modeSequence,boolean monitor) { }
    private record Tile(int x, int y, int width, int height, byte[] png) { }

    public static void main(String[] args) throws Exception {
        int fps = args.length > 0 ? Integer.parseInt(args[0]) : 8;
        if (fps < 1 || fps > 15) throw new IllegalArgumentException("Invalid demo rate");
        ImageIO.setUseCache(false);
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(System.out));
        out.writeInt(WorkerBridge.WORKER_MAGIC);
        out.flush();
        AtomicReference<View> view = new AtomicReference<>(new View(1,0,"demo-main",new Mark(320,180),0,false));
        CountDownLatch startCapture = new CountDownLatch(1);
        Thread input = new Thread(() -> readCommands(out, view, startCapture), "demo-input");
        input.setDaemon(true);
        input.start();
        startCapture.await();

        View previous = null;
        long shownEpoch=0;
        long period = 1_000_000_000L / fps;
        for (;;) {
            long start = System.nanoTime();
            View current=view.get();
            if(current.monitor()){
                synchronized(out){
                    if(current.modeSequence()!=view.get().modeSequence())continue;
                    out.writeByte(0);out.flush();
                }
                previous=current;
                TimeUnit.MILLISECONDS.sleep(250);
                continue;
            }
            boolean changed=!current.equals(previous);
            long paintNs = 0, encodeNs = 0;
            List<Tile> tiles = List.of();
            if (changed) {
                BufferedImage testCard = render(current);
                long paintEnd = System.nanoTime();
                paintNs = paintEnd - start;
                try {
                    tiles = encode(testCard);
                    encodeNs = System.nanoTime() - paintEnd;
                } finally { testCard.flush(); }
            }
            synchronized (out) {
                if(current.epoch()!=view.get().epoch()||current.modeSequence()!=view.get().modeSequence())continue;
                if (changed) {
                    if(shownEpoch!=current.epoch()){
                        new DisplayCatalog(current.epoch(),current.command(),current.display(),SCREENS).write(out);
                        shownEpoch=current.epoch();
                    }
                    out.writeByte(1);
                    out.writeLong(current.modeSequence());
                    out.writeInt(WIDTH);
                    out.writeInt(HEIGHT);
                    out.writeInt(tiles.size());
                    for (Tile tile : tiles) {
                        out.writeInt(tile.x);
                        out.writeInt(tile.y);
                        out.writeInt(tile.width);
                        out.writeInt(tile.height);
                        out.writeInt(tile.png.length);
                        out.write(tile.png);
                    }
                }
                WorkerTimings.sendTick(out, paintNs, encodeNs, changed);
            }
            previous = current;
            long wait = period - (System.nanoTime() - start);
            if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
        }
    }

    private static BufferedImage render(View view) {
        Mark marker=view.marker();
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D paint = image.createGraphics();
        try {
            paint.setColor(new Color(20, 32, 50));
            paint.fillRect(0, 0, WIDTH, HEIGHT);
            paint.setFont(new Font(Font.MONOSPACED, Font.BOLD, 19));
            paint.setColor(Color.WHITE);
            paint.drawString("DEMO - NOT YOUR DESKTOP", 24, 38);
            paint.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 14));
            paint.setColor(new Color(180, 217, 255));
            paint.drawString(view.display()+" - move the marker to test", 24, 62);
            for (int x = 24; x < WIDTH - 24; x += 24) paint.drawLine(x, 90, x, HEIGHT - 14);
            for (int y = 90; y < HEIGHT - 14; y += 24) paint.drawLine(24, y, WIDTH - 24, y);
            paint.setColor(new Color(255, 199, 70));
            paint.fillRect(marker.x - 5, marker.y - 5, 11, 11);
        } finally { paint.dispose(); }
        return image;
    }

    private static List<Tile> encode(BufferedImage testCard) throws IOException {
        List<Tile> tiles = new ArrayList<>(6);
        for (int y = 0; y < HEIGHT; y += TILE) for (int x = 0; x < WIDTH; x += TILE) {
            int w = Math.min(TILE, WIDTH - x), h = Math.min(TILE, HEIGHT - y);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!ImageIO.write(testCard.getSubimage(x, y, w, h), "png", bytes)) throw new IOException("Demo PNG unavailable");
            tiles.add(new Tile(x, y, w, h, bytes.toByteArray()));
        }
        return tiles;
    }

    private static void readCommands(DataOutputStream out, AtomicReference<View> view, CountDownLatch startCapture) {
        try (DataInputStream in = new DataInputStream(System.in)) {
            Set<Integer> keys = new HashSet<>(), buttons = new HashSet<>();
            for (;;) {
                long seq = in.readLong();
                int op = in.readUnsignedByte();
                long expected=0;
                if(op==WorkerBridge.GUARDED_INPUT){expected=in.readLong();op=in.readUnsignedByte();}
                View current=view.get();
                boolean fresh=expected==current.epoch()&&startCapture.getCount()==0;
                switch (op) {
                    case 1 -> {
                        int x = in.readInt(), y = in.readInt();
                        if (fresh) {
                            if (x < 0 || x >= WIDTH || y < 0 || y >= HEIGHT) throw new IOException("Demo input bounds");
                            view.set(new View(current.epoch(),current.command(),current.display(),new Mark(x,y),current.modeSequence(),current.monitor()));
                        }
                    }
                    case 2, 3 -> {
                        int code = in.readInt();
                        Set<Integer> set = op == 2 ? buttons : keys;
                        boolean down=in.readBoolean();
                        if(fresh||expected==0&&!down){if(down)set.add(code);else set.remove(code);}
                    }
                    case 4 -> in.readInt();
                    case 5, 6, WorkerBridge.STOP_CAPTURE -> {
                        if(op==6)in.readUTF();
                        if(op!=6||fresh){keys.clear();buttons.clear();}
                    }
                    case WorkerBridge.SELECT_DISPLAY -> {
                        String id=in.readUTF();
                        if(SCREENS.stream().noneMatch(item->item.id().equals(id)))throw new IOException("Demo display ID");
                        keys.clear();buttons.clear();
                        view.set(new View(current.epoch()+1,seq,id,new Mark(320,180),seq,false));
                    }
                    case WorkerBridge.VIDEO_INPUT_ONLY -> {
                        int value=in.readUnsignedByte();
                        if(value>1||startCapture.getCount()!=0)throw new IOException("Demo mode command");
                        keys.clear();buttons.clear();
                        view.set(new View(current.epoch(),current.command(),current.display(),current.marker(),seq,value==1));
                    }
                    case WorkerBridge.BEGIN_CAPTURE -> {
                        if (startCapture.getCount() == 0) throw new IOException("Demo already started");
                    }
                    default -> throw new IOException("Demo input opcode");
                }
                synchronized (out) {
                    out.writeByte(3);
                    out.writeLong(seq);
                    out.writeInt(keys.size());
                    for (int key : keys) out.writeInt(key);
                    out.writeInt(buttons.size());
                    for (int button : buttons) out.writeInt(button);
                    out.flush();
                }
                if (op == WorkerBridge.BEGIN_CAPTURE) startCapture.countDown();
                if (op == WorkerBridge.STOP_CAPTURE) System.exit(0);
            }
        } catch (IOException end) { System.exit(0); }
    }
}
