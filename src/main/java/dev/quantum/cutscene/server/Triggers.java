package dev.quantum.cutscene.server;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.*;

/** จุดคัตซีนที่บันทึกไว้กับโลก */
public final class Triggers extends SavedData {
    public static final class Trigger {
        String name, dimension, file;
        double x, y, z, radius;
        boolean repeat;
        /** คนที่ดูแล้ว (โหมด once) */
        final Set<UUID> seen = new HashSet<>();
        /** คนที่ยังยืนอยู่ในระยะ กันเด้งซ้ำรัว ๆ (ไม่บันทึก) */
        final Set<UUID> inside = new HashSet<>();
    }

    final Map<String, Trigger> all = new TreeMap<>();

    static Triggers get(MinecraftServer server) {
        return server.overworld().getDataStorage().computeIfAbsent(Triggers::load, Triggers::new, "quantumcutscene_triggers");
    }

    private static Triggers load(CompoundTag tag) {
        Triggers data = new Triggers();
        for (Tag entry : tag.getList("triggers", Tag.TAG_COMPOUND)) {
            CompoundTag c = (CompoundTag) entry;
            Trigger t = new Trigger();
            t.name = c.getString("name");
            t.dimension = c.getString("dimension");
            t.file = c.getString("file");
            t.x = c.getDouble("x");
            t.y = c.getDouble("y");
            t.z = c.getDouble("z");
            t.radius = c.getDouble("radius");
            t.repeat = c.getBoolean("repeat");
            CompoundTag seen = c.getCompound("seen");
            for (String key : seen.getAllKeys()) t.seen.add(UUID.fromString(key));
            data.all.put(t.name, t);
        }
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag tag) {
        ListTag list = new ListTag();
        for (Trigger t : all.values()) {
            CompoundTag c = new CompoundTag();
            c.putString("name", t.name);
            c.putString("dimension", t.dimension);
            c.putString("file", t.file);
            c.putDouble("x", t.x);
            c.putDouble("y", t.y);
            c.putDouble("z", t.z);
            c.putDouble("radius", t.radius);
            c.putBoolean("repeat", t.repeat);
            CompoundTag seen = new CompoundTag();
            t.seen.forEach(id -> seen.putBoolean(id.toString(), true));
            c.put("seen", seen);
            list.add(c);
        }
        tag.put("triggers", list);
        return tag;
    }
}
