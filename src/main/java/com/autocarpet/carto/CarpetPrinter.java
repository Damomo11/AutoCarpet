package com.autocarpet.carto;

import com.autocarpet.util.Chat;
import com.autocarpet.util.InvUtils;
import com.autocarpet.util.PlaceUtils;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownExperienceBottle;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 投影打印机 (移植自 Lotus af 打印机的「投影打印」模式, 供制图师调用)。
 * 从 litematica 原理图世界读取目标方块, 用 gameMode.useItemOn 放置,
 * 含放置范围(4.5 格内可达性)、朝向、失败冷却与防抖。
 */
public class CarpetPrinter {
    private static final Logger LOG = LoggerFactory.getLogger(CarpetPrinter.class);
    private static final Minecraft mc = Minecraft.getInstance();

    private final CartographerModule module;

    private boolean active;
    private WorldSchematic schematicWorld;
    /** 已选好面的待放置目标 (af.w) */
    private final List<PrintTarget> pending = new ArrayList<>();
    /** 位置 -> 放置失败冷却 (af.v) */
    private final Map<BlockPos, Integer> cooldowns = new HashMap<>();
    /** 扫描轮转游标 (af.x) */
    private int scanCursor;

    public CarpetPrinter(CartographerModule module) {
        this.module = module;
    }

    public boolean isActive() {
        return this.active;
    }

    /** 激活 (Lotus aw_0.e / af.a): 若未激活则开启, 并获取原理图世界 */
    public void activate() {
        this.schematicWorld = SchematicWorldHandler.getSchematicWorld();
        if (this.schematicWorld == null) {
            Chat.warning("未加载投影");
            this.active = false;
            return;
        }
        this.active = true;
    }

    /** 停用 (Lotus aw_0.f / af.onDeactivate) */
    public void deactivate() {
        if (this.active) {
            this.active = false;
        }
        this.reset();
    }

    /** 重置计数与队列 (Lotus af.b) */
    public void reset() {
        this.pending.clear();
        this.cooldowns.clear();
        this.scanCursor = 0;
    }

    /** 每 tick 驱动 (Lotus af.onTickPost) */
    public void tick() {
        if (!this.active) return;
        this.cooldowns.replaceAll((pos, ticks) -> ticks - 1);
        this.cooldowns.entrySet().removeIf(entry -> entry.getValue() <= 0);
        if (mc.player == null || mc.level == null) return;
        try {
            double range = Math.min(module.printerRange.get(), mc.player.blockInteractionRange());
            List<PrintTarget> list = this.collectTargets(mc.player.getEyePosition(), range);
            this.scan(list, range);
            this.place();
        } catch (Exception exception) {
            LOG.error("printer tick error", exception);
            Chat.error("打印出错: %s", exception.getMessage());
        } finally {
            this.pending.clear();
        }
    }

    // ------------------------------------------------------------------
    // 收集目标 (Lotus af.z, 投影打印模式)
    // ------------------------------------------------------------------

    private List<PrintTarget> collectTargets(Vec3 eye, double range) {
        double maxDistSq = range * range;
        ArrayList<PrintTarget> result = new ArrayList<>();
        for (BlockPos pos : module.printPositions(eye, range)) {
            if (!DataManager.getRenderLayerRange().isPositionWithinRange(pos)) continue;
            double distSq = eye.distanceToSqr(Vec3.atCenterOf(pos));
            if (distSq > maxDistSq) continue;
            BlockState current = mc.level.getBlockState(pos);
            if (PlaceUtils.isSolid(current) || !current.canBeReplaced() || this.cooldowns.containsKey(pos)) continue;
            BlockState state = this.schematicWorld.getBlockState(pos);
            if (state.isAir() || state.getBlock() == current.getBlock() || !(state.getBlock().asItem() instanceof BlockItem)) continue;
            result.add(new PrintTarget(pos, distSq, state));
        }
        if (module.printerNearest.get()) result.sort(Comparator.comparingDouble(target -> target.dist));
        return result;
    }

    // ------------------------------------------------------------------
    // 扫描: 挑出本 tick 要放的位置 (Lotus af.a(List<ab_0>))
    // ------------------------------------------------------------------

    private void scan(List<PrintTarget> list, double range) {
        if (list.isEmpty()) {
            this.scanCursor = 0;
            return;
        }
        int budget = module.faceCheckLimit.get();
        int size = list.size();
        int advanced = 0;
        for (int i = 0; i < size && budget > 0; i++) {
            PrintTarget target = list.get((this.scanCursor + i) % size);
            advanced++;
            BlockPos pos = target.pos;
            if (findInventorySlot(target.state.getBlock().asItem()) < 0 || entityBlocks(pos, target.state)) continue;
            budget--;
            Direction side = PlaceUtils.findPlaceSide(pos, range);
            if (side == null) continue;
            target.side = side;
            this.pending.add(target);
            if (this.pending.size() >= module.printerCount.get()) break;
        }
        this.scanCursor = module.printerNearest.get() && !this.pending.isEmpty() ? 0 : (this.scanCursor + advanced) % size;
    }

    // ------------------------------------------------------------------
    // 放置 (Lotus af.v)
    // ------------------------------------------------------------------

    private void place() {
        for (PrintTarget target : this.pending) {
            BlockPos pos = target.pos;
            BlockState state = target.state;
            Block block = state.getBlock();
            int slot = findInventorySlot(block.asItem());
            if (slot < 0) continue;
            InvUtils.swapWithSelected(slot);
            try {
                if (block instanceof SlabBlock) {
                    PlaceUtils.placeSlab(pos, state);
                } else if (block instanceof StairBlock) {
                    PlaceUtils.placeStair(pos, state);
                } else if (state.hasProperty(BlockStateProperties.FACING)) {
                    PlaceUtils.placeWithFacing(state, block, pos, BlockStateProperties.FACING, target.side);
                } else if (state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
                    PlaceUtils.placeWithFacing(state, block, pos, BlockStateProperties.HORIZONTAL_FACING, target.side);
                } else if (state.hasProperty(BlockStateProperties.FACING_HOPPER)) {
                    PlaceUtils.placeWithFacing(state, block, pos, BlockStateProperties.FACING_HOPPER, target.side);
                } else {
                    PlaceUtils.placeViaNeighbor(pos, target.side);
                }
                int timeout = module.placeTimeout.get();
                if (timeout > 0) this.cooldowns.put(pos, timeout);
            } finally {
                InvUtils.swapWithSelected(slot);
            }
            InvUtils.sendClosePacket();
        }
    }

    // ------------------------------------------------------------------
    // 工具 (Lotus ar_0.f / ar_0.e / at_0.a)
    // ------------------------------------------------------------------

    /** 在主物品栏和快捷栏找可交换的物品。 */
    private static int findInventorySlot(Item item) {
        if (item == net.minecraft.world.item.Items.AIR || mc.player == null) return -1;
        for (int i = 0; i < InvUtils.MAIN_SIZE; i++) {
            if (mc.player.getInventory().getItem(i).getItem() == item) return i;
        }
        return -1;
    }

    /** 放置位置是否被实体挡住 (Lotus at_0.a(BlockPos, BlockState)) */
    private static boolean entityBlocks(BlockPos pos, BlockState state) {
        VoxelShape shape = state.getCollisionShape(mc.level, pos);
        if (shape.isEmpty()) return false;
        shape = shape.move(pos.getX(), pos.getY(), pos.getZ());
        AABB box = new AABB(pos);
        List<Entity> entities = mc.level.getEntities((Entity) null, box,
                entity -> entity.isAlive() && !(entity instanceof ItemEntity)
                        && !(entity instanceof ExperienceOrb)
                        && !(entity instanceof ThrownExperienceBottle)
                        && !(entity instanceof Arrow)
                        && !(entity instanceof EndCrystal));
        for (Entity entity : entities) {
            if (Shapes.joinIsNotEmpty(shape, Shapes.create(entity.getBoundingBox()), BooleanOp.AND)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 打印目标 (Lotus c + ab_0)
    // ------------------------------------------------------------------
    static class PrintTarget {
        final BlockPos pos;
        final double dist;
        final BlockState state;
        Direction side;

        PrintTarget(BlockPos pos, double dist, BlockState state) {
            this.pos = pos;
            this.dist = dist;
            this.state = state;
        }
    }
}
