package dev.quantum.cutscene.server;

import com.mojang.brigadier.arguments.StringArgumentType;
import dev.quantum.cutscene.QuantumCutscene;
import dev.quantum.cutscene.net.Net;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLPaths;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

@Mod.EventBusSubscriber(modid = QuantumCutscene.MODID)
public final class ServerCutscene {
    private static final int CHUNK = 256 * 1024;
    private static final long WINDOW = 4L * 1024 * 1024;   // ข้อมูลค้างส่งสูงสุดต่อคน
    private static final int CHUNKS_PER_TICK = 4;          // สูงสุดประมาณ 20 MB/s ต่อคน

    private static final class Viewer {
        long sent, acked;
        boolean downloading, ready, done;
    }

    private static final class Session {
        final UUID id = UUID.randomUUID();
        String name, url = "", hash = "";
        long size;
        RandomAccessFile file;
        boolean preparing, playing;
        long playStart;
        final Map<UUID, Viewer> viewers = new HashMap<>();
    }

    private static Session current;

    private static Path folder() {
        Path dir = FMLPaths.GAMEDIR.get().resolve("cutscenes");
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return dir;
    }

    private static List<String> videos() {
        try (Stream<Path> files = Files.list(folder())) {
            return files.map(p -> p.getFileName().toString()).filter(ServerCutscene::isVideo).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static boolean isVideo(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".mp4") || n.endsWith(".webm") || n.endsWith(".mkv");
    }

    @SubscribeEvent
    public static void commands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("cutscene")
                .requires(s -> s.hasPermission(2))
                .then(Commands.literal("play")
                        .then(Commands.argument("file", StringArgumentType.greedyString())
                                .suggests((c, b) -> SharedSuggestionProvider.suggest(videos(), b))
                                .executes(c -> play(c.getSource(), StringArgumentType.getString(c, "file")))))
                .then(Commands.literal("url")
                        .then(Commands.argument("link", StringArgumentType.greedyString())
                                .executes(c -> url(c.getSource(), StringArgumentType.getString(c, "link")))))
                .then(Commands.literal("start").executes(c -> forceStart(c.getSource())))
                .then(Commands.literal("stop").executes(c -> {
                    stop();
                    c.getSource().sendSuccess(() -> Component.literal("หยุดคัตซีนแล้ว"), true);
                    return 1;
                }))
                .then(Commands.literal("list").executes(c -> {
                    List<String> list = videos();
                    String text = list.isEmpty() ? "ยังไม่มีวิดีโอใน " + folder() : String.join(", ", list);
                    c.getSource().sendSuccess(() -> Component.literal(text), false);
                    return list.size();
                })));
    }

    private static int play(CommandSourceStack source, String name) {
        Path dir = folder().toAbsolutePath().normalize();
        Path path = dir.resolve(name).normalize();
        if (!path.startsWith(dir) || !Files.isRegularFile(path) || !isVideo(name)) {
            source.sendFailure(Component.literal("ไม่พบวิดีโอ: " + name));
            return 0;
        }
        stop();
        Session s = new Session();
        s.name = name;
        s.preparing = true;
        current = s;
        MinecraftServer server = source.getServer();
        source.sendSuccess(() -> Component.literal("กำลังเตรียมไฟล์ " + name + " ..."), true);

        // คำนวณ hash นอกเธรดหลัก ไฟล์ใหญ่จะได้ไม่ทำเซิร์ฟเวอร์ค้าง
        CompletableFuture.supplyAsync(() -> sha256(path)).whenComplete((hash, error) -> server.execute(() -> {
            if (current != s) return;
            try {
                if (error != null) throw new IOException(error);
                s.file = new RandomAccessFile(path.toFile(), "r");
                s.size = s.file.length();
                s.hash = hash;
                s.preparing = false;
                server.getPlayerList().getPlayers().forEach(p -> offer(s, p));
            } catch (IOException e) {
                source.sendFailure(Component.literal("อ่านไฟล์ไม่ได้: " + e.getMessage()));
                stop();
            }
        }));
        return 1;
    }

    private static int url(CommandSourceStack source, String link) {
        try {
            String scheme = URI.create(link).getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) {
            source.sendFailure(Component.literal("ใช้ได้เฉพาะลิงก์ http/https"));
            return 0;
        }
        stop();
        Session s = new Session();
        s.name = "url";
        s.url = link;
        current = s;
        source.getServer().getPlayerList().getPlayers().forEach(p -> offer(s, p));
        source.sendSuccess(() -> Component.literal("กำลังเปิดลิงก์ให้ทุกคน"), true);
        return 1;
    }

    private static void offer(Session s, ServerPlayer player) {
        s.viewers.put(player.getUUID(), new Viewer());
        Net.toPlayer(player, new Net.Offer(s.id, s.name, s.size, s.hash, s.url));
    }

    private static int forceStart(CommandSourceStack source) {
        Session s = current;
        if (s == null || s.preparing || s.playing || s.viewers.values().stream().noneMatch(v -> v.ready)) {
            source.sendFailure(Component.literal("ยังไม่มีอะไรให้เริ่ม"));
            return 0;
        }
        start(s, source.getServer());
        return 1;
    }

    private static void start(Session s, MinecraftServer server) {
        s.playing = true;
        s.playStart = System.currentTimeMillis();
        s.viewers.forEach((id, v) -> {
            ServerPlayer p = server.getPlayerList().getPlayer(id);
            if (p != null && v.ready) Net.toPlayer(p, new Net.Play(s.id, 0));
        });
    }

    public static void onStatus(ServerPlayer player, Net.Status msg) {
        Session s = current;
        if (s == null || !s.id.equals(msg.session())) return;
        Viewer v = s.viewers.get(player.getUUID());
        if (v == null) return;
        long offset = Math.max(0, Math.min(msg.offset(), s.size));
        switch (msg.type()) {
            case NEED -> {
                v.sent = v.acked = offset;
                v.downloading = true;
            }
            case ACK -> v.acked = Math.max(v.acked, offset);
            case READY -> {
                v.ready = true;
                v.downloading = false;
                if (s.playing) Net.toPlayer(player, new Net.Play(s.id, System.currentTimeMillis() - s.playStart));
            }
            case DONE -> v.done = true;
            case FAILED -> {
                s.viewers.remove(player.getUUID());
                player.server.getPlayerList().broadcastSystemMessage(
                        Component.literal("[Cutscene] " + player.getScoreboardName() + " เล่นวิดีโอไม่ได้"), false);
            }
        }
    }

    @SubscribeEvent
    public static void tick(TickEvent.ServerTickEvent event) {
        Session s = current;
        if (event.phase != TickEvent.Phase.END || s == null || s.preparing) return;
        MinecraftServer server = event.getServer();

        try {
            for (Map.Entry<UUID, Viewer> e : s.viewers.entrySet()) {
                Viewer v = e.getValue();
                ServerPlayer p = server.getPlayerList().getPlayer(e.getKey());
                if (p == null || !v.downloading) continue;
                for (int i = 0; i < CHUNKS_PER_TICK && v.sent < s.size && v.sent - v.acked < WINDOW; i++) {
                    byte[] data = new byte[(int) Math.min(CHUNK, s.size - v.sent)];
                    s.file.seek(v.sent);
                    s.file.readFully(data);
                    Net.toPlayer(p, new Net.Chunk(s.id, v.sent, data));
                    v.sent += data.length;
                }
            }
        } catch (IOException e) {
            stop();
            return;
        }

        if (s.viewers.isEmpty()) {
            stop();
        } else if (!s.playing && s.viewers.values().stream().allMatch(v -> v.ready)) {
            start(s, server);
        } else if (s.playing && s.viewers.values().stream().allMatch(v -> v.done)) {
            stop();
        }
    }

    public static void stop() {
        Session s = current;
        if (s == null) return;
        current = null;
        MinecraftServer server = net.minecraftforge.server.ServerLifecycleHooks.getCurrentServer();
        if (server != null) {
            for (UUID id : s.viewers.keySet()) {
                ServerPlayer p = server.getPlayerList().getPlayer(id);
                if (p != null) Net.toPlayer(p, new Net.Stop(s.id));
            }
        }
        try {
            if (s.file != null) s.file.close();
        } catch (IOException ignored) {
        }
    }

    @SubscribeEvent
    public static void join(PlayerEvent.PlayerLoggedInEvent event) {
        if (current != null && !current.preparing && event.getEntity() instanceof ServerPlayer p) offer(current, p);
    }

    @SubscribeEvent
    public static void leave(PlayerEvent.PlayerLoggedOutEvent event) {
        if (current != null) current.viewers.remove(event.getEntity().getUUID());
    }

    @SubscribeEvent
    public static void stopping(ServerStoppingEvent event) {
        stop();
    }

    private static String sha256(Path path) {
        try (InputStream in = Files.newInputStream(path)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0; ) digest.update(buffer, 0, n);
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
