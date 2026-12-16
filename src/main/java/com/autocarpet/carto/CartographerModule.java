package com.autocarpet.carto;

import com.autocarpet.util.GameScreens;
import com.mojang.blaze3d.platform.InputConstants;
import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.event.events.PathEvent;
import baritone.api.event.listener.AbstractGameEventListener;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.process.ICustomGoalProcess;
import baritone.api.utils.IInputOverrideHandler;
import baritone.api.utils.input.Input;
import com.autocarpet.module.Module;
import com.autocarpet.module.Setting;
import com.autocarpet.util.BlockActions;
import com.autocarpet.util.Chat;
import com.autocarpet.util.FindItemResult;
import com.autocarpet.util.InvUtils;
import com.autocarpet.util.Names;
import com.autocarpet.util.PlaceUtils;
import com.autocarpet.util.Rotations;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacementManager;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import net.minecraft.client.CameraType;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.inventory.AnvilScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundRenameItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AnvilMenu;
import net.minecraft.world.inventory.CartographyTableMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.ShulkerBoxMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.MapPostProcessing;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.saveddata.maps.MapId;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * 制图师 (以 Lotus-19-p8 w_0 为权威源码逐状态移植, 基类链 ar/an/z_0 已并入本类)。
 * <p>
 * 流程 (与原版一致): 加载投影 -> READY -> 扫描行需求「开始打印第[N]行」-> CHECK_BACKPACK
 * -> TAKE_ITEM (补地毯) -> 补完后 SUPPLY (前往补给: 空地图/玻璃板/铁砧/经验瓶)
 * -> NEXT (打印机打印地毯画) -> 全部行打印完 finishAll「地毯打印完毕, 开始绘制地图」
 * -> SUPPLY -> DRAW 绘制空地图 -> LOCK 制图台锁定 -> NAME 铁砧命名 (原版 USE 态)
 * -> PUT 放入成品 -> PUT_VERIFY 关箱原地等 5 秒复检背包 (仍有成品回 PUT 继续放)
 * -> 确认放空后收尾 (移除投影/归档 momomap/加载下一张, 「暂停一会, 等待水收回...」)。
 * 投影原点必须是地图画的左上角 (128x128, 每 128 格一张地图)。
 */
public class CartographerModule extends Module implements AbstractGameEventListener {
    private static final net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();

    // ------------------------------------------------------------------
    // Baritone / litematica 静态资源 (Lotus an + s_0.l)
    // ------------------------------------------------------------------
    private static final IBaritone baritone = BaritoneAPI.getProvider().getPrimaryBaritone();
    private static final ICustomGoalProcess goalProcess = baritone.getCustomGoalProcess();
    private static final Settings baritoneSettings = BaritoneAPI.getSettings();
    private static final SchematicPlacementManager placementManager = DataManager.getSchematicPlacementManager();
    /** 一张地图 128x128 */
    private static final int MAP_SIZE = 128;
    /** 移动保护距离 */
    private static final int MAX_PATH_DISTANCE = 1000;
    /** 开箱重试基础间隔 (服务器卡顿时过快开箱会失败, 失败后倍增) */
    private static final long OPEN_BASE_BACKOFF_MS = 1000;
    /** 开箱重试上限: 基础间隔倍增 2 次后达到, 之后一直按此间隔重试 */
    private static final long OPEN_MAX_BACKOFF_MS = 4000;
    /** 开箱后等待容器内容同步的基础时间 (tick), 失败倍增, 上限为 4 倍 */
    private static final int DWELL_BASE_TICKS = 10;
    /** 放入成品后关箱原地复检的等待时间 (tick), 100 = 5 秒 */
    private static final int PUT_VERIFY_TICKS = 100;
    /** 打印停滞持续多久触发模块整体重启 (tick), 1200 = 1 分钟 */
    private static final int PRINT_STUCK_RESTART_TICKS = 1200;
    /** 对齐无进展多久后放弃对齐放行打印 (tick), 40 = 2 秒 */
    private static final int ALIGN_GIVE_UP_TICKS = 40;

    // ------------------------------------------------------------------
    // 状态机 (Lotus ag_0, 只保留制图师用到的状态)
    // ------------------------------------------------------------------
    public enum State {
        /** 无事可做 */
        NONE,
        /** 破坏挡路的方块 */
        BREAK,
        /** 延迟后关闭界面并跳转 */
        CLOSE_SCREEN,
        /** 初始化完成, 开始新的一行 */
        READY,
        /** baritone 寻路中 */
        WALKING,
        /** 打印当前行的下一个位置 */
        NEXT,
        /** 启动打印机继续打印 */
        OPEN_PRINTER,
        /** 前往补给箱 (红石标记) 拿空地图/玻璃板/铁砧/经验瓶 (原版 G) */
        SUPPLY,
        /** 绘制空地图 */
        DRAW,
        /** 制图台锁定地图 */
        LOCK,
        LOCK_VERIFY,
        /** 放入成品地图 */
        PUT,
        /** 放入后确认: 关箱原地等待 5 秒再复检背包, 仍有成品则回 PUT 继续放 */
        PUT_VERIFY,
        /** 背包整理 (合并同物品未满叠腾出空槽, 完成后回 TAKE_ITEM) */
        SORT,
        /** 铁砧命名成品地图 (原版 USE/au_0.I) */
        NAME,
        /** 加载下一张投影 */
        LOAD_SCHEMATIC,
        /** 检查背包缺哪些地毯 */
        CHECK_BACKPACK,
        /** 前往地毯补给箱补货 */
        TAKE_ITEM
    }

    // ------------------------------------------------------------------
    // 设置
    // ------------------------------------------------------------------
    public final Setting.Int printRange;
    public final Setting.Int extraSupply;
    public final Setting.Int pauseTicks;
    public final Setting.Str schematicDir;
    public final Setting.Str schematicNames;
    public final Setting.Bool initSetting;
    public final Setting.Bool autoName;
    public final Setting.Int namingDelay;
    public final Setting.Int actionDelay;
    public final Setting.Int restartDelay;
    public final Setting.Bool turning;
    public final Setting.Bool randomView;
    public final Setting.Int toggleKey;
    public final Setting.Int configKey;
    // 打印机设置 (Lotus af)
    public final Setting.Int printerRange;
    public final Setting.Int printerCount;
    public final Setting.Int placeTimeout;
    public final Setting.Int faceCheckLimit;
    public final Setting.Bool printerNearest;
    // 反反作弊 (Lotus an.e, 可配置化)
    public final Setting.Double randomLooking;
    public final Setting.Double randomLooking113;

    // ------------------------------------------------------------------
    // 状态机字段 (Lotus aj/an: n/o/p/q/r/s + 重启调度)
    // ------------------------------------------------------------------
    private State state = State.NONE;
    private State pendingState;
    private State delayedState = State.NONE;
    private int pendingTransitionTicks;
    private BooleanSupplier delayedCondition = () -> true;
    private final Map<State, Runnable> handlers = new HashMap<>();
    private int restartTimer;
    private State restartTarget;

    // ------------------------------------------------------------------
    // NEXT 卡住计数与寻路兜底 (独立版保底出口, 原版无)
    // ------------------------------------------------------------------
    private int nextRow = -1;
    private int nextColumn = -1;
    private int nextStuckTicks;
    /** 打印停滞首次告警的 tick (持续 1 分钟未恢复则整体重启模块), -1 表示当前未停滞 */
    private long printStuckSinceTick = -1L;
    private int walkingTicks;
    private GoalNear walkingGoal;
    private BlockPos walkingPosition;

    // ------------------------------------------------------------------
    // 通用字段 (Lotus u_0)
    // ------------------------------------------------------------------
    private int delayTicks;
    private boolean openSent;
    private long lastOpenTime;
    private BlockPos lastOpenPos;
    private int invCursor;
    private int containerCursor;

    // ------------------------------------------------------------------
    // 制图师字段 (Lotus s_0)
    // ------------------------------------------------------------------
    private BlockPos mapOrigin;
    private ClientLevel initializedLevel;
    private BlockPos mapCenter;
    private BlockPos supplyChest;
    private BlockPos outputChest;
    private BlockPos cartographyTable;
    private final Map<Item, List<BlockPos>> supplyPoints = new HashMap<>();
    private final List<List<BlockPos>> rows = new LinkedList<>();
    private final Map<Item, Integer> needed = new HashMap<>();
    private final Map<Item, Integer> missing = new HashMap<>();
    private Item supplyItem;
    private int supplyAmount;
    private BlockPos supplyTarget;
    /** SUPPLY 完成后的去向: 打印前补物资时为 NEXT, 绘图流程中为 DRAW (原版恒为 DRAW) */
    private State supplyReturn = State.DRAW;
    private final Deque<BlockPos> obstacles = new ArrayDeque<>();
    private BlockPos breakTarget;
    private WorldSchematic schematicWorld;
    private int rowIndex;
    private int columnIndex;
    private BlockPos anchor;
    private BlockPos anvilPos;
    private String mapName;

    private Path currentQueueFile;
    private SchematicPlacement currentPlacement;
    private String currentMapBaseName;
    private int scanCooldown;
    private Path stableCandidate;
    private long stableSize = -1L;
    private long stableModified = Long.MIN_VALUE;
    private int stableTicks;
    private int outputFailCount;
    /** 本轮成品地图是否已完成锁定 (客户端地图数据不可靠, 锁定状态由状态机自己跟踪) */
    private boolean mapLocked;
    private MapId taskMapId;
    private Set<MapId> mapsBeforeAction;
    private int emptyMapsBeforeDraw;
    private long mapActionTick;
    private boolean mapDepositAttempted;
    /** 模块自增 tick 计数 */
    private long tickCounter;
    /** 当前容器菜单打开时的 tick, -1 表示未跟踪 */
    private long menuOpenTick = -1L;
    /** 开箱后等待内容同步的时间 (tick): 首次正常, 失败倍增, 上限 4 倍 */
    private int containerDwellTicks;
    /** 容器连续扫描不到目标物品的次数 */
    private int emptyScanFails;
    /** 上一次尝试放入时的背包成品地图数, 用于判断点击是否生效 */
    private int lastPutCount = -1;
    /** 放入重试间隔 (tick): 首次正常, 失败倍增, 倍增 2 次后达到上限 */
    private int putRetryTicks;
    /** 输出箱已满的连续等待轮数 (控制等待日志频率) */
    private int putFullWaits;
    /** 开箱重试间隔 (ms): 基础 1s, 失败倍增, 上限 4s */
    private long openBackoffMs = OPEN_BASE_BACKOFF_MS;
    private boolean previousAntiCheat;
    private double previousRandomLooking;
    private double previousRandomLooking113;
    private boolean previousAllowBreak;
    private boolean previousAllowPlace;
    private boolean baritoneSettingsCaptured;
    /** activate 时自动切到第三人称背面视角 (原版开始打印时的行为), deactivate 时还原 */
    private boolean cameraSwitched;
    /** 本轮会话中加载失败、已跳过的投影文件 */
    private final Set<Path> skippedFiles = new HashSet<>();

    /** alignToBlockCenter 是否正在按移动键 (26.3 服务器禁止伪造坐标, 对齐改用真实按键) */
    private boolean aligning;
    /** 本次对齐达到过的最小水平距离 (用于判断对齐是否仍有进展) */
    private double alignBestDist = Double.MAX_VALUE;
    /** 对齐无进展的连续 tick 数 (超过上限就放行打印, 绝不永久卡在对齐里) */
    private int alignStuckTicks;

    /** 投影打印机 (Lotus af 的投影打印模式) */
    public final CarpetPrinter printer = new CarpetPrinter(this);

    private static Field anvilNameField;

    public CartographerModule() {
        super("制图师", "自动打印地图画(仅地毯), 需要搭配制图平台使用, 投影原点必须是左上角");
        // ---- 设置 (Lotus s_0 + aj + u_0 + af) ----
        this.printRange = this.intSetting("打印范围", "每次打印的行宽(格), 1-64", 2, 1, 64);
        this.extraSupply = this.intSetting("额外补货量", "补货时, 至少多补的数量", 32, 0, 64);
        this.pauseTicks = this.intSetting("暂停时间(tick)", "画完一张后的暂停时间", 200, 0, 2000);
        this.schematicDir = this.str("投影路径(相对)", "内部兼容设置；队列固定使用 schematics/momomap", "momomap");
        this.schematicNames = this.str("投影名称", "内部兼容设置；队列从 momomap 自动发现", "");
        this.initSetting = this.bool("初始化", "使用前需要先初始化", false);
        this.initSetting.onChanged = () -> this.onInitSettingChanged();
        this.autoName = this.bool("自动命名", "自动将成品地图画按投影名称命名", true);
        this.namingDelay = this.intSetting("命名延迟(tick)", "命名地图后的等待时间", 200, 0, 2000);
        this.actionDelay = this.intSetting("延迟", "操作之间的间隔延迟(tick)", 5, 0, 40);
        this.restartDelay = this.intSetting("重启延时(秒)", "出错重启的延时(秒)", 2, 1, 200);
        this.turning = this.bool("转向", "打印和寻路时调整视角", false);
        this.randomView = this.bool("随机视角", "启用随机视角抖动", false);
        this.toggleKey = this.intSetting("快捷键", "切换制图师的按键", InputConstants.KEY_RCONTROL, 0, 512);
        this.configKey = this.intSetting("配置页快捷键", "打开配置界面的按键, 无表示未绑定", 0, 0, 512);
        this.printerRange = this.intSetting("打印·放置范围(格)", "打印机搜索放置位置的范围", 4, 1, 128);
        this.printerCount = this.intSetting("打印·数量(每tick)", "打印机每tick放置的数量", 5, 1, 16);
        this.placeTimeout = this.intSetting("打印·放置超时", "同一位置失败后冷却 tick", 20, 0, 100);
        this.faceCheckLimit = this.intSetting("打印·面校验上限", "每tick进行射线面校验的最大次数", 16, 1, 64);
        this.printerNearest = this.bool("打印·优先近处", "开启后优先打印离玩家近的方块", true);
        this.randomLooking = this.doubleSetting("随机视角幅度", "随机视角的偏移角度", 0.01, 0.0, 10.0);
        this.randomLooking113 = this.doubleSetting("随机视角幅度(大)", "大角度随机视角的偏移角度", 2.0, 0.0, 30.0);
        // ---- 状态注册表 (Lotus s_0 构造器) ----
        this.register(State.NONE, () -> {
        });
        this.register(State.WALKING, () -> {
        });
        this.register(State.CLOSE_SCREEN, this::closeScreenTransition);
        this.register(State.LOAD_SCHEMATIC, this::loadSchematic);
        this.register(State.CHECK_BACKPACK, this::checkBackpack);
        this.register(State.TAKE_ITEM, this::takeItem);
        this.register(State.READY, this::onReady);
        this.register(State.NEXT, this::onNext);
        this.register(State.BREAK, this::onBreak);
        this.register(State.OPEN_PRINTER, this::onOpenPrinter);
        this.register(State.SUPPLY, this::onSupply);
        this.register(State.DRAW, this::onDraw);
        this.register(State.LOCK, this::onLock);
        this.register(State.LOCK_VERIFY, this::onLockVerify);
        this.register(State.PUT, this::onPut);
        this.register(State.PUT_VERIFY, this::onPutVerify);
        this.register(State.SORT, this::onSort);
        this.register(State.NAME, this::onName);
        // ---- baritone 事件 (Lotus an 构造器) ----
        baritone.getGameEventHandler().registerEventListener(this);
    }

    private void register(State state, Runnable handler) {
        this.handlers.put(state, handler);
    }

    // ==================================================================
    // 生命周期
    // ==================================================================

    @Override
    public void onActivate() {
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            this.enabled = false;
            Chat.warning("请先进入世界再启动制图师");
            return;
        }
        Chat.info("制图师已开启");
        if (this.initializedLevel != mc.level) {
            Chat.warning("启动前没有初始化, 自动初始化");
            this.init();
            if (this.initializedLevel != mc.level) {
                Chat.warning("自动初始化失败");
                this.toggle();
                return;
            }
        }
        // Capture Baritone globals so disabling this module never changes another user's settings.
        if (!this.baritoneSettingsCaptured) {
            this.previousAntiCheat = baritoneSettings.antiCheatCompatibility.value;
            this.previousRandomLooking = baritoneSettings.randomLooking.value;
            this.previousRandomLooking113 = baritoneSettings.randomLooking113.value;
            this.previousAllowBreak = baritoneSettings.allowBreak.value;
            this.previousAllowPlace = baritoneSettings.allowPlace.value;
            this.baritoneSettingsCaptured = true;
        }
        baritoneSettings.antiCheatCompatibility.value = true;
        baritoneSettings.randomLooking.value = this.randomView.get() ? this.randomLooking.get() : 0.0;
        baritoneSettings.randomLooking113.value = this.randomView.get() ? this.randomLooking113.get() : 0.0;
        baritoneSettings.allowBreak.value = false;
        baritoneSettings.allowPlace.value = false;
        Rotations.configure(this.turning.get(), this.randomView.get());
        // 原版开始打印时自动切第三人称背面视角; 只在当前是第一人称时切换并记录, 停用时还原, 不覆盖用户 F5 偏好
        if (mc.player != null && mc.options.getCameraType() == CameraType.FIRST_PERSON) {
            mc.options.setCameraType(CameraType.THIRD_PERSON_BACK);
            this.cameraSwitched = true;
        }
        Chat.warning("延迟启动...");
        this.delayedRestart(State.LOAD_SCHEMATIC);
    }

    @Override
    public void onDeactivate() {
        Chat.warning("制图师已关闭");
        this.state = State.NONE;
        this.cancelRestart();
        this.releaseAlignmentKeys();
        baritone.getPathingBehavior().cancelEverything();
        if (this.baritoneSettingsCaptured) {
            baritoneSettings.antiCheatCompatibility.value = this.previousAntiCheat;
            baritoneSettings.randomLooking.value = this.previousRandomLooking;
            baritoneSettings.randomLooking113.value = this.previousRandomLooking113;
            baritoneSettings.allowBreak.value = this.previousAllowBreak;
            baritoneSettings.allowPlace.value = this.previousAllowPlace;
            this.baritoneSettingsCaptured = false;
        }
        if (this.cameraSwitched) {
            mc.options.setCameraType(CameraType.FIRST_PERSON);
            this.cameraSwitched = false;
        }
        this.printer.deactivate();
        BlockActions.stopBreaking();
        this.removeCurrentPlacement();
        this.resetRunState();
        Rotations.setEnabled(false);
    }

    /** 真实视角只允许在 baritone 寻路行走 (WALKING) 时转动; 打印相关状态一律不动真实视角 */
    public boolean isWalkingState() {
        return this.state == State.WALKING;
    }

    public void checkWorld() {
        if (this.initializedLevel == null || this.initializedLevel == mc.level) return;
        if (this.enabled) this.toggle();
        this.clearPlatform();
        this.currentQueueFile = null;
        this.stableCandidate = null;
        this.stableTicks = 0;
        this.scanCooldown = 0;
    }

    @Override
    public void onTick() {
        this.tickCounter++;
        if (this.scanCooldown > 0) this.scanCooldown--;
        // Keep Baritone's globals aligned while active, including changes made in the screen.
        baritoneSettings.antiCheatCompatibility.value = true;
        baritoneSettings.randomLooking.value = this.randomView.get() ? this.randomLooking.get() : 0.0;
        baritoneSettings.randomLooking113.value = this.randomView.get() ? this.randomLooking113.get() : 0.0;
        Rotations.configure(this.turning.get(), this.randomView.get());
        // 重启调度 (Lotus aj.d 的 ScheduledFuture 改为 tick 计时)
        if (this.restartTimer > 0) {
            this.restartTimer--;
            if (this.restartTimer == 0) {
                Chat.info("启动");
                this.state = this.restartTarget;
            }
        }
        if (mc.player == null || mc.level == null) return;
        // 非寻路状态不得残留任何真实视角目标 (放置/破坏一律走 PlaceUtils 静默旋转)
        if (this.state != State.WALKING) Rotations.clearTarget();
        // 任何界面打开时: 松开对齐移动键, 打印机停手 (状态机照常跑, 开容器/命名必须点界面)
        if (GameScreens.current(mc) != null) {
            this.releaseAlignmentKeys();
        }
        if (this.state == State.WALKING) this.tickWalking();
        if (this.tickDelay()) {
            Runnable handler = this.handlers.get(this.state);
            if (handler == null) {
                Chat.warning("未处理状态 : %s", this.state);
                this.toggle();
                return;
            }
            try {
                handler.run();
            } catch (Throwable throwable) {
                throwable.printStackTrace();
                // 挂机模式: 偶发异常 (卡顿/瞬时的空指针等) 不停机, 节流后从原状态恢复
                Chat.error("发生未知异常 : %s, 稍后从 [%s] 状态恢复", throwable.getMessage(), this.state);
                this.restart(this.state);
                return;
            }
        }
        // 打印机独立于状态机运行 (Lotus aj.onTickPost), 且在状态机之后 (原版 TickEvent.Pre -> Post 顺序),
        // 状态机被延迟跳过时打印机照常运行; 界面打开时停手 (26.3 服务器上界面交互期间放方块会与移动包冲突)
        if (GameScreens.current(mc) == null) this.printer.tick();
    }

    @Override
    public void onPathEvent(PathEvent event) {
        if (this.enabled && this.state == State.WALKING && event == PathEvent.AT_GOAL) this.completeWalking();
    }

    private void tickWalking() {
        if (this.completeWalking()) return;
        BlockPos feet = mc.player.blockPosition();
        if (!feet.equals(this.walkingPosition)) {
            this.walkingPosition = feet;
            this.walkingTicks = 0;
        } else if (++this.walkingTicks >= 100) {
            this.walkingTicks = 0;
            Chat.warning("寻路停滞, 重新寻路");
            goalProcess.setGoalAndPath(this.walkingGoal);
        }
    }

    private boolean completeWalking() {
        if (mc.player == null || this.initializedLevel != mc.level || this.walkingGoal == null
                || this.pendingState == null) return false;
        BlockPos feet = mc.player.blockPosition();
        if (!this.walkingGoal.isInGoal(feet.getX(), feet.getY(), feet.getZ())) return false;
        this.state = this.pendingState;
        this.pendingState = null;
        this.walkingGoal = null;
        this.walkingPosition = null;
        this.walkingTicks = 0;
        return true;
    }

    // ==================================================================
    // 基础设施 (Lotus aj/u_0/an 并入)
    // ==================================================================

    /** 延迟计时 (Lotus u_0.c): 返回 false 表示本 tick 跳过 */
    private boolean tickDelay() {
        if (this.delayTicks > 0) {
            this.delayTicks--;
            return false;
        }
        return true;
    }

    /** 重载默认延迟 (Lotus u_0.k) */
    private void k() {
        this.delayTicks = this.actionDelay.get();
    }

    /** 设置自定义延迟 (Lotus u_0.d) */
    private void d(int ticks) {
        this.delayTicks = ticks;
    }

    /** 重试间隔: 首次为 base, 每次失败倍增, 倍增 2 次后达到 base*4 上限并保持 */
    private int doubledDelay(int current, int base) {
        int b = Math.max(1, base);
        if (current <= 0) return b;
        return Math.min(current * 2, b * 4);
    }

    /** 剩余延迟 (Lotus u_0.l) */
    public int getDelayTicks() {
        return this.delayTicks;
    }

    // ---- baritone 寻路 (Lotus an) ----

    private void pathTo(BlockPos pos, int range, State then, String message) {
        double dist = mc.player.position().distanceTo(Vec3.atCenterOf(pos));
        if (dist > MAX_PATH_DISTANCE) {
            Chat.warning("移动距离超过1000格, 功能关闭");
            this.toggle();
            return;
        }
        if (dist > range) {
            if (message != null) Chat.info(message);
            this.pendingState = then;
            this.startPath(pos, range);
        } else {
            this.state = then;
        }
    }

    private void pathTo(BlockPos pos, int range, State then) {
        this.pendingState = then;
        this.startPath(pos, range);
    }

    private void startPath(BlockPos pos, int range) {
        this.releaseAlignmentKeys();   // 换目标前不得残留对齐移动键, 否则会和寻路按键打架
        this.state = State.WALKING;
        this.walkingGoal = new GoalNear(pos, range);
        this.walkingPosition = mc.player.blockPosition();
        this.walkingTicks = 0;
        goalProcess.setGoalAndPath(this.walkingGoal);
    }

    // ---- 重启调度 (Lotus aj.d/A/B) ----

    private void delayedRestart(State target) {
        this.delayedRestart(target, this.restartDelay.get());
    }

    private void delayedRestart(State target, int seconds) {
        this.cancelRestart();
        GameType mode = mc.gameMode.getPlayerMode();
        if (mode == GameType.SPECTATOR || mode == GameType.ADVENTURE) return;
        this.restartTimer = seconds * 20;
        this.restartTarget = target;
    }

    private void cancelRestart() {
        this.restartTimer = 0;
        this.restartTarget = null;
    }

    /** 关闭容器 + 延迟重启 (Lotus s_0.e) */
    private void restart(State target) {
        this.restart(target, this.restartDelay.get());
    }

    /** 关闭容器 + 按指定秒数延迟重启 (输出箱已满等需要长冷却的场景) */
    private void restart(State target, int seconds) {
        InvUtils.closeContainer();
        this.state = State.NONE;
        this.delayedRestart(target, seconds);
    }

    /**
     * 整体重启模块: 等效于用户连按两次快捷键 (先关闭再开启)。
     * 打印停滞的自救手段 (换位/重启 NEXT) 连续 1 分钟无法恢复时触发;
     * 完整走 onDeactivate (关界面/停寻路/停打印机/还原设置) + onActivate (延迟重新加载投影从头打印)。
     */
    private void restartModule() {
        Chat.warning("打印停滞持续超过 1 分钟, 重启制图师");
        this.printStuckSinceTick = -1;
        this.toggle();
        this.toggle();
    }

    // ---- 延迟跳转 (Lotus aj.a/b/c/y) ----

    private void delayedTransition(State target) {
        this.delayedState = target;
        this.state = State.CLOSE_SCREEN;
    }

    private void delayedTransitionIf(State target, BooleanSupplier condition) {
        this.delayedCondition = condition;
        this.delayedTransition(target);
        this.k();
    }

    /** CLOSE_SCREEN 处理器 (Lotus aj.y, 也会被 s_0.C 直接调用) */
    private void closeScreenTransition() {
        if (!this.delayedCondition.getAsBoolean()) {
            this.k();
            return;
        }
        InvUtils.closeContainer();
        if (this.delayedState != null) this.state = this.delayedState;
        if (this.pendingTransitionTicks > 0) {
            this.d(this.pendingTransitionTicks);
            this.pendingTransitionTicks = 0;
        } else {
            this.k();
        }
    }

    /** 直接失败: 提示并停止 (Lotus aj.a(String)) */
    private void failState(String message) {
        Chat.warning(message);
        this.state = State.NONE;
        this.delayedState = State.NONE;
    }

    // ---- 容器打开 (Lotus u_0.a/b/c) ----

    private void openContainer(BlockPos pos, Consumer<AbstractContainerMenu> consumer) {
        this.openContainer(pos, null, consumer);
    }

    private void openContainer(BlockPos pos, Direction side, Consumer<AbstractContainerMenu> consumer) {
        AbstractContainerMenu menu = mc.player.containerMenu;
        if (menu instanceof InventoryMenu || !pos.equals(this.lastOpenPos)) {
            this.attemptOpen(pos, side);
        } else if (menu instanceof ChestMenu || menu instanceof ShulkerBoxMenu) {
            if (this.openSent) {
                // 箱子刚打开: 记录打开时刻, 先等内容同步再操作 (开箱->关箱太快会点在空容器上)
                this.openSent = false;
                this.openBackoffMs = OPEN_BASE_BACKOFF_MS;
                this.menuOpenTick = this.tickCounter;
            }
            if (this.menuOpenTick < 0) this.menuOpenTick = this.tickCounter;
            if (this.tickCounter - this.menuOpenTick < this.containerDwellTicks) {
                this.k();   // 服务器卡顿时等内容刷出来再点击
                return;
            }
            consumer.accept(menu);
        } else {
            this.openSent = false;
            this.openBackoffMs = OPEN_BASE_BACKOFF_MS;
            InvUtils.closeContainer();
            Chat.warning("打开的容器错误");
            this.k();
        }
    }

    private void attemptOpen(BlockPos pos, Direction side) {
        long now = System.currentTimeMillis();
        if (!this.openSent || now - this.lastOpenTime > this.openBackoffMs) {
            if (this.openSent) {
                // 上一次 use 包后箱子没打开 (服务器卡顿), 重试间隔倍增: 1s -> 2s -> 4s (上限)
                this.openBackoffMs = Math.min(this.openBackoffMs * 2, OPEN_MAX_BACKOFF_MS);
            }
            // 开容器前先停寻路: 界面开着时 baritone 再推玩家会与开箱交互/移动包冲突
            this.releaseAlignmentKeys();
            baritone.getPathingBehavior().cancelEverything();
            if (side == null) {
                PlaceUtils.openAuto(pos);
            } else {
                PlaceUtils.openFacing(pos, side);
            }
            this.openSent = true;
            this.lastOpenTime = now;
            this.lastOpenPos = pos.immutable();
        }
        this.k();
    }

    // ---- 物品扫描 (Lotus u_0 的轮转扫描) ----

    /** 轮转扫描背包 (Lotus u_0.a(Predicate)) */
    private ItemStack scanInventory(Predicate<ItemStack> predicate) {
        Inventory inventory = mc.player.getInventory();
        int start = this.invCursor;
        int end = MAIN_INVENTORY_SIZE - 1;
        do {
            this.invCursor = this.invCursor >= end ? 0 : ++this.invCursor;
            ItemStack stack = inventory.getItem(this.invCursor);
            if (stack.isEmpty() || !predicate.test(stack)) continue;
            return stack;
        } while (this.invCursor != start);
        return ItemStack.EMPTY;
    }

    /** 轮转扫描当前容器窗口槽位 (Lotus u_0.b(Predicate)) */
    private ItemStack scanContainer(Predicate<ItemStack> predicate) {
        AbstractContainerMenu menu = mc.player.containerMenu;
        int slots = this.containerSlotCount();
        for (int visited = 0; visited < slots; visited++) {
            this.containerCursor = (this.containerCursor + 1) % slots;
            ItemStack stack = menu.getSlot(this.containerCursor).getItem();
            if (stack.isEmpty() || !predicate.test(stack)) continue;
            return stack;
        }
        return ItemStack.EMPTY;
    }

    private static final int MAIN_INVENTORY_SIZE = 36;

    /** 容器自身槽位数 (不含玩家背包) (Lotus u_0.n) */
    private int containerSlotCount() {
        if (mc.player.containerMenu instanceof InventoryMenu) {
            return mc.player.containerMenu.slots.size() - MAIN_INVENTORY_SIZE - 1;
        }
        return mc.player.containerMenu.slots.size() - MAIN_INVENTORY_SIZE;
    }

    /** 上次轮转扫描的背包槽位 (Lotus u_0.s) */
    private int invScanSlot() {
        return this.invCursor;
    }

    /** 上次轮转扫描的容器窗口槽位 (Lotus u_0.u) */
    private int containerScanSlot() {
        return this.containerCursor;
    }

    /** 第一个空背包槽位 (Lotus u_0.o) */
    private int firstEmptyInvSlot() {
        Inventory inventory = mc.player.getInventory();
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            if (inventory.getItem(i).isEmpty()) return i;
        }
        return -1;
    }

    /** 背包是否已满 (Lotus u_0.q) */
    private boolean inventoryFull() {
        Inventory inventory = mc.player.getInventory();
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            if (inventory.getItem(i).isEmpty()) return false;
        }
        return true;
    }

    // ---- 位置助手 (Lotus aj/u_0/s_0) ----

    /** 玩家距离方块中心 (Lotus aj.a(BlockPos,double)) */
    private boolean fartherThan(BlockPos pos, double dist) {
        return mc.player.position().distanceTo(Vec3.atCenterOf(pos)) > dist;
    }

    /**
     * 玩家是否已贴近容器: 8 邻格或上下 1 格内即视为可直接交互。
     * 原先按欧氏距离 <= 1.0 判定, 但玩家站在箱子侧邻 (约 1.12) 或斜邻 (约 2.06)
     * 时永远不满足, 而寻路目标 GoalNear(range 0) 在上方方块不可站立时只能停在邻格,
     * 导致无限"前往放入成品"循环、箱子始终打不开 (偶现)。
     */
    private boolean nearContainer(BlockPos pos) {
        int dx = Math.abs(mc.player.getBlockX() - pos.getX());
        int dy = Math.abs(mc.player.getBlockY() - pos.getY());
        int dz = Math.abs(mc.player.getBlockZ() - pos.getZ());
        return dx <= 1 && dy <= 1 && dz <= 1;
    }

    /** 眼睛距离方块中心 (Lotus aj.b(BlockPos,double)) */
    private boolean eyeFartherThan(BlockPos pos, double dist) {
        return mc.player.getEyePosition().distanceTo(Vec3.atCenterOf(pos)) > dist;
    }

    /** 低处方块抬高到玩家脚部高度 (Lotus s_0.e(BlockPos)) */
    private BlockPos raiseToPlayerY(BlockPos pos) {
        int playerY = mc.player.getBlockY();
        return pos.getY() < playerY ? new BlockPos(pos.getX(), playerY, pos.getZ()) : pos;
    }

    // ==================================================================
    // 状态处理器 (Lotus s_0)
    // ==================================================================

    /** LOAD_SCHEMATIC: load the oldest stable direct child of schematics/momomap. */
    private void loadSchematic() {
        if (this.currentQueueFile == null || !Files.isRegularFile(this.currentQueueFile)) {
            this.currentQueueFile = null;
            this.scanQueue();
            if (this.currentQueueFile == null) return;
        }
        Path path = this.currentQueueFile;
        // A new download may reuse an archived job's name. Avoid the global path-keyed cache.
        String fileName = path.getFileName().toString();
        LitematicaSchematic schematic = LitematicaSchematic.createFromFile(path.getParent(), fileName);
        if (schematic == null) {
            Chat.warning("投影文件加载失败, 已跳过: %s", path.getFileName());
            this.skipCurrentFile(path);
            return;
        }
        String base = fileName.substring(0, fileName.length() - ".litematic".length());
        this.currentMapBaseName = base;
        this.mapName = base;
        this.currentPlacement = SchematicPlacement.createFor(schematic, this.mapOrigin, base, true, true);
        placementManager.addSchematicPlacement(this.currentPlacement, false);
        placementManager.setSelectedSchematicPlacement(this.currentPlacement);
        Chat.info("加载投影: %s", path.getFileName());
        this.goReady();
    }

    /** 加载失败时跳过该文件: 尽量移入 momomap/failed, 否则内存跳过, 然后继续下一个任务 */
    private void skipCurrentFile(Path path) {
        this.currentQueueFile = null;
        this.stableCandidate = null;
        this.stableTicks = 0;
        this.scanCooldown = 0;
        try {
            SchematicQueue.archive(path.getParent(), path, "failed");
        } catch (IOException moveFailure) {
            if (Files.exists(path)) this.skippedFiles.add(path);
        }
    }

    /** READY (Lotus w) */
    private void onReady() {
        this.resetRunState();   // T()
        this.rowIndex = 0;
        this.columnIndex = 0;
        this.schematicWorld = SchematicWorldHandler.getSchematicWorld();
        this.startPrinter();   // Q()
        this.scanRowRequirements();   // K()
    }

    /**
     * 水平对齐到锚点方块中心 (X+0.5, Z+0.5)。
     * 原版由 baritone 寻路把玩家停在方块中心再打印; 独立版寻路可能停在方块边缘,
     * 边缘站位到角落方块中心的距离会超出可及范围导致打不到。
     * 26.3 起服务器不接受伪造坐标 (setPos 的位置包服务端预测不了会被踢),
     * 改用真实移动键走过去: 把方向分解到当前视角的前/右轴; 距离小于 0.6 格时
     * 按住潜行 (30% 速度) 防走过头; 偏差 <=0.15 格松键返回 true。
     */
    private boolean alignToBlockCenter(BlockPos pos) {
        // 界面开着时绝不按移动键 (会把界面交互搞乱)
        if (GameScreens.current(mc) != null) {
            this.releaseAlignmentKeys();
            return false;
        }
        double dx = pos.getX() + 0.5 - mc.player.getX();
        double dz = pos.getZ() + 0.5 - mc.player.getZ();
        double dist = Math.sqrt(dx * dx + dz * dz);
        if (dist <= 0.15) {
            this.releaseAlignmentKeys();
            this.alignBestDist = Double.MAX_VALUE;
            this.alignStuckTicks = 0;
            return true;
        }
        // 对齐无进展保护: 距离不再缩小 (被方块挡住/卡住) 时计数, 超时后放弃对齐放行打印,
        // 否则脚下没打印的方块会把玩家永远卡在对齐循环里 (表现为一直蹲着不动)
        if (dist < this.alignBestDist - 0.01) {
            this.alignBestDist = dist;
            this.alignStuckTicks = 0;
        } else if (++this.alignStuckTicks > ALIGN_GIVE_UP_TICKS) {
            this.releaseAlignmentKeys();
            this.alignBestDist = Double.MAX_VALUE;
            this.alignStuckTicks = 0;
            Chat.warning("对齐无进展, 放弃对齐继续打印");
            return true;
        }
        this.aligning = true;
        // 目标方向按当前视角分解到前/左移动轴
        // (视角向量: (-sin(yaw), cos(yaw)); MOVE_LEFT 沿其左手方向 (+cos, +sin) 推导)
        float yawRad = mc.player.getYRot() * ((float) Math.PI / 180.0f);
        float sin = (float) Math.sin(yawRad);
        float cos = (float) Math.cos(yawRad);
        double forward = dx * -sin + dz * cos;
        double left = dx * cos + dz * sin;
        IInputOverrideHandler inputs = baritone.getInputOverrideHandler();
        inputs.setInputForceState(Input.MOVE_FORWARD, forward > 0.1);
        inputs.setInputForceState(Input.MOVE_BACK, forward < -0.1);
        inputs.setInputForceState(Input.MOVE_LEFT, left > 0.1);
        inputs.setInputForceState(Input.MOVE_RIGHT, left < -0.1);
        // 距离近时按住潜行 (30% 速度) 防走过头
        inputs.setInputForceState(Input.SNEAK, dist < 0.6);
        return false;
    }

    /** 松开对齐用过的全部移动键 (模块关闭/离开 NEXT/界面打开时强制调用) */
    private void releaseAlignmentKeys() {
        this.alignBestDist = Double.MAX_VALUE;
        this.alignStuckTicks = 0;
        if (!this.aligning) return;
        this.aligning = false;
        IInputOverrideHandler inputs = baritone.getInputOverrideHandler();
        inputs.setInputForceState(Input.MOVE_FORWARD, false);
        inputs.setInputForceState(Input.MOVE_BACK, false);
        inputs.setInputForceState(Input.MOVE_LEFT, false);
        inputs.setInputForceState(Input.MOVE_RIGHT, false);
        inputs.setInputForceState(Input.SNEAK, false);
    }

    /** NEXT (Lotus x): 巡检当前位置, 决定打印/移动/破坏; 原版 do-while 在同一 tick 内推进空锚点 */
    private void onNext() {
        // 离开 NEXT 时不得残留对齐移动键
        if (this.state != State.NEXT) this.releaseAlignmentKeys();
        // 卡住计数: 同一行同一列连续多次进入仍无进展时, 走兜底出口 (绝不无限卡死)
        if (this.nextRow == this.rowIndex && this.nextColumn == this.columnIndex) {
            this.nextStuckTicks++;
        } else {
            this.nextStuckTicks = 0;
            this.printStuckSinceTick = -1;   // 锚点推进说明打印已恢复, 清掉停滞计时
            this.nextRow = this.rowIndex;
            this.nextColumn = this.columnIndex;
        }
        if (this.rowIndex < 0 || this.rowIndex >= this.rows.size()) {
            this.scanRowRequirements();   // K()
            return;
        }
        List<BlockPos> row;
        List<BlockPos> toPlace = null;
        do {
            row = this.rows.get(this.rowIndex);
            // 边界防御: 任何情况下不允许 -1/越界下标进入取值
            if (this.columnIndex < 0) this.columnIndex = 0;
            if (this.columnIndex >= row.size()) {
                this.scanRowRequirements();   // K()
                return;
            }
            this.anchor = row.get(this.columnIndex);
            List<BlockPos> crossSection = this.crossSection(this.anchor);   // a(O)
            toPlace = new ArrayList<>(crossSection.size());
            for (BlockPos pos : crossSection) {
                BlockState schematicState = this.schematicWorld.getBlockState(pos);
                if (schematicState.isAir()) continue;
                BlockState realState = mc.level.getBlockState(pos);
                if (schematicState.getBlock().asItem() == realState.getBlock().asItem()) continue;
                if (!realState.isAir() && realState.getBlock() != Blocks.WATER) {
                    this.obstacles.add(pos);
                    continue;
                }
                toPlace.add(pos);
            }
            if (!this.obstacles.isEmpty()) {
                this.state = State.BREAK;
                return;
            }
            if (!toPlace.isEmpty()) break;
            this.columnIndex++;
        } while (this.columnIndex < row.size());
        if (toPlace.isEmpty()) {
            this.scanRowRequirements();   // K()
            return;
        }
        AABB playerBox = mc.player.getBoundingBox();
        if (!playerBox.intersects(new AABB(this.anchor))) {
            this.pathTo(this.anchor, 0, State.NEXT);
            return;
        }
        // 已进入锚点方块: 先水平对齐到方块中心 (X+0.5, Z+0.5) 再开始放置 (对齐前不打印)
        if (!this.alignToBlockCenter(this.anchor)) {
            this.nextStuckTicks = 0;   // 对齐本身就是进展, 不计入卡住
            return;
        }
        boolean allCarried = true;
        BlockPos candidate = null;
        for (BlockPos pos : toPlace) {
            BlockState schematicState = this.schematicWorld.getBlockState(pos);
            Item item = schematicState.getBlock().asItem();
            ItemStack have = this.scanInventory(stack -> stack.getItem() == item);
            if (have.isEmpty()) {
                Chat.info("缺少物品, 重新检查物品量");
                this.scanRowRequirements();   // K()
                return;
            }
            if (playerBox.intersects(new AABB(pos))) continue;
            allCarried = false;
            if (this.rowIndex % 2 == 0) {
                if (pos.getX() >= this.anchor.getX() - this.printRange.get()) continue;
                candidate = pos;
            } else {
                if (pos.getX() <= this.anchor.getX() + this.printRange.get()) continue;
                candidate = pos;
            }
        }
        if (allCarried) {
            Chat.info("可能挡住脚下了, 尝试移动");
            int[] offsets;
            if (this.rowIndex % 2 == 0) {
                offsets = new int[]{-1, -2, 1, 2};
            } else {
                offsets = new int[]{1, 1, -2};
            }
            for (int offset : offsets) {
                BlockPos standPos = this.anchor.offset(offset, 0, 0);
                BlockState schematicState = this.schematicWorld.getBlockState(standPos);
                BlockState realState = mc.level.getBlockState(standPos);
                if (!schematicState.isAir() && !CartoItems.isCarpet(realState.getBlock().asItem())) continue;
                this.pathTo(standPos, 0, State.NEXT);
                return;
            }
            Chat.warning("找不到可以移动的位置...");
        } else if (candidate != null) {
            Chat.info("检测到前面出现错误, 回去修复");
            if (this.columnIndex > 0) this.columnIndex--;   // 防御: columnIndex=0 时几何上不存在回退目标, 不允许产生 -1
        }
        // 兜底出口: 同一锚点长时间无进展 (候选被拒/对齐后仍不可及等) -> 先按原版"可能挡住脚下了"逻辑换位, 仍不行按原版方式重启
        if (this.nextStuckTicks >= 20) {
            // 打印停滞持续计时: 换位/重启 NEXT 等自救手段连续 1 分钟都没能让锚点推进时, 整体重启模块
            if (this.printStuckSinceTick < 0) this.printStuckSinceTick = this.tickCounter;
            if (this.tickCounter - this.printStuckSinceTick >= PRINT_STUCK_RESTART_TICKS) {
                this.restartModule();
                return;
            }
            if (this.nextStuckTicks % 20 == 0) {
                int[] moveOffsets = this.rowIndex % 2 == 0 ? new int[]{-1, -2, 1, 2} : new int[]{1, 1, -2};
                for (int offset : moveOffsets) {
                    BlockPos standPos = this.anchor.offset(offset, 0, 0);
                    BlockState schematicState = this.schematicWorld.getBlockState(standPos);
                    BlockState realState = mc.level.getBlockState(standPos);
                    if (!schematicState.isAir() && !CartoItems.isCarpet(realState.getBlock().asItem())) continue;
                    if (playerBox.intersects(new AABB(standPos))) continue;
                    Chat.warning("打印停滞, 尝试移动位置");
                    this.nextStuckTicks = 0;
                    this.pathTo(standPos, 0, State.NEXT);
                    return;
                }
            }
            if (this.nextStuckTicks >= 120) {
                Chat.warning("打印停滞过久, 稍后重启");
                this.nextStuckTicks = 0;
                this.restart(State.NEXT);
            }
        }
    }

    /** BREAK (Lotus G) */
    private void onBreak() {
        while (true) {
            if (this.breakTarget == null) {
                if (this.obstacles.isEmpty()) {
                    this.state = State.OPEN_PRINTER;
                    return;
                }
                this.breakTarget = this.obstacles.pollFirst();
            }
            BlockState schematicState = this.schematicWorld.getBlockState(this.breakTarget);
            BlockState realState = mc.level.getBlockState(this.breakTarget);
            if (schematicState.getBlock().asItem() != realState.getBlock().asItem() && !realState.isAir()) break;
            this.breakTarget = null;
        }
        if (this.eyeFartherThan(this.breakTarget, 4.1)) {   // 原版 H 用眼睛坐标距离 b(pos, 4.1)
            BlockPos stand = new BlockPos(this.breakTarget.getX(), this.anchor.getY(), this.anchor.getZ());
            this.pathTo(stand, 1, State.BREAK);
            return;
        }
        this.printer.deactivate();   // aw_0.f()
        PlaceUtils.packetRotate(Vec3.atCenterOf(this.breakTarget));
        BlockActions.breakBlock(this.breakTarget);
    }

    /** OPEN_PRINTER (Lotus P) */
    private void onOpenPrinter() {
        this.nextStuckTicks = 0;
        this.startPrinter();   // Q()
        this.goNext();   // c(ag_0.h)
    }

    /** SUPPLY (原版 G): 去补给箱拿 空地图/玻璃板/铁砧/经验瓶, 备齐后按 supplyReturn 去向跳转 */
    private void onSupply() {
        Inventory inventory = mc.player.getInventory();
        boolean hasMap = false;
        boolean hasGlass = false;
        boolean hasAnvil = false;
        boolean hasXP = false;
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            Item item = inventory.getItem(i).getItem();
            if (item == Items.GLASS_PANE) {
                hasGlass = true;
                continue;
            }
            if (item == Items.MAP) {
                hasMap = true;
                continue;
            }
            if (item == Items.ANVIL) {
                hasAnvil = true;
                continue;
            }
            if (item == Items.EXPERIENCE_BOTTLE) hasXP = true;
        }
        boolean needMap = this.supplyReturn == State.DRAW && this.taskMapId == null && !hasMap;
        boolean needGlass = this.supplyReturn != State.NAME && !hasGlass;
        boolean needAnvil = this.autoName.get() && !hasAnvil && !this.anvilPlaced();
        boolean needXP = this.autoName.get() && !hasXP && mc.player.experienceLevel < 1;
        if (!needMap && !needGlass && !needAnvil && !needXP) {
            this.delayedTransition(this.supplyReturn);
            return;
        }
        BlockPos stand = this.raiseToPlayerY(this.supplyChest);
        if (!this.nearContainer(stand)) {
            Chat.info("前往补给");
            this.pathTo(stand, 1, State.SUPPLY);
            return;
        }
        Direction side = stand != this.supplyChest ? Direction.UP : null;
        this.openContainer(this.supplyChest, side, menu -> {
            ItemStack stack = this.scanContainer(item -> {
                Item it = item.getItem();
                return needMap && it == Items.MAP
                        || needGlass && it == Items.GLASS_PANE
                        || needAnvil && it == Items.ANVIL
                        || needXP && it == Items.EXPERIENCE_BOTTLE;
            });
            if (stack.isEmpty()) {
                // 服务器卡顿时箱子内容可能还没同步: 倍增等待时间后重扫, 连续多次为空才重启
                this.containerDwellTicks = doubledDelay(this.containerDwellTicks, DWELL_BASE_TICKS);
                this.menuOpenTick = this.tickCounter;
                this.emptyScanFails++;
                if (this.emptyScanFails >= 3) {
                    Chat.warning("无法补给, 稍后重启");
                    this.restart(State.SUPPLY);
                    return;
                }
                this.k();
                return;
            }
            this.emptyScanFails = 0;
            this.containerDwellTicks = 0;
            int empty = this.firstEmptyInvSlot();
            if (empty != -1) {
                Chat.info("补给: %s", Names.get(stack));
                if (stack.getItem() == Items.EXPERIENCE_BOTTLE) {
                    InvUtils.shiftClick(this.containerScanSlot());
                } else {
                    // 原版 bg.d(v(), n3): 左键拿起整组 -> 右键放 1 个进背包空位 -> 左键放回剩余
                    InvUtils.takeOneFromContainer(this.containerScanSlot(), InvUtils.indexToId(empty));
                }
                this.k();
            } else {
                ItemStack useless = this.scanInventory(item -> CartoItems.isCarpet(item.getItem()));
                if (!useless.isEmpty()) {
                    Chat.info("背包没有空位, 丢弃地毯: %s", Names.get(useless));
                    InvUtils.dropSlot(this.invScanSlot());
                    this.k();
                    return;
                }
                Chat.warning("身上没有空位, 且没有可丢弃的地毯, 稍后重启");
                this.restart(State.SUPPLY);
            }
        });
    }

    /** 在地图中心绘制空地图，等服务器同步本次新生成的地图。 */
    private void onDraw() {
        if (this.mapsBeforeAction != null) {
            int emptyMaps = this.countInventory(stack -> stack.is(Items.MAP));
            if (emptyMaps < this.emptyMapsBeforeDraw || mc.player.hasInfiniteMaterials()) {
                this.taskMapId = this.findNewMap();
                if (this.taskMapId != null) {
                    this.mapsBeforeAction = null;
                    Chat.info("地图绘制完成");
                    this.state = State.LOCK;
                } else {
                    this.waitForTaskMap("等待服务器同步新绘制的地图");
                }
                return;
            }
            if (this.tickCounter - this.mapActionTick < 100) return;
            this.mapsBeforeAction = null;
        }
        if (!(mc.player.containerMenu instanceof InventoryMenu)) {
            this.delayedTransition(State.DRAW);
            return;
        }
        ItemStack empty = this.scanInventory(stack -> stack.getItem() == Items.MAP);
        if (empty.isEmpty()) {
            this.supplyReturn = State.DRAW;
            this.state = State.SUPPLY;
            return;
        }
        if (this.fartherThan(this.mapCenter, 2.0)) {   // 原版 F: 脚部距离 a(y, 2.0)
            Chat.warning("前往地图中心");
            this.pathTo(this.mapCenter, 1, State.DRAW);
            return;
        }
        int slot = this.invScanSlot();
        if (slot != mc.player.getInventory().getSelectedSlot()) {
            InvUtils.swapWithSelected(slot);
            this.k();
            return;
        }
        Chat.warning("绘制地图, 并等待加载...");
        this.mapsBeforeAction = this.inventoryMapIds();
        this.emptyMapsBeforeDraw = this.countInventory(stack -> stack.is(Items.MAP));
        this.mapActionTick = this.tickCounter;
        mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND);
        this.d(this.pauseTicks.get());
    }

    /** LOCK (原版 D): 制图台 放地图+玻璃板 -> 取锁定结果 */
    private void onLock() {
        if (mc.level.getBlockState(this.cartographyTable).getBlock() != Blocks.CARTOGRAPHY_TABLE) {
            Chat.warning("制图台位置错误, 稍后重启");
            this.restart(State.LOCK);
            return;
        }
        BlockPos stand = this.raiseToPlayerY(this.cartographyTable);
        if (!this.nearContainer(stand)) {
            Chat.info("前往制图台");
            this.pathTo(stand, 1, State.LOCK);
            return;
        }
        if (mc.player.containerMenu instanceof InventoryMenu) {
            if (stand != this.cartographyTable) {
                PlaceUtils.openFacing(this.cartographyTable, Direction.UP);
            } else {
                PlaceUtils.openAuto(this.cartographyTable);
            }
            this.k();
        } else if (mc.player.containerMenu instanceof CartographyTableMenu menu) {
            ItemStack input = menu.getSlot(0).getItem();
            if (input.isEmpty()) {
                ItemStack filled = this.scanInventory(this::isTaskMap);
                if (filled.isEmpty()) {
                    Chat.warning("背包中找不到本次绘制的地图, 请将它放回背包");
                    this.restart(State.LOCK, 10);
                    return;
                }
                InvUtils.shiftClickInv(this.invScanSlot());
            } else if (!this.isTaskMap(input)) {
                Chat.warning("制图台内有其他地图, 请先清空制图台");
                this.restart(State.LOCK, 10);
                return;
            } else if (menu.getSlot(1).getItem().isEmpty()) {
                ItemStack glass = this.scanInventory(stack -> stack.getItem() == Items.GLASS_PANE);
                if (glass.isEmpty()) {
                    Chat.warning("身上没有玻璃板, 去补给");
                    this.supplyReturn = State.LOCK;
                    this.delayedTransition(State.SUPPLY);
                    return;
                }
                InvUtils.shiftClickInv(this.invScanSlot());
            } else if (!menu.getSlot(1).getItem().is(Items.GLASS_PANE)) {
                Chat.warning("制图台中有其他材料, 请先清空制图台");
                this.restart(State.LOCK, 10);
                return;
            } else if (this.isTaskMap(menu.getSlot(2).getItem())
                    && menu.getSlot(2).getItem().get(DataComponents.MAP_POST_PROCESSING) == MapPostProcessing.LOCK) {
                Chat.info("锁定地图");
                this.mapsBeforeAction = this.inventoryMapIds();
                this.mapsBeforeAction.add(this.taskMapId);
                this.mapActionTick = this.tickCounter;
                InvUtils.shiftClick(2);
                this.delayedTransition(State.LOCK_VERIFY);
            }
            this.k();
        }
    }

    private void onLockVerify() {
        MapId lockedMap = this.findNewMap();
        if (lockedMap != null) {
            this.taskMapId = lockedMap;
            this.mapsBeforeAction = null;
            this.mapLocked = true;
            this.state = this.autoName.get() ? State.NAME : State.PUT;
        } else if (this.tickCounter - this.mapActionTick >= 100 && !this.scanInventory(this::isTaskMap).isEmpty()) {
            this.mapsBeforeAction = null;
            this.state = State.LOCK;
        } else {
            this.waitForTaskMap("等待服务器同步锁定后的地图");
        }
    }

    /** PUT (原版 C): 放入成品地图; 没有成品时关箱等 5 秒复检, 确认没有才收尾加载下一张 */
    private void onPut() {
        ItemStack filled = this.scanInventory(this::isTaskMap);
        if (filled.isEmpty()) {
            if (this.mapDepositAttempted) {
                this.verifyPut();
            } else {
                Chat.warning("背包中找不到本次成品地图, 请将它放回背包");
                this.restart(State.PUT, 10);
            }
            return;
        }
        // 不能用客户端 MapItemSavedData 判断锁定: 地图锁定后不再被手持, 客户端副本的 locked
        // 长期停留在 false, 会把成品反复弹回 LOCK 循环, 永远走不到入箱 (偶发未入箱的根因)。
        // 锁定与否由状态机 mapLocked 跟踪。
        if (!this.mapLocked) {
            Chat.info("成品地图未锁定, 重新锁定");
            this.state = State.LOCK;
            return;
        }
        if (this.autoName.get()) {
            Component customName = filled.getCustomName();
            if (customName == null || !displayName().equals(customName.getString())) {
                Chat.info("成品地图名称不符 (当前: %s, 期望: %s), 前往命名",
                        customName == null ? "无" : customName.getString(), displayName());
                this.state = State.NAME;
                return;
            }
        }
        BlockPos stand = this.raiseToPlayerY(this.outputChest);
        if (!this.nearContainer(stand)) {
            Chat.info("前往放入成品");
            this.pathTo(stand, 1, State.PUT);
            return;
        }
        // 简单重试: 背包里还有成品地图就再放一次;
        // 点击后背包数量没变说明服务器没处理到 (卡顿/箱子未同步), 按倍增间隔重试
        int count = this.countInventory(this::isTaskMap);
        if (this.lastPutCount >= 0 && count == this.lastPutCount && count > 0) {
            this.putRetryTicks = doubledDelay(this.putRetryTicks, Math.max(1, this.actionDelay.get()));
            this.containerDwellTicks = doubledDelay(this.containerDwellTicks, DWELL_BASE_TICKS);
            this.outputFailCount++;
            if (this.outputFailCount % 3 == 0) {
                String reason = this.outputChestFull() ? "输出箱已满" : "服务器未处理放入";
                Chat.warning("成品地图放入未生效 (%s), 已重试 %s 次", reason, this.outputFailCount);
            }
            // 挂机模式: 绝不因放入失败停止。连续失败到阈值后关箱重开一轮 (修复 desync/卡顿);
            // 输出箱已满则长冷却等待 (常见输出箱下接漏斗会自行清空, 或等人工清箱)
            if (this.outputFailCount >= 12) {
                boolean full = this.outputChestFull();
                this.outputFailCount = 0;
                this.putRetryTicks = 0;
                this.containerDwellTicks = 0;
                this.lastPutCount = -1;
                if (full) {
                    this.putFullWaits++;
                    if (this.putFullWaits % 3 == 1) {
                        Chat.warning("输出箱已满, 每 10 秒重试直到清空");
                    }
                    this.restart(State.PUT, 10);
                } else {
                    Chat.warning("放入持续未生效, 关闭界面重新开箱");
                    this.restart(State.PUT);
                }
                return;
            }
        } else {
            this.outputFailCount = 0;
            this.putRetryTicks = 0;
            this.containerDwellTicks = 0;
            this.putFullWaits = 0;
        }
        this.openContainer(this.outputChest, menu -> {
            Chat.info("放入成品地图");
            this.lastPutCount = count;
            this.mapDepositAttempted = true;
            InvUtils.shiftClickInv(this.invScanSlot());
            this.d(this.putRetryTicks > 0 ? this.putRetryTicks : this.actionDelay.get());
        });
    }

    /**
     * 放入完成后的二次确认: 关闭输出箱, 原地等待 5 秒让服务器同步背包, 再复检是否仍有成品地图。
     * 服务器卡顿时客户端可能短暂显示已放空, 直接收尾会把同步回来的成品漏在背包里。
     */
    private void verifyPut() {
        Chat.info("放入完成, 关闭箱子等待 5 秒复检背包...");
        this.lastPutCount = -1;
        this.delayedState = State.PUT_VERIFY;
        this.closeScreenTransition();   // 关闭输出箱界面并转入 PUT_VERIFY
        this.d(PUT_VERIFY_TICKS);
    }

    /** PUT_VERIFY: 关箱等待 5 秒后复检背包, 仍有成品地图则回 PUT 继续放, 确认没有才收尾 */
    private void onPutVerify() {
        ItemStack filled = this.scanInventory(this::isTaskMap);
        if (!filled.isEmpty()) {
            Chat.warning("复检发现背包仍有地图画, 继续放入");
            this.state = State.PUT;
            this.k();
            return;
        }
        this.finishPainting();
    }

    /**
     * 原版 C 无成品地图分支 (y() 关界面 -> N() 移除投影 -> M() 加载下一张 -> 「暂停一会, 等待水收回...」),
     * 独立版在中间插入 momomap 归档: 当前投影文件移入 schematics/momomap/complete。
     */
    private void finishPainting() {
        this.delayedState = State.LOAD_SCHEMATIC;
        this.closeScreenTransition();       // 原版 y(): 关闭输出箱等界面
        this.removeCurrentPlacement();      // 原版 N()
        this.currentPlacement = null;
        if (this.currentQueueFile != null) {
            try {
                if (Files.exists(this.currentQueueFile)) {
                    SchematicQueue.archive(this.currentQueueFile.getParent(), this.currentQueueFile, "complete");
                }
                this.currentQueueFile = null;
                this.currentMapBaseName = null;
            } catch (IOException failure) {
                Chat.warning("无法移动已完成投影, 稍后重试: %s", failure.getMessage());
                this.state = State.PUT;
                this.d(20);
                return;
            }
        }
        this.containerDwellTicks = 0;
        this.scanCooldown = 0;
        this.state = State.LOAD_SCHEMATIC;  // 原版 M(): 加载下一张
        Chat.info("暂停一会, 等待水收回...");
        this.d(this.pauseTicks.get());
    }

    private int countInventory(Predicate<ItemStack> matches) {
        Inventory inventory = mc.player.getInventory();
        int count = 0;
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            ItemStack stack = inventory.getItem(i);
            if (matches.test(stack)) count += stack.getCount();
        }
        return count;
    }

    private boolean isTaskMap(ItemStack stack) {
        return this.taskMapId != null && stack.is(Items.FILLED_MAP)
                && this.taskMapId.equals(stack.get(DataComponents.MAP_ID));
    }

    private Set<MapId> inventoryMapIds() {
        Set<MapId> ids = new HashSet<>();
        Inventory inventory = mc.player.getInventory();
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            MapId id = inventory.getItem(i).get(DataComponents.MAP_ID);
            if (id != null) ids.add(id);
        }
        MapId offhandId = mc.player.getOffhandItem().get(DataComponents.MAP_ID);
        if (offhandId != null) ids.add(offhandId);
        return ids;
    }

    private MapId findNewMap() {
        Set<MapId> ids = this.inventoryMapIds();
        ids.removeAll(this.mapsBeforeAction);
        return ids.size() == 1 ? ids.iterator().next() : null;
    }

    private void waitForTaskMap(String message) {
        if (this.tickCounter - this.mapActionTick >= 100) {
            Chat.warning(message);
            this.mapActionTick = this.tickCounter;
        }
        this.d(10);
    }

    /** 当前打开的输出箱是否已满 (所有容器自身槽位都有物品) */
    private boolean outputChestFull() {
        AbstractContainerMenu menu = mc.player.containerMenu;
        if (menu instanceof InventoryMenu) return false;
        int count = Math.max(0, menu.slots.size() - MAIN_INVENTORY_SIZE);
        for (int i = 0; i < count; i++) if (menu.getSlot(i).getItem().isEmpty()) return false;
        return true;
    }

    /**
     * SORT (原版 O): 原版由快捷物品操作模块整理背包, 独立版改为合并同物品的未满叠。
     * 每次点击合并一组腾出空槽, 合并到底后回 TAKE_ITEM (原版 c(au_0.t));
     * 仍然全满则只丢数量最少的地毯，其他物品留给玩家处理。
     */
    private void onSort() {
        if (GameScreens.current(mc) != null) {
            GameScreens.set(mc, null);
        }
        if (this.mergePartialStacks()) {
            this.k();
            return;
        }
        if (!this.inventoryFull()) {
            Chat.info("背包整理完成, 继续补货");
            this.state = State.TAKE_ITEM;
            this.k();
            return;
        }
        int smallest = this.smallestCarpetSlot();
        if (smallest >= 0) {
            Chat.warning("整理后背包仍满, 丢弃数量最少的地毯腾出空位: %s",
                    Names.get(mc.player.getInventory().getItem(smallest).getItem()));
            InvUtils.dropSlot(smallest);
            this.state = State.TAKE_ITEM;
            this.k();
            return;
        }
        Chat.warning("背包没有可用于补货的空位, 请手动腾出空间");
        this.restart(State.TAKE_ITEM, 10);
    }

    /**
     * 合并一对同物品未满叠 (每 tick 最多一组, 防连点触发反作弊)。
     * swapSlots 三段点击天然支持装不下时把剩余放回原槽; 每组合并必然填满一叠或清空一槽,
     * 所以最多 36 组就会终止。返回 false 表示没有可合并的。
     */
    private boolean mergePartialStacks() {
        if (!(mc.player.containerMenu instanceof InventoryMenu)) return false;
        Inventory inventory = mc.player.getInventory();
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            ItemStack from = inventory.getItem(i);
            if (from.isEmpty() || from.getCount() >= from.getMaxStackSize()) continue;
            for (int j = 0; j < MAIN_INVENTORY_SIZE; j++) {
                if (i == j) continue;
                ItemStack to = inventory.getItem(j);
                if (to.isEmpty() || to.getCount() >= to.getMaxStackSize()) continue;
                if (!ItemStack.isSameItemSameComponents(from, to)) continue;
                InvUtils.swapSlots(InvUtils.indexToId(i), InvUtils.indexToId(j));
                return true;
            }
        }
        return false;
    }

    /** 数量最少的地毯槽位 (丢弃损失最小且可从补给箱取回), 没有地毯则 -1 */
    private int smallestCarpetSlot() {
        Inventory inventory = mc.player.getInventory();
        int bestSlot = -1;
        int bestCount = Integer.MAX_VALUE;
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            ItemStack stack = inventory.getItem(i);
            if (!CartoItems.isCarpet(stack.getItem())) continue;
            if (stack.getCount() < bestCount) {
                bestSlot = i;
                bestCount = stack.getCount();
            }
        }
        return bestSlot;
    }

    /** 背包中指定物品的未满叠槽位 (shift 点击可并入), 没有则 -1 */
    private int findPartialInvSlot(Item item) {
        Inventory inventory = mc.player.getInventory();
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.getItem() == item && stack.getCount() < stack.getMaxStackSize()) return i;
        }
        return -1;
    }

    /** NAME (原版 USE/au_0.I, handler E): 铁砧命名成品地图, 命名用投影文件名 */
    private void onName() {
        if (!this.autoName.get()) {
            this.delayedTransition(State.PUT);
            return;
        }
        if (mc.player.containerMenu instanceof AnvilMenu anvilMenu) {
            ItemStack input = anvilMenu.getSlot(0).getItem();
            if (input.isEmpty()) {
                ItemStack current = this.scanInventory(this::isMapToName);
                if (current.isEmpty()) {
                    this.delayedTransition(State.PUT);
                    return;
                }
                InvUtils.shiftClickInv(this.invScanSlot());
            } else if (!this.isTaskMap(input)) {
                Chat.warning("铁砧内有其他物品, 请先清空铁砧");
                this.restart(State.NAME, 10);
                return;
            } else {
                ItemStack result = anvilMenu.getSlot(2).getItem();
                String name = displayName();
                Component customName = result.getCustomName();
                if (!this.isTaskMap(result) || customName == null || !name.equals(customName.getString())) {
                    Chat.info("命名地图: %s", name);
                    anvilMenu.setItemName(name);
                    if (GameScreens.current(mc) instanceof AnvilScreen anvilScreen) {
                        EditBox box = getAnvilNameBox(anvilScreen);
                        if (box != null) {
                            box.setValue(name);
                            box.setFocused(false);
                        }
                    }
                    mc.player.connection.send(new ServerboundRenameItemPacket(name));
                } else {
                    Chat.info("命名完成: %s", name);
                    InvUtils.shiftClick(2);
                    this.delayedTransition(State.PUT);
                    return;
                }
            }
            this.k();
            return;
        }
        if (mc.player.experienceLevel < 1) {
            FindItemResult xp = InvUtils.find(stack -> stack.getItem() == Items.EXPERIENCE_BOTTLE);
            if (!xp.found()) {
                Chat.info("缺少XP, 前往补给");
                this.supplyReturn = State.NAME;
                this.state = State.SUPPLY;
                return;
            }
            InvUtils.swapWithSelected(xp.slot);
            PlaceUtils.packetRotate(mc.player.getYRot(), 90.0f);
            mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND);
            this.d(20);
            return;
        }
        BlockPos stand = this.raiseToPlayerY(this.anvilPos);
        if (!this.nearContainer(stand)) {
            Chat.info("前往铁砧");
            this.pathTo(stand, 1, State.NAME);
            return;
        }
        if (!this.anvilPlaced()) {
            FindItemResult anvil = InvUtils.find(Items.ANVIL);
            if (!anvil.found()) {
                Chat.info("铁砧损坏且背包没有铁砧, 前往补给");
                this.supplyReturn = State.NAME;
                this.state = State.SUPPLY;
                return;
            }
            // 目标格本身是空气就直接发放置包: 夹层结构 6 邻全是玻璃, 邻块检查只会白白挡住发包
            Chat.info("补放铁砧");
            InvUtils.swapWithSelected(anvil.slot);
            PlaceUtils.placeFromHotbar(this.anvilPos, mc.player.getInventory().getSelectedSlot(), false, Direction.DOWN);
            this.k();
            return;
        }
        if (mc.player.containerMenu instanceof InventoryMenu) {
            if (stand != this.anvilPos) {
                PlaceUtils.openFacing(this.anvilPos, Direction.UP);
            } else {
                PlaceUtils.openAuto(this.anvilPos);
            }
            this.k();
        }
    }

    /** 原版 E 的谓词 a(ItemStack): 待命名的成品地图 (未命名或名字 != 投影名) */
    private boolean isMapToName(ItemStack stack) {
        if (!this.isTaskMap(stack)) return false;
        Component customName = stack.getCustomName();
        return customName == null || !displayName().equals(customName.getString());
    }

    /** 地图命名用名称: 铁砧上限 50 字符, 超长投影文件名截断, 否则命名永远不匹配导致无限改名循环 */
    private String displayName() {
        String name = this.mapName == null ? "" : this.mapName;
        return name.length() > 50 ? name.substring(0, 50) : name;
    }

    /** 铁砧位置是否放着铁砧 (原版 instanceof AnvilBlock 判定, 含残损铁砧) */
    private boolean anvilPlaced() {
        return this.anvilPos != null && mc.level != null
                && mc.level.getBlockState(this.anvilPos).getBlock() instanceof AnvilBlock;
    }

    // ---- 调试命令支持 (临时, /acdebug) ----

    public State debugState() {
        return this.state;
    }

    public BlockPos debugMapCenter() {
        return this.mapCenter;
    }

    public BlockPos debugAnvilPos() {
        return this.anvilPos;
    }

    public boolean debugAnvilPlaced() {
        return this.anvilPlaced();
    }

    /**
     * CHECK_BACKPACK (原版 J): 计算缺物。
     * 地毯与原版一致 (needed 对比背包地毯数); 另外把 SUPPLY 的前置物资判定
     * (空地图/玻璃板/铁砧/经验瓶) 纳入缺物计算, 使开印前先去补给箱备齐 (用户实测的原版顺序)。
     */
    private void checkBackpack() {
        Map<Item, Integer> have = countCarpetsInInventory();
        this.missing.clear();
        for (Map.Entry<Item, Integer> entry : this.needed.entrySet()) {
            Integer count = have.get(entry.getKey());
            if (count == null) {
                this.missing.put(entry.getKey(), entry.getValue());
            } else if (count < entry.getValue()) {
                this.missing.put(entry.getKey(), entry.getValue() - count);
            }
        }
        if (this.missing.isEmpty()) {
            this.state = State.NEXT;
        } else {
            this.supplyItem = null;
            this.state = State.TAKE_ITEM;
        }
    }

    /** TAKE_ITEM (原版 I): 按缺物地毯去各自补给箱补货 */
    private void takeItem() {
        if (this.supplyItem == null) {
            boolean anyCarpet = false;
            for (Item item : this.missing.keySet()) {
                if (CartoItems.isCarpet(item)) {
                    anyCarpet = true;
                    break;
                }
            }
            if (!anyCarpet) {
                this.state = State.NEXT;
                return;
            }
            if (this.rowIndex < 0 || this.rowIndex >= this.rows.size()) {
                this.scanRowRequirements();
                return;
            }
            List<BlockPos> row = this.rows.get(this.rowIndex);
            int index = Math.clamp((long) this.columnIndex, 0, row.size() - 1);
            Vec3 anchorCenter = Vec3.atCenterOf(row.get(index));
            Vec3 playerPos = mc.player.position();
            double best = Double.MAX_VALUE;
            BlockPos bestPos = null;
            Item bestItem = null;
            for (Item item : this.missing.keySet()) {
                if (!CartoItems.isCarpet(item)) continue;
                List<BlockPos> points = this.supplyPoints.get(item);
                if (points == null) continue;
                for (BlockPos point : points) {
                    Vec3 center = Vec3.atCenterOf(point);
                    double d = Math.min(anchorCenter.distanceTo(center), playerPos.distanceTo(center));
                    if (d >= best) continue;
                    best = d;
                    bestPos = point;
                    bestItem = item;
                }
            }
            if (bestPos == null) {
                String names = this.missing.keySet().stream()
                        .filter(CartoItems::isCarpet)
                        .map(Names::get).collect(Collectors.joining(","));
                this.failState("无法补货, 缺少补给点: " + names);
                return;
            }
            this.supplyTarget = bestPos;
            this.supplyItem = bestItem;
            this.supplyAmount = this.missing.remove(bestItem) + this.extraSupply.get();
        }
        if (this.fartherThan(this.supplyTarget, 3.0)) {   // 原版 I: 脚部距离 a(K, 3.0)
            Chat.info("前往补货: %s = %s", Names.get(this.supplyItem), this.supplyAmount);
            this.pathTo(this.supplyTarget, 2, State.TAKE_ITEM);
            return;
        }
        this.openContainer(this.supplyTarget, menu -> {
            // 满的是槽位不一定是容量: 待补地毯在背包已有未满叠时, shift 点击会并入该叠, 不需要空槽
            if (this.inventoryFull() && this.findPartialInvSlot(this.supplyItem) < 0) {
                Chat.info("背包满了, 尝试清理");
                Map<Item, Integer> have = countCarpetsInInventory();
                Item excess = findExcessItem(have);
                if (excess != Items.AIR && !this.scanInventory(stack -> stack.getItem() == excess).isEmpty()) {
                    Chat.info("丢弃无用地毯: %s", Names.get(excess));
                    InvUtils.dropSlot(this.invScanSlot());
                    this.k();
                    return;
                }
                Chat.warning("无法清理背包, 尝试整理");
                this.delayedTransition(State.SORT);
                return;
            }
            ItemStack stack = this.scanContainer(item -> item.getItem() == this.supplyItem);
            if (stack.isEmpty()) {
                // 同 SUPPLY: 内容未同步时倍增等待后重扫, 连续多次为空才重启
                this.containerDwellTicks = doubledDelay(this.containerDwellTicks, DWELL_BASE_TICKS);
                this.menuOpenTick = this.tickCounter;
                this.emptyScanFails++;
                if (this.emptyScanFails >= 3) {
                    Chat.warning("无法补货: %s, 稍后重启", Names.get(this.supplyItem));
                    this.restart(State.CHECK_BACKPACK);
                    return;
                }
                this.k();
                return;
            }
            this.emptyScanFails = 0;
            this.containerDwellTicks = 0;
            int taken = stack.getCount();
            InvUtils.shiftClick(this.containerScanSlot());
            if (this.supplyAmount <= taken) {
                this.supplyItem = null;
                // 原版 a(au_0.t): 关闭箱子后回 TAKE_ITEM 重新计算缺物
                this.delayedTransition(State.TAKE_ITEM);
            } else {
                this.supplyAmount -= taken;
            }
            this.k();
        });
    }

    // ==================================================================
    // 打印机对接 (Lotus Q/R/S + af)
    // ==================================================================

    private void startPrinter() {
        this.printer.activate();
    }

    /** 所有行打印完毕 (原版 S): 「地毯打印完毕, 开始绘制地图」-> SUPPLY 备齐绘图物资 -> DRAW */
    private void finishAll() {
        Chat.info("地毯打印完毕, 开始绘制地图");
        this.printer.deactivate();
        this.supplyReturn = State.DRAW;
        this.state = State.SUPPLY;
    }

    private void goReady() {
        this.state = State.READY;
        this.k();
    }

    private void goNext() {
        this.state = State.NEXT;
        this.k();
    }

    // ==================================================================
    // 行/位置计算 (Lotus J/I/K/c/d/a)
    // ==================================================================

    /** 扫描当前行需要的材料 (Lotus K) */
    private void scanRowRequirements() {
        int range = this.printRange.get();
        int band = range * 2 + 1;
        int previousRow = this.rowIndex;
        do {
            if (this.rowIndex >= this.rows.size()) {
                this.finishAll();
                return;
            }
            this.needed.clear();
            int start = band * this.rowIndex;
            int end = Math.min(start + band - 1, MAP_SIZE - 1);
            start = Math.clamp((long) start, 0, end - range);
            for (int z = start; z <= end; z++) {
                for (int x = 0; x < MAP_SIZE; x++) {
                    BlockPos pos = this.mapOrigin.offset(x, 0, z);
                    BlockState schematicState = this.schematicWorld.getBlockState(pos);
                    if (schematicState.isAir()) continue;
                    BlockState realState = mc.level.getBlockState(pos);
                    if (schematicState.getBlock().asItem() == realState.getBlock().asItem()) continue;
                    if (realState.getBlock() == Blocks.VOID_AIR) {
                        Chat.warning("区块未加载, 稍后重启");
                        this.restart(State.NEXT);
                        return;
                    }
                    this.needed.merge(schematicState.getBlock().asItem(), 1, Integer::sum);
                }
            }
            if (!this.needed.isEmpty()) break;
            this.rowIndex++;
        } while (this.rowIndex < this.rows.size());
        if (this.needed.isEmpty()) {
            if (previousRow == 0) {
                this.finishAll();
            } else {
                this.rowIndex = 0;
                this.columnIndex = 0;
            }
            return;
        }
        Chat.info("开始打印第[%s]行, 共[%s]行", this.rowIndex + 1, this.rows.size());
        this.columnIndex = 0;
        this.checkBackpack();   // I()
    }

    /** 背包内地毯数量统计 (Lotus K) */
    private static Map<Item, Integer> countCarpetsInInventory() {
        Inventory inventory = mc.player.getInventory();
        HashMap<Item, Integer> counts = new HashMap<>();
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            ItemStack stack = inventory.getItem(i);
            Item item = stack.getItem();
            if (!CartoItems.isCarpet(item)) continue;
            counts.merge(item, stack.getCount(), Integer::sum);
        }
        return counts;
    }

    /** 找超量的无用代理... 无用地毯 (Lotus s_0.a(Map)) */
    private Item findExcessItem(Map<Item, Integer> have) {
        for (Map.Entry<Item, Integer> entry : have.entrySet()) {
            Item item = entry.getKey();
            if (this.needed.containsKey(item)) {
                if (entry.getValue() <= this.needed.get(item) + 64) continue;
                return item;
            }
            return item;
        }
        return Items.AIR;
    }

    /** 玩家可及范围与当前锚点及地图边界的交集。 */
    List<BlockPos> printPositions(Vec3 eye, double reach) {
        if (this.anchor == null || this.mapOrigin == null || this.initializedLevel != mc.level) return List.of();
        int range = this.printRange.get();
        int y = this.anchor.getY();
        int minX = Math.max(this.mapOrigin.getX(), Math.max(this.anchor.getX() - range, (int) Math.ceil(eye.x - reach - 0.5)));
        int maxX = Math.min(this.mapOrigin.getX() + MAP_SIZE - 1, Math.min(this.anchor.getX() + range, (int) Math.floor(eye.x + reach - 0.5)));
        int minZ = Math.max(this.mapOrigin.getZ(), Math.max(this.anchor.getZ() - range, (int) Math.ceil(eye.z - reach - 0.5)));
        int maxZ = Math.min(this.mapOrigin.getZ() + MAP_SIZE - 1, Math.min(this.anchor.getZ() + range, (int) Math.floor(eye.z + reach - 0.5)));
        if (minX > maxX || minZ > maxZ || Math.abs(y + 0.5 - eye.y) > reach) return List.of();
        ArrayList<BlockPos> result = new ArrayList<>();
        boolean reverse = this.rowIndex % 2 != 0;
        int centerZ = this.anchor.getZ();
        int firstOffset = Math.max(1, Math.max(minZ - centerZ, centerZ - maxZ));
        int lastOffset = Math.max(centerZ - minZ, maxZ - centerZ);
        for (int xIndex = 0; xIndex <= maxX - minX; xIndex++) {
            int x = reverse ? maxX - xIndex : minX + xIndex;
            if (centerZ >= minZ && centerZ <= maxZ) result.add(new BlockPos(x, y, centerZ));
            for (int distance = firstOffset; distance <= lastOffset; distance++) {
                int left = centerZ - distance;
                int right = centerZ + distance;
                if (left >= minZ && left <= maxZ) result.add(new BlockPos(x, y, left));
                if (right >= minZ && right <= maxZ) result.add(new BlockPos(x, y, right));
            }
        }
        return result;
    }

    /** 锚点周围的横截面 (Lotus w_0.a(BlockPos), 行 978-998: NEXT 巡检用宽 x 范围) */
    private List<BlockPos> crossSection(BlockPos anchor) {
        int range = this.printRange.get();
        int band = range * 2 + 1;
        ArrayList<BlockPos> result = new ArrayList<>();
        int minZ = Math.max(-range, this.mapOrigin.getZ() - anchor.getZ());
        int maxZ = Math.min(range, this.mapOrigin.getZ() + MAP_SIZE - 1 - anchor.getZ());
        if (this.rowIndex % 2 == 0) {
            int from = Math.max(-range - band, this.mapOrigin.getX() - anchor.getX());
            int end = Math.min(1, this.mapOrigin.getX() + MAP_SIZE - 1 - anchor.getX());
            for (int dx = from; dx <= end; dx++) {
                for (int dz = minZ; dz <= maxZ; dz++) {
                    result.add(anchor.offset(dx, 0, dz));
                }
            }
        } else {
            int from = Math.min(range + band, this.mapOrigin.getX() + MAP_SIZE - 1 - anchor.getX());
            int end = Math.max(-1, this.mapOrigin.getX() - anchor.getX());
            for (int dx = from; dx >= end; dx--) {
                for (int dz = minZ; dz <= maxZ; dz++) {
                    result.add(anchor.offset(dx, 0, dz));
                }
            }
        }
        return result;
    }

    // ==================================================================
    // 初始化 (Lotus s_0.a(Boolean)/N)
    // ==================================================================

    private void onInitSettingChanged() {
        if (!this.initSetting.get()) return;
        this.initSetting.set(false);
        if (this.enabled) this.toggle();
        this.init();
    }

    private void init() {
        if (mc.player == null || mc.level == null) {
            Chat.warning("玩家或世界未加载");
            return;
        }
        this.clearPlatform();
        this.resetRunState();   // T()
        BlockPos playerPos = mc.player.blockPosition();
        int originX = Math.floorDiv(playerPos.getX() + 64, MAP_SIZE) * MAP_SIZE - 64;
        int originZ = Math.floorDiv(playerPos.getZ() + 64, MAP_SIZE) * MAP_SIZE - 64;
        this.mapOrigin = new BlockPos(originX, playerPos.getY(), originZ);
        this.mapCenter = this.mapOrigin.offset(64, 0, 64);
        AABB box = new AABB(playerPos.getX() - 128.0, playerPos.getY() - 2.0, playerPos.getZ() - 128.0,
                playerPos.getX() + 128.0, playerPos.getY() + 4.0, playerPos.getZ() + 128.0);
        List<ItemFrame> frames = mc.level.getEntities(EntityTypeTest.forClass(ItemFrame.class), box,
                frame -> !frame.getItem().isEmpty());
        for (ItemFrame frame : frames) {
            BlockPos framePos = frame.getPos();
            if (framePos == null) continue;
            BlockPos chestPos = framePos.relative(frame.getNearestViewDirection().getOpposite());
            Block block = mc.level.getBlockState(chestPos).getBlock();
            if (block != Blocks.CHEST && block != Blocks.TRAPPED_CHEST) continue;
            Item item = frame.getItem().getItem();
            if (item == Items.REDSTONE) {
                this.supplyChest = chestPos;
                continue;
            }
            if (item == Items.REDSTONE_BLOCK) {
                this.outputChest = chestPos;
                continue;
            }
            // 原版: 补给点只登记地毯 (空地图/玻璃板/铁砧/经验瓶统一放红石标记的补给箱)
            if (!CartoItems.isCarpet(item)) continue;
            this.supplyPoints.computeIfAbsent(item, key -> new ArrayList<>()).add(chestPos);
        }
        if (this.supplyChest == null) {
            Chat.warning("未识别到<补给>容器");
            return;
        }
        if (this.outputChest == null) {
            Chat.warning("未识别到<输出>容器");
            return;
        }
        this.cartographyTable = this.findCartographyTable();
        if (this.cartographyTable == null) {
            Chat.warning("未识别到<制图台>");
            return;
        }
        this.anvilPos = this.findAnvil();
        if (this.anvilPos == null) {
            Chat.warning("未识别到<铁砧>");
            return;
        }
        if (this.supplyPoints.size() < CartoItems.CARPETS.size()) {
            List<Item> lacking = new ArrayList<>(CartoItems.CARPETS);
            lacking.removeAll(this.supplyPoints.keySet());
            String names = lacking.stream().map(Names::get).collect(Collectors.joining(","));
            Chat.warning("缺少地毯容器: %s", names);
            return;
        }
        // 行规划 (Lotus w_0 a(Boolean) 行 918-957: do-while + break block19 跳过末尾补行)
        int range = this.printRange.get();
        int step = 2;
        int band = range * 2 + 1;
        int startX = range;
        int endX = MAP_SIZE - range;
        int z = range;
        boolean brokeOut = false;   // 原版 break block19: 直接跳出, 不再执行末尾 if
        do {
            List<BlockPos> row = new ArrayList<>();
            for (int x = startX; x <= endX; x += step) {
                row.add(this.mapOrigin.offset(x, 0, z));
            }
            row.add(this.mapOrigin.offset(127, 0, z));
            this.rows.add(row);
            z += band;
            if (z >= MAP_SIZE) {
                if (z < MAP_SIZE + range) {
                    List<BlockPos> extra = new ArrayList<>();
                    for (int x = endX; x >= 0; x -= step) {
                        extra.add(this.mapOrigin.offset(x, 0, endX));
                    }
                    extra.add(this.mapOrigin.offset(0, 0, z));
                    this.rows.add(extra);
                }
                brokeOut = true;
                break;
            }
            List<BlockPos> rowBack = new ArrayList<>();
            for (int x = endX; x >= 0; x -= step) {
                rowBack.add(this.mapOrigin.offset(x, 0, z));
            }
            rowBack.add(this.mapOrigin.offset(0, 0, z));
            this.rows.add(rowBack);
            z += band;
        } while (z < MAP_SIZE);
        if (!brokeOut && z < MAP_SIZE + range) {
            List<BlockPos> last = new ArrayList<>();
            for (int x = startX; x < MAP_SIZE; x += step) {
                last.add(this.mapOrigin.offset(x, 0, endX));
            }
            last.add(this.mapOrigin.offset(127, 0, z));
            this.rows.add(last);
        }
        int total = this.supplyPoints.values().stream().mapToInt(List::size).sum();
        this.initializedLevel = mc.level;
        Chat.warning("初始化成功, 共[%s]个补给点, 共需打印[%s]行", total, this.rows.size() + 1);
    }

    private void clearPlatform() {
        this.initializedLevel = null;
        this.rows.clear();
        this.supplyPoints.clear();
        this.mapOrigin = null;
        this.mapCenter = null;
        this.supplyChest = null;
        this.outputChest = null;
        this.cartographyTable = null;
        this.anvilPos = null;
        this.schematicWorld = null;
    }

    /** 找制图台 (Lotus N) */
    private BlockPos findCartographyTable() {
        int range = 8;
        for (int dy = -2; dy <= 1; dy++) {
            for (int dx = -range; dx < range; dx++) {
                for (int dz = -range; dz < range; dz++) {
                    BlockPos pos = this.mapCenter.offset(dx, dy, dz);
                    if (mc.level.getBlockState(pos).getBlock() == Blocks.CARTOGRAPHY_TABLE) return pos;
                }
            }
        }
        return null;
    }

    /** 找附近的铁砧 (Lotus s_0.findAnvil) */
    private BlockPos findAnvil() {
        if (this.anvilPos != null) return this.anvilPos;
        for (int dy = -2; dy <= 1; dy++) {
            for (int dx = -8; dx < 8; dx++) {
                for (int dz = -8; dz < 8; dz++) {
                    BlockPos pos = this.mapCenter.offset(dx, dy, dz);
                    Block block = mc.level.getBlockState(pos).getBlock();
                    if (block == Blocks.ANVIL || block == Blocks.CHIPPED_ANVIL || block == Blocks.DAMAGED_ANVIL) return pos;
                }
            }
        }
        return null;
    }

    // ==================================================================
    // 投影管理 (Lotus M/b/U)
    // ==================================================================

    private void removeCurrentPlacement() {
        if (this.currentPlacement == null) return;
        Chat.info("移除投影: %s", this.currentPlacement.getName());
        this.currentPlacement.setEnabled(false);
        placementManager.removeSchematicPlacement(this.currentPlacement);
        this.currentPlacement = null;
    }

    /** 扫描队列根目录，等待文件大小和修改时间稳定后再加载。 */
    private void scanQueue() {
        if (this.scanCooldown > 0 || this.currentQueueFile != null) return;
        this.scanCooldown = 30;
        try {
            Path queue = Files.createDirectories(SchematicQueue.directory());
            SchematicQueue.Candidate candidate = SchematicQueue.oldest(queue, this.skippedFiles);
            if (candidate == null) {
                this.stableCandidate = null;
                this.stableTicks = 0;
                return;
            }
            long modified = candidate.modified().toMillis();
            if (!candidate.path().equals(this.stableCandidate) || candidate.size() != this.stableSize
                    || modified != this.stableModified) {
                this.stableCandidate = candidate.path();
                this.stableSize = candidate.size();
                this.stableModified = modified;
                this.stableTicks = 1;
                return;
            }
            if (++this.stableTicks < 2) return;
            this.currentQueueFile = candidate.path();
            this.stableCandidate = null;
            this.stableTicks = 0;
        } catch (IOException failure) {
            Chat.warning("无法扫描投影队列: %s", failure.getMessage());
            this.scanCooldown = 100;
        }
    }

    // ==================================================================
    // 重置与杂项 (Lotus s_0.T + bl)
    // ==================================================================

    private void resetRunState() {
        this.needed.clear();
        this.missing.clear();
        this.obstacles.clear();
        this.supplyItem = null;
        this.supplyTarget = null;
        this.breakTarget = null;
        this.anchor = null;
        this.outputFailCount = 0;
        this.mapLocked = false;
        this.taskMapId = null;
        this.mapsBeforeAction = null;
        this.mapDepositAttempted = false;
        this.lastPutCount = -1;
        this.putRetryTicks = 0;
        this.putFullWaits = 0;
        this.openBackoffMs = OPEN_BASE_BACKOFF_MS;
        this.menuOpenTick = -1L;
        this.containerDwellTicks = 0;
        this.emptyScanFails = 0;
        this.supplyReturn = State.DRAW;
        this.pendingState = null;
        this.delayedState = State.NONE;
        this.nextStuckTicks = 0;
        this.printStuckSinceTick = -1L;
        this.walkingTicks = 0;
        this.walkingGoal = null;
        this.walkingPosition = null;
        this.openSent = false;
        this.lastOpenPos = null;
        this.containerCursor = 0;
    }

    /** 当前服务器标识 (Lotus bl.b: 服务器名/世界名, 可用作文件路径) */
    public static String serverFolderName() {
        ServerData server = mc.getCurrentServer();
        if (server != null) {
            return server.ip.replaceAll("[\\\\/:*?\"<>|]", "_");
        }
        if (mc.getSingleplayerServer() != null) {
            return mc.getSingleplayerServer().getWorldData().getLevelName();
        }
        return "other";
    }

    /** 当前维度标识 (Lotus bl.a) */
    public static String dimensionName() {
        if (mc.level != null) {
            return mc.level.dimension().identifier().toString();
        }
        return "other";
    }

    /** 反射获取铁砧界面的名称输入框 (Lotus 通过 mixin 访问 AnvilScreen.name) */
    private static EditBox getAnvilNameBox(AnvilScreen screen) {
        try {
            if (anvilNameField == null) {
                for (Field field : AnvilScreen.class.getDeclaredFields()) {
                    if (field.getType() != EditBox.class) continue;
                    field.setAccessible(true);
                    anvilNameField = field;
                    break;
                }
            }
            return anvilNameField == null ? null : (EditBox) anvilNameField.get(screen);
        } catch (ReflectiveOperationException exception) {
            return null;
        }
    }
}
