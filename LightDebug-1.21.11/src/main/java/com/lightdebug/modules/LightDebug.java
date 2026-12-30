package com.lightdebug.modules;

import com.lightdebug.LightDebugAddon;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.render.RenderUtils;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.BlockState;
import net.minecraft.network.packet.s2c.play.*;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.LightType;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class LightDebug extends Module {
    private final SettingGroup sg = settings.getDefaultGroup();

    private final Setting<Integer> radius = sg.add(new IntSetting.Builder()
        .name("chunk-radius").defaultValue(8).range(1, 32).sliderRange(1, 16).build());
    private final Setting<Integer> maxY = sg.add(new IntSetting.Builder()
        .name("max-y").description("Chỉ tìm từ độ cao này trở xuống (vd 50 để tìm trong hang).")
        .defaultValue(320).range(-64, 320).sliderRange(-64, 320).onChanged(v -> reset()).build());
    private final Setting<Integer> minEmit = sg.add(new IntSetting.Builder()
        .name("min-luminance").defaultValue(1).range(1, 15).sliderRange(1, 15).onChanged(v -> reset()).build());
    private final Setting<Boolean> hidden = sg.add(new BoolSetting.Builder()
        .name("hidden-light").description("Đánh dấu chỗ có ánh sáng nhưng không thấy khối phát sáng.")
        .defaultValue(true).onChanged(v -> reset()).build());
    private final Setting<Integer> hiddenLevel = sg.add(new IntSetting.Builder()
        .name("hidden-min-level").defaultValue(8).range(2, 15).sliderRange(2, 15)
        .visible(hidden::get).onChanged(v -> reset()).build());
    private final Setting<Integer> perTick = sg.add(new IntSetting.Builder()
        .name("chunks-per-tick").description("Giảm nếu bị lag.").defaultValue(2).range(1, 16).sliderRange(1, 8).build());
    private final Setting<Boolean> tracers = sg.add(new BoolSetting.Builder()
        .name("tracers").defaultValue(false).build());
    private final Setting<Integer> maxRender = sg.add(new IntSetting.Builder()
        .name("max-render").defaultValue(5000).range(100, 50000).sliderRange(100, 20000).build());
    private final Setting<SettingColor> side = sg.add(new ColorSetting.Builder()
        .name("side-color").defaultValue(new SettingColor(255, 230, 0, 50)).build());
    private final Setting<SettingColor> line = sg.add(new ColorSetting.Builder()
        .name("line-color").defaultValue(new SettingColor(255, 230, 0, 255)).build());

    private final Map<Long, List<BlockPos>> found = new HashMap<>();
    // Packet đến từ luồng mạng nên dùng set an toàn đa luồng
    private final Set<Long> dirty = ConcurrentHashMap.newKeySet();
    private final Set<Long> scanned = new HashSet<>();
    private int timer;

    public LightDebug() {
        super(LightDebugAddon.CATEGORY, "light-debug", "Tìm mọi nguồn sáng trong các chunk đã tải.");
    }

    @Override
    public void onActivate() { reset(); }

    @Override
    public void onDeactivate() { reset(); }

    private void reset() {
        found.clear();
        scanned.clear();
        dirty.clear();
    }

    @Override
    public String getInfoString() {
        return String.valueOf(found.values().stream().mapToInt(List::size).sum());
    }

    @EventHandler
    private void onPacket(PacketEvent.Receive event) {
        if (event.packet instanceof LightUpdateS2CPacket p) {
            dirty.add(ChunkPos.toLong(p.getChunkX(), p.getChunkZ()));
        } else if (event.packet instanceof ChunkDataS2CPacket p) {
            dirty.add(ChunkPos.toLong(p.getChunkX(), p.getChunkZ()));
        } else if (event.packet instanceof BlockUpdateS2CPacket p) {
            dirty.add(ChunkPos.toLong(p.getPos().getX() >> 4, p.getPos().getZ() >> 4));
        } else if (event.packet instanceof ChunkDeltaUpdateS2CPacket p) {
            p.visitUpdates((pos, state) -> dirty.add(ChunkPos.toLong(pos.getX() >> 4, pos.getZ() >> 4)));
        }
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc.world == null || mc.player == null) return;

        // Quét lại toàn bộ mỗi 10 giây
        if (++timer >= 200) {
            timer = 0;
            scanned.clear();
        }

        ChunkPos center = mc.player.getChunkPos();
        int r = radius.get();
        found.keySet().removeIf(k -> {
            ChunkPos c = new ChunkPos(k);
            return Math.abs(c.x - center.x) > r || Math.abs(c.z - center.z) > r
                || mc.world.getChunkManager().getWorldChunk(c.x, c.z, false) == null;
        });
        scanned.retainAll(found.keySet());

        int budget = perTick.get();
        // Quét từ gần ra xa
        for (int d = 0; d <= r && budget > 0; d++) {
            for (int x = -d; x <= d && budget > 0; x++) {
                for (int z = -d; z <= d && budget > 0; z++) {
                    if (Math.max(Math.abs(x), Math.abs(z)) != d) continue;
                    WorldChunk chunk = mc.world.getChunkManager().getWorldChunk(center.x + x, center.z + z, false);
                    if (chunk == null) continue;
                    long key = chunk.getPos().toLong();
                    boolean changed = dirty.remove(key);
                    if (!changed && scanned.contains(key)) continue;
                    found.put(key, scan(chunk));
                    scanned.add(key);
                    budget--;
                }
            }
        }
    }

    private List<BlockPos> scan(WorldChunk chunk) {
        List<BlockPos> result = new ArrayList<>();
        ChunkSection[] sections = chunk.getSectionArray();
        BlockPos.Mutable pos = new BlockPos.Mutable();
        BlockPos.Mutable near = new BlockPos.Mutable();

        for (int i = 0; i < sections.length; i++) {
            int baseY = chunk.sectionIndexToCoord(i) << 4;
            if (baseY > maxY.get()) break;
            ChunkSection section = sections[i];
            boolean hasEmitter = section.hasAny(s -> s.getLuminance() >= minEmit.get());
            if (!hasEmitter && !hidden.get()) continue;

            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16 && baseY + y <= maxY.get(); y++) {
                    for (int z = 0; z < 16; z++) {
                        BlockState state = section.getBlockState(x, y, z);
                        pos.set(chunk.getPos().getStartX() + x, baseY + y, chunk.getPos().getStartZ() + z);
                        if (state.getLuminance() >= minEmit.get()) {
                            result.add(pos.toImmutable());
                        } else if (hidden.get() && state.getLuminance() == 0 && isHiddenSource(pos, near)) {
                            result.add(pos.toImmutable());
                        }
                    }
                }
            }
        }
        return result;
    }

    // Ô sáng hơn hoặc bằng cả 6 ô xung quanh mà không tự phát sáng: nguồn sáng bị giấu
    private boolean isHiddenSource(BlockPos pos, BlockPos.Mutable near) {
        int level = mc.world.getLightLevel(LightType.BLOCK, pos);
        if (level < hiddenLevel.get()) return false;
        for (Direction dir : Direction.values()) {
            near.set(pos, dir);
            if (mc.world.getLightLevel(LightType.BLOCK, near) > level) return false;
            if (mc.world.getBlockState(near).getLuminance() > 0) return false;
        }
        return true;
    }

    @EventHandler
    private void onRender(Render3DEvent event) {
        int count = 0;
        for (List<BlockPos> list : found.values()) {
            for (BlockPos p : list) {
                if (count++ >= maxRender.get()) return;
                event.renderer.box(p, side.get(), line.get(), ShapeMode.Both, 0);
                if (tracers.get()) {
                    event.renderer.line(RenderUtils.center.x, RenderUtils.center.y, RenderUtils.center.z,
                        p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5, line.get());
                }
            }
        }
    }
}
