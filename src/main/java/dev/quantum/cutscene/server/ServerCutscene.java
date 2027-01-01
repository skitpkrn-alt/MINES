package dev.quantum.cutscene.server;

import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.quantum.cutscene.QuantumCutscene;
import dev.quantum.cutscene.net.Net;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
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
        /** true = เล่นให้ทุกคน คนเข้าใหม่ได้ดูด้วย */
        boolean everyone;
        long playStart;
        final Map<UUID, Viewer> viewers = new HashMap<>();
    }

    /** หลายคัตซีนเล่นพร้อมกันได้ แต่ผู้เล่นหนึ่งคนอยู่ได้แค่อันเดียว */
    private static final Map<UUID, Session> SESSIONS = new LinkedHashMap<>();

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
                                .executes(c -> play(c.getSource(), null, StringArgumentType.getString(c, "file")))))
                .then(Commands.literal("playto")
                        .then(Commands.argument("targets", EntityArgument.players())
                                .then(Commands.argument("file", StringArgumentType.greedyString())
                                        .suggests((c, b) -> SharedSuggestionProvider.suggest(videos(), b))
                                        .executes(c -> play(c.getSource(), EntityArgument.getPlayers(c, "targets"),
                                                StringArgumentType.getString(c, "file"))))))
                .then(Commands.literal("near")
                        .then(Commands.argument("radius", DoubleArgumentType.doubleArg(1, 1000))
                                .then(Commands.argument("file", StringArgumentType.greedyString())
                                        .suggests((c, b) -> SharedSuggestionProvider.suggest(videos(), b))
                                        .executes(c -> near(c.getSource(), DoubleArgumentType.getDouble(c, "radius"),
                                                StringArgumentType.getString(c, "file"))))))
                .then(Commands.literal("trigger")
                        .then(Commands.literal("add")
                                .then(Commands.argument("name", StringArgumentType.word())
                                        .then(Commands.argument("radius", DoubleArgumentType.doubleArg(1, 1000))
                                                .then(mode("once", false))
                                                .then(mode("repeat", true)))))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("name", StringArgumentType.word())
                                        .suggests((c, b) -> SharedSuggestionProvider.suggest(Triggers.get(c.getSource().getServer()).all.keySet(), b))
                                        .executes(c -> edit(c.getSource(), StringArgumentType.getString(c, "name"), true))))
                        .then(Commands.literal("reset")
                                .then(Commands.argument("name", StringArgumentType.word())
                                        .suggests((c, b) -> SharedSuggestionProvider.suggest(Triggers.get(c.getSource().getServer()).all.keySet(), b))
                                        .executes(c -> edit(c.getSource(), StringArgumentType.getString(c, "name"), false))))
                        .then(Commands.literal("list").executes(c -> listTriggers(c.getSource()))))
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

    private static LiteralArgumentBuilder<CommandSourceStack> mode(String label, boolean repeat) {
        return Commands.literal(label)
                .then(Commands.argument("file", StringArgumentType.greedyString())
                        .suggests((c, b) -> SharedSuggestionProvider.suggest(videos(), b))
                        .executes(c -> addTrigger(c.getSource(), StringArgumentType.getString(c, "name"),
                                DoubleArgumentType.getDouble(c, "radius"), repeat, StringArgumentType.getString(c, "file"))));
    }

    private static Path resolve(String name) {
        Path dir = folder().toAbsolutePath().normalize();
        Path path = dir.resolve(name).normalize();
        return path.startsWith(dir) && Files.isRegularFile(path) && isVideo(name) ? path : null;
    }

    private static int addTrigger(CommandSourceStack source, String name, double radius, boolean repeat, String file) {
        if (resolve(file) == null) {
            source.sendFailure(Component.literal("ไม่พบวิดีโอ: " + file));
            return 0;
        }
        Triggers data = Triggers.get(source.getServer());
        Triggers.Trigger t = new Triggers.Trigger();
        t.name = name;
        t.file = file;
        t.radius = radius;
        t.repeat = repeat;
        t.dimension = source.getLevel().dimension().location().toString();
        t.x = source.getPosition().x;
        t.y = source.getPosition().y;
        t.z = source.getPosition().z;
        data.all.put(name, t);
        data.setDirty();
        source.sendSuccess(() -> Component.literal("ตั้งจุด " + name + " ตรงนี้แล้ว รัศมี " + radius + " บล็อก"), true);
        return 1;
    }

    private static int edit(CommandSourceStack source, String name, boolean remove) {
        Triggers data = Triggers.get(source.getServer());
        Triggers.Trigger t = data.all.get(name);
        if (t == null) {
            source.sendFailure(Component.literal("ไม่มีจุดชื่อ " + name));
            return 0;
        }
        if (remove) data.all.remove(name);
        t.seen.clear();
        t.inside.clear();
        data.setDirty();
        source.sendSuccess(() -> Component.literal((remove ? "ลบจุด " : "รีเซ็ตจุด ") + name + " แล้ว"), true);
        return 1;
    }

    private static int listTriggers(CommandSourceStack source) {
        Collection<Triggers.Trigger> all = Triggers.get(source.getServer()).all.values();
        if (all.isEmpty()) source.sendSuccess(() -> Component.literal("ยังไม่มีจุดคัตซีน"), false);
        for (Triggers.Trigger t : all) {
            String text = String.format(Locale.ROOT, "%s: %s ที่ %.0f %.0f %.0f รัศมี %.0f (%s)",
                    t.name, t.file, t.x, t.y, t.z, t.radius, t.repeat ? "repeat" : "once");
            source.sendSuccess(() -> Component.literal(text), false);
        }
        return all.size();
    }

    private static int near(CommandSourceStack source, double radius, String file) {
        List<ServerPlayer> targets = source.getLevel().players().stream()
                .filter(p -> p.position().distanceToSqr(source.getPosition()) <= radius * radius)
                .toList();
        if (targets.isEmpty()) {
            source.sendFailure(Component.literal("ไม่มีผู้เล่นในระยะ"));
            return 0;
        }
        return play(source, targets, file);
    }

    /** targets เป็น null = ทุกคน */
    private static int play(CommandSourceStack source, Collection<ServerPlayer> targets, String name) {
        Path path = resolve(name);
        if (path == null) {
            source.sendFailure(Component.literal("ไม่พบวิดีโอ: " + name));
            return 0;
        }
        begin(source.getServer(), path, name, targets);
        source.sendSuccess(() -> Component.literal("กำลังเตรียมไฟล์ " + name + " ..."), true);
        return 1;
    }

    private static void begin(MinecraftServer server, Path path, String name, Collection<ServerPlayer> targets) {
        Session s = new Session();
        s.name = name;
        s.preparing = true;
        s.everyone = targets == null;
        if (s.everyone) stop();
        Collection<ServerPlayer> chosen = s.everyone ? server.getPlayerList().getPlayers() : targets;
        // จองผู้เล่นไว้ก่อน จะได้ไม่โดนจุดอื่นเด้งซ้อนระหว่างเตรียมไฟล์
        for (ServerPlayer p : chosen) {
            release(server, p.getUUID());
            s.viewers.put(p.getUUID(), new Viewer());
        }
        SESSIONS.put(s.id, s);

        // คำนวณ hash นอกเธรดหลัก ไฟล์ใหญ่จะได้ไม่ทำเซิร์ฟเวอร์ค้าง
        CompletableFuture.supplyAsync(() -> sha256(path)).whenComplete((hash, error) -> server.execute(() -> {
            if (SESSIONS.get(s.id) != s) return;
            try {
                if (error != null) throw new IOException(error);
                s.file = new RandomAccessFile(path.toFile(), "r");
                s.size = s.file.length();
                s.hash = hash;
                s.preparing = false;
                for (UUID id : List.copyOf(s.viewers.keySet())) {
                    ServerPlayer p = server.getPlayerList().getPlayer(id);
                    if (p != null) offer(s, p);
                }
            } catch (IOException e) {
                server.getPlayerList().broadcastSystemMessage(
                        Component.literal("[Cutscene] อ่านไฟล์ไม่ได้: " + name), false);
                end(server, s);
            }
        }));
    }

    /** ดึงผู้เล่นออกจากคัตซีนอันเก่า */
    private static void release(MinecraftServer server, UUID player) {
        for (Session s : SESSIONS.values()) {
            if (s.viewers.remove(player) != null) {
                ServerPlayer p = server.getPlayerList().getPlayer(player);
                if (p != null) Net.toPlayer(p, new Net.Stop(s.id));
            }
        }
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
        s.everyone = true;
        SESSIONS.put(s.id, s);
        source.getServer().getPlayerList().getPlayers().forEach(p -> offer(s, p));
        source.sendSuccess(() -> Component.literal("กำลังเปิดลิงก์ให้ทุกคน"), true);
        return 1;
    }

    private static void offer(Session s, ServerPlayer player) {
        s.viewers.put(player.getUUID(), new Viewer());
        Net.toPlayer(player, new Net.Offer(s.id, s.name, s.size, s.hash, s.url));
    }

    private static int forceStart(CommandSourceStack source) {
        int count = 0;
        for (Session s : SESSIONS.values()) {
            if (s.preparing || s.playing || s.viewers.values().stream().noneMatch(v -> v.ready)) continue;
            start(s, source.getServer());
            count++;
        }
        if (count == 0) source.sendFailure(Component.literal("ยังไม่มีอะไรให้เริ่ม"));
        return count;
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
        Session s = SESSIONS.get(msg.session());
        if (s == null) return;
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
        if (event.phase != TickEvent.Phase.END) return;
        MinecraftServer server = event.getServer();
        if (server.getTickCount() % 10 == 0) checkTriggers(server);
        for (Session s : List.copyOf(SESSIONS.values())) advance(server, s);
    }

    private static void advance(MinecraftServer server, Session s) {
        if (s.preparing) return;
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
            end(server, s);
            return;
        }

        if (s.viewers.isEmpty()) {
            end(server, s);
        } else if (!s.playing && s.viewers.values().stream().allMatch(v -> v.ready)) {
            start(s, server);
        } else if (s.playing && s.viewers.values().stream().allMatch(v -> v.done)) {
            end(server, s);
        }
    }

    private static boolean watching(UUID player) {
        return SESSIONS.values().stream().anyMatch(s -> {
            Viewer v = s.viewers.get(player);
            return v != null && !v.done;
        });
    }

    private static void checkTriggers(MinecraftServer server) {
        Triggers data = Triggers.get(server);
        for (Triggers.Trigger t : data.all.values()) {
            List<ServerPlayer> entered = new ArrayList<>();
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                UUID id = p.getUUID();
                boolean in = p.level().dimension().location().toString().equals(t.dimension)
                        && p.distanceToSqr(t.x, t.y, t.z) <= t.radius * t.radius;
                if (!in) {
                    t.inside.remove(id);
                } else if (!t.inside.contains(id) && !watching(id)) {
                    t.inside.add(id);
                    if (t.repeat || !t.seen.contains(id)) entered.add(p);
                }
            }
            if (entered.isEmpty()) continue;
            Path path = resolve(t.file);
            if (path == null) continue;
            if (!t.repeat) {
                entered.forEach(p -> t.seen.add(p.getUUID()));
                data.setDirty();
            }
            begin(server, path, t.file, entered);
        }
    }

    public static void stop() {
        MinecraftServer server = net.minecraftforge.server.ServerLifecycleHooks.getCurrentServer();
        for (Session s : List.copyOf(SESSIONS.values())) end(server, s);
    }

    private static void end(MinecraftServer server, Session s) {
        SESSIONS.remove(s.id);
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
        if (!(event.getEntity() instanceof ServerPlayer p)) return;
        for (Session s : SESSIONS.values()) {
            if (!s.everyone) continue;
            if (s.preparing) s.viewers.put(p.getUUID(), new Viewer());
            else offer(s, p);
        }
    }

    @SubscribeEvent
    public static void leave(PlayerEvent.PlayerLoggedOutEvent event) {
        SESSIONS.values().forEach(s -> s.viewers.remove(event.getEntity().getUUID()));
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
