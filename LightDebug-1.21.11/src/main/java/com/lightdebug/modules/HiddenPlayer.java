package com.lightdebug.modules;

import com.lightdebug.LightDebugAddon;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.AbstractChestBlock;
import net.minecraft.block.ShulkerBoxBlock;
import net.minecraft.block.BlockState;
import net.minecraft.block.PressurePlateBlock;
import net.minecraft.entity.Entity;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.network.packet.s2c.play.BlockUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.ItemPickupAnimationS2CPacket;
import net.minecraft.client.network.PlayerListEntry;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.network.packet.s2c.play.BlockBreakingProgressS2CPacket;
import net.minecraft.network.packet.s2c.play.BlockEventS2CPacket;
import net.minecraft.network.packet.s2c.play.WorldEventS2CPacket;
import net.minecraft.network.packet.s2c.play.PlaySoundS2CPacket;
import net.minecraft.sound.SoundCategory;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;

public class HiddenPlayer extends Module {
    private final SettingGroup sg = settings.getDefaultGroup();

    private final Setting<Boolean> sounds = sg.add(new BoolSetting.Builder()
        .name("sound-detect").description("Đánh dấu âm thanh người chơi ở nơi không thấy ai.")
        .defaultValue(true).build());
    private final Setting<Integer> seconds = sg.add(new IntSetting.Builder()
        .name("mark-seconds").defaultValue(15).range(1, 120).sliderRange(1, 60).build());
    private final Setting<SettingColor> playerColor = sg.add(new ColorSetting.Builder()
        .name("player-color").defaultValue(new SettingColor(255, 0, 0, 80)).build());
    private final Setting<SettingColor> soundColor = sg.add(new ColorSetting.Builder()
        .name("sound-color").defaultValue(new SettingColor(180, 0, 255, 80)).build());

    private final Setting<Integer> minScore = sg.add(new IntSetting.Builder()
        .name("min-score").description("Tổng điểm dấu vết để đánh dấu. Cao hơn thì ít báo nhầm.")
        .defaultValue(3).range(1, 20).sliderRange(1, 10).build());

    private record Mark(Vec3d pos, int score, long expires) {}
    // entityId = -1 nếu packet không cho biết ai gây ra
    private record Clue(Vec3d pos, int score, int entityId) {}

    private final Queue<Clue> incoming = new ConcurrentLinkedQueue<>();
    private final List<Mark> marks = new ArrayList<>();

    public HiddenPlayer() {
        super(LightDebugAddon.CATEGORY, "hidden-player", "Tìm người chơi tàng hình, sau tường hoặc phát ra tiếng.");
    }

    @Override
    public void onActivate() { incoming.clear(); marks.clear(); }

    @EventHandler
    private void onPacket(PacketEvent.Receive event) {
        // mc.execute chạy trên luồng chính, trước khi game xử lý packet này
        if (event.packet instanceof ItemPickupAnimationS2CPacket p) {
            mc.execute(() -> {
                if (mc.world == null || mc.world.getEntityById(p.getCollectorEntityId()) != null) return;
                Entity item = mc.world.getEntityById(p.getEntityId());
                if (item != null) incoming.add(new Clue(item.getEntityPos(), 5, -1));
            });
        } else if (event.packet instanceof BlockUpdateS2CPacket p) {
            BlockState state = p.getState();
            if (state.getBlock() instanceof PressurePlateBlock && state.get(PressurePlateBlock.POWERED)) {
                Vec3d pos = Vec3d.ofCenter(p.getPos());
                mc.execute(() -> {
                    if (mc.world != null && !anyEntityNear(pos, null)) incoming.add(new Clue(pos, 4, -1));
                });
            }
        }
        if (event.packet instanceof BlockBreakingProgressS2CPacket p) {
            // Vết nứt khi đang đập khối: bằng chứng mạnh nhất
            incoming.add(new Clue(Vec3d.ofCenter(p.getPos()), 5, p.getEntityId()));
        } else if (event.packet instanceof WorldEventS2CPacket p && p.getEventId() == 2001) {
            // Khối bị phá (cũng có thể do nổ, piston...)
            incoming.add(new Clue(Vec3d.ofCenter(p.getPos()), 2, -1));
        } else if (event.packet instanceof BlockEventS2CPacket p
            && (p.getBlock() instanceof AbstractChestBlock<?> || p.getBlock() instanceof ShulkerBoxBlock)) {
            // Rương hoặc shulker đóng/mở
            incoming.add(new Clue(Vec3d.ofCenter(p.getPos()), 3, -1));
        } else if (sounds.get() && event.packet instanceof PlaySoundS2CPacket p) {
            Vec3d pos = new Vec3d(p.getX(), p.getY(), p.getZ());
            String id = p.getSound().value().id().getPath();
            if (p.getCategory() == SoundCategory.PLAYERS) {
                incoming.add(new Clue(pos, 3, -1));
            } else if (p.getCategory() == SoundCategory.BLOCKS
                && (id.contains("door") || id.contains("chest") || id.contains("barrel") || id.contains("button"))) {
                incoming.add(new Clue(pos, 2, -1));
            }
        }
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc.world == null || mc.player == null) return;
        long now = System.currentTimeMillis();
        marks.removeIf(m -> m.expires() < now);

        if (mc.player.age % 10 == 0) readMobGaze();

        Clue clue;
        while ((clue = incoming.poll()) != null) {
            Clue c = clue;
            // Bỏ qua việc do chính mình làm hoặc do người đang nhìn thấy
            if (c.entityId() != -1 && mc.world.getEntityById(c.entityId()) != null) continue;
            if (mc.world.getPlayers().stream().anyMatch(pl -> pl.getEntityPos().squaredDistanceTo(c.pos()) < 36)) continue;

            // Gộp các dấu vết gần nhau: cộng điểm và dời về vị trí mới nhất
            int score = c.score();
            for (Iterator<Mark> it = marks.iterator(); it.hasNext(); ) {
                Mark m = it.next();
                if (m.pos().squaredDistanceTo(c.pos()) < 64) {
                    score += m.score();
                    it.remove();
                }
            }
            marks.add(new Mark(c.pos(), Math.min(score, 50), now + seconds.get() * 1000L));
        }
    }

    // Hai mob cùng nhìn vào một chỗ trống: có thể có người đứng đó
    private void readMobGaze() {
        List<MobEntity> mobs = new ArrayList<>();
        for (Entity e : mc.world.getEntities()) {
            // Mob nhìn vu vơ thường giữ đầu ngang, nên chỉ lấy mob đang ngước hoặc cúi
            if (e instanceof MobEntity mob && Math.abs(mob.getPitch()) > 3) mobs.add(mob);
        }
        for (int i = 0; i < mobs.size(); i++) {
            for (int j = i + 1; j < mobs.size(); j++) {
                MobEntity a = mobs.get(i), b = mobs.get(j);
                Vec3d p = a.getEyePos(), q = b.getEyePos();
                if (p.squaredDistanceTo(q) > 196) continue;
                Vec3d u = Vec3d.fromPolar(a.getPitch(), a.getHeadYaw());
                Vec3d v = Vec3d.fromPolar(b.getPitch(), b.getHeadYaw());
                // Tìm điểm gần nhau nhất của hai tia nhìn
                Vec3d w = p.subtract(q);
                double uv = u.dotProduct(v), d = 1 - uv * uv;
                if (d < 0.05) continue;
                double t = (uv * v.dotProduct(w) - u.dotProduct(w)) / d;
                double k = (v.dotProduct(w) - uv * u.dotProduct(w)) / d;
                if (t < 1 || t > 8 || k < 1 || k > 8) continue;
                Vec3d x = p.add(u.multiply(t)), y = q.add(v.multiply(k));
                if (x.squaredDistanceTo(y) > 1) continue;
                Vec3d eye = x.add(y).multiply(0.5);
                Vec3d feet = eye.add(0, -1.6, 0);
                if (!anyEntityNear(eye, a) && !anyEntityNear(feet, a)) incoming.add(new Clue(feet, 2, -1));
            }
        }
    }

    private boolean anyEntityNear(Vec3d pos, Entity ignore) {
        for (Entity e : mc.world.getEntities()) {
            if (e != ignore && e.getEntityPos().squaredDistanceTo(pos) < 2.25) return true;
        }
        return false;
    }

    // Số dấu vết đủ điểm / số người có trong tab nhưng không thấy gần đây
    @Override
    public String getInfoString() {
        if (mc.world == null || mc.getNetworkHandler() == null) return null;
        long unseen = 0;
        for (PlayerListEntry e : mc.getNetworkHandler().getPlayerList()) {
            if (mc.world.getPlayerByUuid(e.getProfile().id()) == null) unseen++;
        }
        long found = marks.stream().filter(m -> m.score() >= minScore.get()).count();
        return found + " | tab " + unseen;
    }

    @EventHandler
    private void onRender(Render3DEvent event) {
        if (mc.world == null) return;
        for (PlayerEntity player : mc.world.getPlayers()) {
            if (player == mc.player) continue;
            event.renderer.box(player.getBoundingBox(), playerColor.get(), playerColor.get(), ShapeMode.Both, 0);
        }
        for (Mark m : marks) {
            if (m.score() < minScore.get()) continue;
            Vec3d p = m.pos();
            event.renderer.box(new Box(p.x - 0.5, p.y, p.z - 0.5, p.x + 0.5, p.y + 2, p.z + 0.5),
                soundColor.get(), soundColor.get(), ShapeMode.Both, 0);
        }
    }
}
