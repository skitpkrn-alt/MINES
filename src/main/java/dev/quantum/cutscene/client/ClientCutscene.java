package dev.quantum.cutscene.client;

import dev.quantum.cutscene.QuantumCutscene;
import dev.quantum.cutscene.net.Net;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundSource;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLPaths;
import org.watermedia.api.player.PlayerAPI;
import org.watermedia.api.player.videolan.VideoPlayer;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Mod.EventBusSubscriber(modid = QuantumCutscene.MODID, value = Dist.CLIENT)
public final class ClientCutscene {
    /** เธรดเดียว เพื่อให้เขียนไฟล์ตามลำดับและไม่ทำเกมกระตุก */
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cutscene-io");
        t.setDaemon(true);
        return t;
    });

    private static volatile UUID session;
    private static Net.Offer offer;
    private static URI media;
    private static VideoPlayer player;
    private static long received, playRequested, seekTo;
    private static boolean started;
    private static int percent;

    private static Path cache() {
        return FMLPaths.GAMEDIR.get().resolve("cutscene-cache");
    }

    public static void onOffer(Net.Offer msg) {
        reset();
        session = msg.session();
        offer = msg;

        if (!msg.url().isEmpty()) {
            media = URI.create(msg.url());
            send(Net.Type.READY, 0);
            return;
        }
        if (!msg.hash().matches("[0-9a-f]{64}")) {
            fail("ข้อมูลไฟล์ไม่ถูกต้อง");
            return;
        }
        UUID id = msg.session();
        IO.execute(() -> {
            try {
                Files.createDirectories(cache());
                Path done = file(msg, "");
                if (Files.exists(done) && Files.size(done) == msg.size()) {
                    finish(id, done);
                    return;
                }
                // โหลดต่อจากของเดิมได้ถ้าเคยโหลดค้างไว้
                Path part = file(msg, ".part");
                long have = Files.exists(part) ? Files.size(part) : 0;
                if (have >= msg.size()) {
                    Files.delete(part);
                    have = 0;
                }
                long from = have;
                onMain(id, () -> {
                    received = from;
                    send(Net.Type.NEED, from);
                });
            } catch (IOException e) {
                onMain(id, () -> fail("เขียนไฟล์ไม่ได้: " + e.getMessage()));
            }
        });
    }

    public static void onChunk(Net.Chunk msg) {
        Net.Offer o = offer;
        if (o == null || !msg.session().equals(session) || msg.offset() != received
                || received + msg.data().length > o.size()) return;
        received += msg.data().length;
        percent = (int) (received * 100 / Math.max(1, o.size()));
        long total = received;
        UUID id = session;

        IO.execute(() -> {
            if (!id.equals(session)) return;
            try {
                Path part = file(o, ".part");
                try (RandomAccessFile out = new RandomAccessFile(part.toFile(), "rw")) {
                    out.seek(msg.offset());
                    out.write(msg.data());
                }
                onMain(id, () -> send(Net.Type.ACK, total));
                if (total == o.size()) {
                    if (!sha256(part).equals(o.hash())) {
                        Files.delete(part);
                        throw new IOException("ไฟล์เสียระหว่างโหลด ลองสั่งเล่นใหม่");
                    }
                    Path done = file(o, "");
                    Files.move(part, done, StandardCopyOption.REPLACE_EXISTING);
                    finish(id, done);
                }
            } catch (Exception e) {
                onMain(id, () -> fail(e.getMessage()));
            }
        });
    }

    private static Path file(Net.Offer o, String suffix) {
        return cache().resolve(o.hash() + ".video" + suffix);
    }

    private static void finish(UUID id, Path path) {
        onMain(id, () -> {
            try {
                // ให้ได้รูปแบบ file:///C:/... ที่ VLC อ่านได้
                media = new URI("file", "", path.toAbsolutePath().toUri().getPath(), null);
                send(Net.Type.READY, received);
            } catch (Exception e) {
                fail(e.getMessage());
            }
        });
    }

    public static void onPlay(Net.Play msg) {
        if (!msg.session().equals(session) || media == null || player != null) return;
        Minecraft mc = Minecraft.getInstance();
        if (!PlayerAPI.isReady()) {
            fail("WATERMeDIA โหลด VLC ไม่สำเร็จ");
            return;
        }
        player = new VideoPlayer(mc);
        if (player.raw() == null) {
            player = null;
            fail("สร้างตัวเล่นวิดีโอไม่ได้");
            return;
        }
        seekTo = msg.elapsedMs();
        playRequested = System.currentTimeMillis();
        started = false;
        player.start(media);
        mc.getSoundManager().pause();
        mc.setScreen(new CutsceneScreen());
    }

    public static void onStop(Net.Stop msg) {
        if (msg.session().equals(session)) reset();
    }

    @SubscribeEvent
    public static void tick(TickEvent.ClientTickEvent event) {
        Minecraft mc = Minecraft.getInstance();
        if (event.phase != TickEvent.Phase.END || session == null || mc.player == null) return;

        if (player == null) {
            if (media == null && offer != null && offer.url().isEmpty()) {
                mc.player.displayClientMessage(Component.literal("กำลังโหลดคัตซีน " + percent + "%"), true);
            }
            return;
        }

        // บังคับดู: ถ้ามีหน้าจออื่นมาแทน ให้เปิดกลับ
        if (!(mc.screen instanceof CutsceneScreen)) mc.setScreen(new CutsceneScreen());

        float volume = mc.options.getSoundSourceVolume(SoundSource.MASTER);
        player.setVolume((int) (volume * 100));

        if (player.isPlaying()) {
            started = true;
            if (seekTo > 1000 && player.isSeekAble()) {
                player.seekTo(seekTo);
                seekTo = 0;
            }
        }

        if (started && player.isEnded()) {
            send(Net.Type.DONE, 0);
            reset();
        } else if (!started && System.currentTimeMillis() - playRequested > 20_000) {
            fail("เปิดวิดีโอไม่ได้");
        } else if (started && player.isBroken()) {
            fail("วิดีโอเล่นผิดพลาด");
        }
    }

    @SubscribeEvent
    public static void logout(ClientPlayerNetworkEvent.LoggingOut event) {
        reset();
    }

    static VideoPlayer player() {
        return player;
    }

    private static void fail(String reason) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) mc.player.displayClientMessage(Component.literal("[Cutscene] " + reason), false);
        send(Net.Type.FAILED, 0);
        reset();
    }

    private static void reset() {
        Minecraft mc = Minecraft.getInstance();
        session = null;
        offer = null;
        media = null;
        received = 0;
        percent = 0;
        if (player != null) {
            player.release();
            player = null;
            mc.getSoundManager().resume();
        }
        if (mc.screen instanceof CutsceneScreen) mc.setScreen(null);
    }

    private static void send(Net.Type type, long offset) {
        if (session != null && Minecraft.getInstance().getConnection() != null) {
            Net.CHANNEL.sendToServer(new Net.Status(session, type, offset));
        }
    }

    private static void onMain(UUID id, Runnable task) {
        Minecraft.getInstance().execute(() -> {
            if (id.equals(session)) task.run();
        });
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0; ) digest.update(buffer, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
