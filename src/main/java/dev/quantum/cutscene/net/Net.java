package dev.quantum.cutscene.net;

import dev.quantum.cutscene.QuantumCutscene;
import dev.quantum.cutscene.client.ClientCutscene;
import dev.quantum.cutscene.server.ServerCutscene;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.UUID;

public final class Net {
    private static final String VERSION = "1";
    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(QuantumCutscene.MODID, "main"),
            () -> VERSION, VERSION::equals, VERSION::equals);

    /** url ว่าง = ส่งไฟล์ผ่านเซิร์ฟเวอร์ */
    public record Offer(UUID session, String name, long size, String hash, String url) {}
    public record Chunk(UUID session, long offset, byte[] data) {}
    public record Play(UUID session, long elapsedMs) {}
    public record Stop(UUID session) {}
    /** client -> server */
    public record Status(UUID session, Type type, long offset) {}

    public enum Type { NEED, ACK, READY, DONE, FAILED }

    public static void register() {
        CHANNEL.messageBuilder(Offer.class, 0, NetworkDirection.PLAY_TO_CLIENT)
                .encoder((m, b) -> {
                    b.writeUUID(m.session());
                    b.writeUtf(m.name());
                    b.writeLong(m.size());
                    b.writeUtf(m.hash());
                    b.writeUtf(m.url(), 2048);
                })
                .decoder(b -> new Offer(b.readUUID(), b.readUtf(), b.readLong(), b.readUtf(), b.readUtf(2048)))
                .consumerMainThread((m, ctx) -> {
                    DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () -> ClientCutscene.onOffer(m));
                    ctx.get().setPacketHandled(true);
                }).add();

        CHANNEL.messageBuilder(Chunk.class, 1, NetworkDirection.PLAY_TO_CLIENT)
                .encoder((m, b) -> {
                    b.writeUUID(m.session());
                    b.writeLong(m.offset());
                    b.writeByteArray(m.data());
                })
                .decoder(b -> new Chunk(b.readUUID(), b.readLong(), b.readByteArray()))
                .consumerMainThread((m, ctx) -> {
                    DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () -> ClientCutscene.onChunk(m));
                    ctx.get().setPacketHandled(true);
                }).add();

        CHANNEL.messageBuilder(Play.class, 2, NetworkDirection.PLAY_TO_CLIENT)
                .encoder((m, b) -> {
                    b.writeUUID(m.session());
                    b.writeLong(m.elapsedMs());
                })
                .decoder(b -> new Play(b.readUUID(), b.readLong()))
                .consumerMainThread((m, ctx) -> {
                    DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () -> ClientCutscene.onPlay(m));
                    ctx.get().setPacketHandled(true);
                }).add();

        CHANNEL.messageBuilder(Stop.class, 3, NetworkDirection.PLAY_TO_CLIENT)
                .encoder((Stop m, FriendlyByteBuf b) -> b.writeUUID(m.session()))
                .decoder(b -> new Stop(b.readUUID()))
                .consumerMainThread((m, ctx) -> {
                    DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () -> ClientCutscene.onStop(m));
                    ctx.get().setPacketHandled(true);
                }).add();

        CHANNEL.messageBuilder(Status.class, 4, NetworkDirection.PLAY_TO_SERVER)
                .encoder((m, b) -> {
                    b.writeUUID(m.session());
                    b.writeEnum(m.type());
                    b.writeLong(m.offset());
                })
                .decoder(b -> new Status(b.readUUID(), b.readEnum(Type.class), b.readLong()))
                .consumerMainThread((m, ctx) -> {
                    ServerPlayer player = ctx.get().getSender();
                    if (player != null) ServerCutscene.onStatus(player, m);
                    ctx.get().setPacketHandled(true);
                }).add();
    }

    public static void toPlayer(ServerPlayer player, Object msg) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), msg);
    }
}
