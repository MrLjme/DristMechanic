package com.dristmechanic.dristmechanic.entity;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Кастомная навигация с A* и ломанием блоков.
 *
 * ВАЖНО про интеграцию: goal'ы (SmartMeleeAttackGoal / RemoveCropGoal) сами владеют
 * "ломанием" через AnimatedAttacker и при getBreakingBlock()!=null вызывают stop().
 * Поэтому навигация НЕ выставляет aa.setBreakingBlock(...) и на время своего ломания
 * сбрасывает aa stuck-детектор, иначе goal'ы сбрасывали бы ломание каждый тик.
 */
public class BotNavigation extends PathNavigation {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final boolean DEBUG = false; // включай только для отладки

    private static final double MINING_SPEED = 1.0;
    private static final double BREAK_REACH = 4.5;
    private static final int MAX_FALL = 3;
    private static final int MAX_NODES = 3000;
    private static final int NODES_PER_TICK = 6000;
    private static final long NANOS_PER_TICK = 2_000_000L;
    private static final int BREAK_TICK_COST = 2;
    private static final int MAX_BREAK_TICKS = 100;      // не ломаем то, что дольше ~5 секунд
    private static final int MAX_PARTIAL_RETRIES = 3;    // защита от цикла частичных путей
    private static final int MAX_STUCK_RECOMPUTES = 4;   // эскалация застревания в недостижимость
    private static final int UNREACHABLE_COOLDOWN = 100;

    // Бюджет на тик — отдельно на каждый Level (клиент/сервер/измерения не мешают друг другу).
    private static final Map<Level, Budget> BUDGETS = new WeakHashMap<>();

    private static final class Budget {
        long tick = Long.MIN_VALUE;
        int nodes;
        long nanos;

        static Budget of(Level level) {
            Budget b;
            synchronized (BUDGETS) {
                b = BUDGETS.computeIfAbsent(level, k -> new Budget());
            }
            long t = level.getGameTime();
            if (t != b.tick) {
                b.tick = t;
                b.nodes = 0;
                b.nanos = 0;
            }
            return b;
        }

        boolean has() {
            return nodes < NODES_PER_TICK && nanos < NANOS_PER_TICK;
        }

        boolean use(int n, long ns) {
            nodes += n;
            nanos += ns;
            return nodes <= NODES_PER_TICK && nanos <= NANOS_PER_TICK;
        }
    }

    private List<Step> steps;
    private int stepIndex;
    private Path wrapped;
    private BlockPos goal;
    private LivingEntity tracked;
    private int accuracy = 1;
    private boolean queued;
    private long computeAt;
    private int fails;
    private long unreachableUntil;
    private BlockPos failedGoal;
    private Vec3 lastPos = Vec3.ZERO;
    private int stuck;
    private int stuckRecomputes;
    private long lastTrack;
    private BlockPos breakPos;
    private int breakTicks;
    private int breakTotal;
    private int breakExpected;
    private int lastStage = -1;
    private int partialRetries;
    private BlockPos lastPartialEnd;

    public BotNavigation(Mob mob, Level level) {
        super(mob, level);
        setCanFloat(true);
    }

    @Override
    protected PathFinder createPathFinder(int n) {
        this.nodeEvaluator = new WalkNodeEvaluator();
        return new PathFinder(this.nodeEvaluator, Math.max(1, n));
    }

    // Кастомный планировщик сам корректирует стартовую Y (±2), поэтому пересчёт
    // разрешён и в воздухе/воде. Ванильный hasDelayedRecomputation нам не нужен.
    @Override protected boolean canUpdatePath() { return true; }
    @Override protected Vec3 getTempMobPos() { return this.mob.position(); }
    @Override protected void trimPath() { }

    @Override
    public boolean moveTo(double x, double y, double z, double s) {
        return setTarget(BlockPos.containing(x, y, z), null, 1, s);
    }

    @Override
    public boolean moveTo(double x, double y, double z, int acc, double s) {
        return setTarget(BlockPos.containing(x, y, z), null, acc, s);
    }

    @Override
    public boolean moveTo(Entity e, double s) {
        return setTarget(e.blockPosition(), e instanceof LivingEntity le ? le : null, 1, s);
    }

    @Override
    public boolean moveTo(@Nullable Path p, double s) {
        if (p == null) { stop(); return false; }
        return setTarget(p.getTarget(), null, 1, s);
    }

    @Override
    public Path createPath(BlockPos p, int acc) {
        setTarget(p, null, Math.max(1, acc), speedModifier <= 0 ? 1 : speedModifier);
        return wrapped;
    }

    @Override public Path createPath(BlockPos p, int acc, int u) { return createPath(p, acc); }

    @Override
    public Path createPath(Entity e, int acc) {
        setTarget(e.blockPosition(), e instanceof LivingEntity le ? le : null, Math.max(1, acc), 1);
        return wrapped;
    }

    @Override
    public Path createPath(Set<BlockPos> ps, int acc) {
        BlockPos best = null;
        double bd = Double.MAX_VALUE;
        for (BlockPos p : ps) {
            double d = p.distSqr(mob.blockPosition());
            if (d < bd) { bd = d; best = p; }
        }
        return best == null ? null : createPath(best, acc);
    }

    @Override public Path createPath(Stream<BlockPos> ps, int acc) { return createPath(ps.collect(Collectors.toSet()), acc); }
    @Override protected Path createPath(Set<BlockPos> t, int r, boolean up, int acc) { return createPath(t, acc); }
    @Override protected Path createPath(Set<BlockPos> t, int r, boolean up, int acc, float fr) { return createPath(t, acc); }

    @Override public void recomputePath() { if (goal != null) requestRecompute(0, true); }
    @Override public BlockPos getTargetPos() { return goal; }
    @Override @Nullable public Path getPath() { return wrapped; }
    @Override public boolean isDone() { return steps == null && !queued && breakPos == null; }
    @Override public boolean isInProgress() { return !isDone(); }
    @Override public boolean isStuck() { return stuck > 20; }

    @Override
    public boolean isStableDestination(BlockPos p) {
        BlockPos below = p.below();
        BlockState support = level.getBlockState(below);
        if (support.isAir() || support.getCollisionShape(level, below).max(Direction.Axis.Y) < 0.45) return false;
        // сама клетка цели должна быть проходимой (или водой)
        return level.getBlockState(p).getCollisionShape(level, p).isEmpty();
    }

    @Override
    public boolean shouldRecomputePath(BlockPos p) {
        if (breakPos != null && breakPos.distSqr(p) <= 2) { requestRecompute(1, false); return true; }
        if (steps == null) return false;
        for (int i = stepIndex; i < steps.size(); i++) {
            Step s = steps.get(i);
            if (s.pos.distSqr(p) <= 4 || s.pos.below().distSqr(p) <= 2) { requestRecompute(1, false); return true; }
            if (s.breaks != null) {
                for (BlockPos b : s.breaks) {
                    if (b.distSqr(p) <= 2) { requestRecompute(1, false); return true; }
                }
            }
        }
        return false;
    }

    @Override
    public void stop() {
        stopMining();
        steps = null;
        wrapped = null;
        this.path = null;
        stepIndex = 0;
        goal = null;
        tracked = null;
        queued = false;
        computeAt = 0;
        fails = 0;
        stuck = 0;
        stuckRecomputes = 0;
        partialRetries = 0;
        lastPartialEnd = null;
        breakTicks = 0;
        breakTotal = 0;
        lastTrack = 0;
        hold();
        // unreachableUntil/failedGoal намеренно сохраняются: кулдаун на заведомо
        // недостижимую цель переживает stop(), чтобы не спамить пересчётом.
    }

    private boolean setTarget(BlockPos p, LivingEntity e, int acc, double s) {
        this.speedModifier = Math.max(0.0, s);
        if (p == null) { stop(); return false; }
        long now = level.getGameTime();
        int a = Math.max(0, acc);
        boolean same = goal != null && goal.distSqr(p) <= 2 && this.accuracy == a;
        if (same && steps != null && !queued && now >= unreachableUntil) {
            tracked = e;
            return true;
        }
        if (now < unreachableUntil && p.equals(failedGoal)) {
            tracked = e;
            return false;
        }
        stopMining();
        // Сбрасываем старый путь, чтобы моб не шёл к прежней цели, пока считается новая.
        steps = null;
        wrapped = null;
        this.path = null;
        stepIndex = 0;
        goal = p.immutable();
        tracked = e;
        accuracy = a;
        fails = 0;
        partialRetries = 0;
        lastPartialEnd = null;
        stuck = 0;
        stuckRecomputes = 0;
        lastPos = mob.position();
        lastTrack = now;
        queued = true;
        computeAt = now;
        compute();
        return true;
    }

    private void requestRecompute(int delay, boolean keepPath) {
        stopMining();
        if (!keepPath) {
            steps = null;
            wrapped = null;
            this.path = null;
            stepIndex = 0;
        }
        queued = true;
        computeAt = level.getGameTime() + delay;
    }

    private void markUnreachable(long now) {
        unreachableUntil = now + UNREACHABLE_COOLDOWN;
        failedGoal = goal;
        queued = false;
        steps = null;
        wrapped = null;
        this.path = null;
        stepIndex = 0;
        partialRetries = 0;
        lastPartialEnd = null;
    }

    private boolean compute() {
        if (goal == null) return false;
        long now = level.getGameTime();
        if (now < unreachableUntil && goal.equals(failedGoal)) {
            queued = false;
            return false;
        }
        Budget budget = Budget.of(level);
        if (!budget.has()) {
            computeAt = now + 1;
            return false;
        }
        Plan plan = new Planner(mob, level, mob.isAggressive()).find(mob.blockPosition(), goal, accuracy);
        if (DEBUG) {
            LOGGER.debug("[BotNav] compute {} goal={} -> {}", mob.getName().getString(), goal,
                    plan == null ? "NULL" : plan.steps.size() + " steps reached=" + plan.reached);
        }
        if (plan == null || (!plan.reached && plan.steps.isEmpty())) {
            steps = null; wrapped = null; this.path = null; stepIndex = 0;
            if (++fails >= 3) markUnreachable(now);
            else computeAt = now + 20;
            return false;
        }
        if (!plan.reached) {
            BlockPos end = plan.steps.get(plan.steps.size() - 1).pos;
            if (end.equals(lastPartialEnd)) {
                if (++partialRetries >= MAX_PARTIAL_RETRIES) { markUnreachable(now); return false; }
            } else {
                partialRetries = 0;
                lastPartialEnd = end;
            }
        } else {
            partialRetries = 0;
            lastPartialEnd = null;
        }
        fails = 0;
        steps = plan.steps;
        stepIndex = 0;
        wrapped = wrap(plan);
        this.path = wrapped;
        queued = false;
        stuck = 0;
        stuckRecomputes = 0;
        lastPos = mob.position();
        return true;
    }

    private Path wrap(Plan p) {
        List<Node> ns = new ArrayList<>(p.steps.size() + 1);
        BlockPos mp = mob.blockPosition();
        Node f = new Node(mp.getX(), mp.getY(), mp.getZ());
        f.type = PathType.WALKABLE;
        ns.add(f);
        for (Step s : p.steps) {
            Node n = new Node(s.pos.getX(), s.pos.getY(), s.pos.getZ());
            n.type = PathType.WALKABLE;
            ns.add(n);
        }
        return new Path(ns, goal, p.reached);
    }

    @Override
    public void tick() {
        this.tick++;
        if (level.isClientSide || mob.isRemoved() || mob.isDeadOrDying() || mob.isPassenger()) {
            stop();
            return;
        }
        long now = level.getGameTime();

        if (breakPos != null) {
            hold();
            tickMining();
            if (breakPos != null) return;   // ещё ломаем
            if (steps == null) return;
        }

        if (queued && now >= computeAt && !compute()) return;

        if (tracked != null && now - lastTrack >= 10) {
            lastTrack = now;
            if (!tracked.isAlive()) { stop(); return; }
            BlockPos ep = tracked.blockPosition();
            if (goal == null || ep.distSqr(goal) > 4) {
                boolean need = steps == null || wrapped == null || !wrapped.canReach()
                        || ep.distSqr(wrapped.getTarget()) > 4;
                goal = ep;
                if (need) requestRecompute(0, true);
            }
        }

        List<Step> path = this.steps;
        if (DEBUG && mob.tickCount % 20 == 0) {
            LOGGER.debug("[BotNav] tick {} steps={} idx={} break={} queued={} goal={} pos={}",
                    mob.getName().getString(), path == null ? -1 : path.size(), stepIndex,
                    breakPos, queued, goal, mob.blockPosition());
        }
        if (path == null) return;

        while (stepIndex < path.size()) {
            Step s = path.get(stepIndex);
            if (s.breaks != null) {
                BlockPos toBreak = null;
                boolean blocked = false;
                for (BlockPos bp : s.breaks) {
                    BlockState st = level.getBlockState(bp);
                    if (st.isAir()) continue;
                    if (canBreak(level, bp, st, level::getBlockState)) { toBreak = bp; break; }
                    if (!st.getCollisionShape(level, bp).isEmpty()) { blocked = true; break; }
                }
                if (blocked) { requestRecompute(1, false); return; }
                if (toBreak != null) {
                    if (mob.getEyePosition().distanceTo(Vec3.atCenterOf(toBreak)) <= BREAK_REACH) {
                        startMining(toBreak);
                        return;
                    }
                    requestRecompute(1, false);
                    return;
                }
                s.breaks = null;
            }
            Vec3 t = Vec3.atBottomCenterOf(s.pos);
            double hx = t.x - mob.getX();
            double hz = t.z - mob.getZ();
            double h2 = hx * hx + hz * hz;
            double dy = mob.getY() - s.pos.getY();
            if (h2 < 0.16 && dy > -0.6 && dy < 1.25) {
                stepIndex++;
                continue;
            }
            mob.getMoveControl().setWantedPosition(t.x, s.pos.getY(), t.z, speedModifier);
            if (s.ascend && mob.onGround() && mob.maxUpStep() < 1.0F && h2 < 0.64) {
                mob.getJumpControl().jump();
            }
            break;
        }

        if (this.steps != null && stepIndex >= path.size()) {
            boolean reached = wrapped != null && wrapped.canReach();
            this.steps = null;
            wrapped = null;
            this.path = null;
            stepIndex = 0;
            if (!reached && goal != null) {
                requestRecompute(5, false);
            } else if (tracked != null && goal != null && tracked.blockPosition().distSqr(goal) > 4) {
                goal = tracked.blockPosition();
                requestRecompute(0, false);
            }
        }

        if (this.steps != null && breakPos == null) {
            Vec3 p = mob.position();
            if (p.distanceToSqr(lastPos) > 0.0025) {
                lastPos = p;
                stuck = 0;
            } else {
                stuck += mob.horizontalCollision ? 3 : 1;
                if (stuck > 20 && mob.onGround()) mob.getJumpControl().jump();
                if (stuck > 30) {
                    stuck = 0;
                    if (++stuckRecomputes >= MAX_STUCK_RECOMPUTES) markUnreachable(now);
                    else requestRecompute(2, false);
                }
            }
        }
    }

    private void hold() {
        mob.setSpeed(0F);
        mob.setXxa(0F);
        mob.setZza(0F);
        mob.getMoveControl().setWantedPosition(mob.getX(), mob.getY(), mob.getZ(), 0);
    }

    private void startMining(BlockPos pos) {
        hold();
        breakPos = pos.immutable();
        breakTicks = 0;
        breakTotal = 0;
        lastStage = -1;
        breakExpected = Math.max(1, expectedTicks(mob, level.getBlockState(pos), pos));
        if (mob instanceof AnimatedAttacker aa) {
            // НЕ выставляем breakingBlock — им владеют goal'ы, иначе они сбросят нас через stop().
            aa.setAttackTicks(0);
            aa.setAttackingState(true);
            aa.resetStuckDetection();
        }
        mob.swing(InteractionHand.MAIN_HAND);
    }

    private void stopMining() {
        if (breakPos != null) level.destroyBlockProgress(mob.getId(), breakPos, -1);
        breakPos = null;
        lastStage = -1;
        if (mob instanceof AnimatedAttacker aa) {
            aa.setAttackingState(false);
            // breakingBlock не трогаем — им владеют goal'ы.
        }
    }

    private void tickMining() {
        if (level.isClientSide) { stopMining(); return; }
        BlockState st = level.getBlockState(breakPos);
        if (st.isAir()) { stopMining(); return; }
        if (!canBreak(level, breakPos, st, level::getBlockState)
                || mob.getEyePosition().distanceTo(Vec3.atCenterOf(breakPos)) > BREAK_REACH) {
            stopMining();
            requestRecompute(2, false);
            return;
        }
        if (++breakTotal > breakExpected * 2L + 60) {
            stopMining();
            requestRecompute(2, false);
            return;
        }

        // Пока мы ломаем, моб стоит на месте — не даём goal'ам решить, что он застрял.
        if (mob instanceof AnimatedAttacker aa) {
            aa.setStuckTicks(0);
            aa.setLastPos(mob.position());
            int len = Math.max(2, aa.getAttackAnimationLength());
            if (breakTotal % len == len - 1) aa.setAttackingState(false);
            else if (!aa.isAttackingState()) aa.setAttackingState(true);
            aa.setAttackTicks(breakTicks);
        }

        Vec3 c = Vec3.atCenterOf(breakPos);
        mob.getLookControl().setLookAt(c.x, c.y, c.z, 45F, 45F);
        Vec3 view = mob.getViewVector(1F);
        Vec3 to = c.subtract(mob.getEyePosition());
        if (to.lengthSqr() > 1.0E-6 && view.dot(to.normalize()) < 0.9063) return;

        breakTicks++;
        if (breakTicks % 6 == 1) mob.swing(InteractionHand.MAIN_HAND);
        int stage = Mth.clamp(breakTicks * 10 / breakExpected, 0, 9);
        if (stage != lastStage) {
            level.destroyBlockProgress(mob.getId(), breakPos, stage);
            lastStage = stage;
        }
        if (breakTicks % 4 == 0) {
            SoundType snd = st.getSoundType(level, breakPos, mob);
            level.playSound(null, breakPos, snd.getHitSound(), SoundSource.BLOCKS,
                    (snd.getVolume() + 1F) / 4F, snd.getPitch() * 0.875F);
            if (level instanceof ServerLevel sl) {
                sl.sendParticles(new BlockParticleOption(ParticleTypes.BLOCK, st),
                        c.x, c.y, c.z, 4, 0.15, 0.15, 0.15, 0.02);
            }
        }
        if (breakTicks >= breakExpected) {
            level.destroyBlock(breakPos, true, mob);
            stopMining();
        }
    }

    static boolean canBreak(Level level, BlockPos pos, BlockState st, Function<BlockPos, BlockState> get) {
        if (st.isAir() || !st.getFluidState().isEmpty()) return false;
        if (st.getDestroySpeed(level, pos) < 0) return false;
        if (!level.getWorldBorder().isWithinBounds(pos)) return false;
        Block b = st.getBlock();
        if (b == Blocks.OBSIDIAN || b == Blocks.CRYING_OBSIDIAN || b == Blocks.REINFORCED_DEEPSLATE) return false;
        BlockState above = get.apply(pos.above());
        // Любая жидкость сверху/сбоку = риск затопить тоннель и утопить моба.
        if (above == null || above.getBlock() instanceof FallingBlock || !above.getFluidState().isEmpty()) return false;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockState s = get.apply(pos.relative(d));
            if (s == null || !s.getFluidState().isEmpty()) return false;
        }
        return true;
    }

    static int expectedTicks(Mob mob, BlockState st, BlockPos pos) {
        float h = st.getDestroySpeed(mob.level(), pos);
        if (h < 0) return Integer.MAX_VALUE;
        if (h == 0) return 1;
        float speed = (float) MINING_SPEED;
        ItemStack tool = mob.getMainHandItem();
        if (!tool.isEmpty()) {
            float ts = tool.getDestroySpeed(st);
            if (ts > 1.0F) speed *= ts;
        }
        int div = st.requiresCorrectToolForDrops() ? 100 : 30;
        long ticks = (long) Math.ceil(h * div / speed);
        return (int) Mth.clamp(ticks, 1L, (long) Integer.MAX_VALUE);
    }

    private static final class Step {
        final BlockPos pos;
        BlockPos[] breaks;
        final boolean ascend;
        Step(BlockPos p, BlockPos[] b, boolean a) { pos = p; breaks = b; ascend = a; }
    }

    private record Plan(List<Step> steps, boolean reached) { }

    private static final class Planner {
        private static final byte UNLOADED = 0, OPEN = 1, SOLID = 2, WATER = 3, LAVA = 4, DANGER = 5, WEB = 6;
        private static final int WALK = 10, DIAG = 14, ASCEND = 6, FALLB = 2, WATERC = 6, BPEN = 4;
        private static final int[] DX = {1, 1, 0, -1, -1, -1, 0, 1};
        private static final int[] DZ = {0, 1, 1, 1, 0, -1, -1, -1};
        private final Level level;
        private final Mob mob;
        private final boolean allowBreak;
        private final int layers, maxFall, btc = BREAK_TICK_COST;
        private final double maxRise;
        private final boolean single;
        private final int[] colX, colZ;
        private final Long2ObjectOpenHashMap<Col> cache = new Long2ObjectOpenHashMap<>(2048);
        private final BlockPos.MutableBlockPos mut = new BlockPos.MutableBlockPos();
        private BlockPos goalRef;
        private int accuracy;
        private PriorityQueue<N> open;
        private Long2IntOpenHashMap best;
        private N bestPart;

        private static final class Col {
            byte kind;
            double top;
            BlockState state;
            boolean checked, breakable;
            int ticks;
        }

        private static final class N {
            final int x, y, z;
            final long key;
            final N parent;
            int g, h, f;
            BlockPos[] breaks;
            boolean ascend;
            N(int x, int y, int z, N p) { this.x = x; this.y = y; this.z = z; key = BlockPos.asLong(x, y, z); parent = p; }
        }

        Planner(Mob mob, Level level, boolean allowBreak) {
            this.mob = mob;
            this.level = level;
            this.allowBreak = allowBreak;
            float w = mob.getBbWidth();
            int mn = Mth.floor(0.5 - w / 2 + 1e-4);
            int mx = Mth.floor(0.5 + w / 2 - 1e-4);
            List<int[]> cs = new ArrayList<>();
            for (int ox = mn; ox <= mx; ox++) {
                for (int oz = mn; oz <= mx; oz++) {
                    cs.add(new int[]{ox, oz});
                }
            }
            colX = new int[cs.size()];
            colZ = new int[cs.size()];
            for (int i = 0; i < cs.size(); i++) {
                colX[i] = cs.get(i)[0];
                colZ[i] = cs.get(i)[1];
            }
            single = cs.size() == 1;
            layers = Math.max(1, Mth.ceil(mob.getBbHeight() - 1e-4));
            boolean jump = mob.getAttributeValue(Attributes.JUMP_STRENGTH) > 0;
            maxRise = Math.max(mob.maxUpStep(), jump ? 1.25 : 0);
            maxFall = Math.min(MAX_FALL, Math.max(1, mob.getMaxFallDistance()));
        }

        Plan find(BlockPos start, BlockPos goal, int acc) {
            this.accuracy = Math.max(0, acc);
            this.goalRef = goal;
            int sx = start.getX();
            int sy = start.getY();
            int sz = start.getZ();
            for (int d : new int[]{0, 1, -1, 2, -2}) {
                if (stand(sx, sy + d, sz, null) >= 0) { sy += d; break; }
            }
            if (goalTest(sx, sy, sz)) return new Plan(new ArrayList<>(), true);
            Budget budget = Budget.of(level);
            if (!budget.has()) return null;
            open = new PriorityQueue<>((a, b) -> Integer.compare(a.f, b.f));
            best = new Long2IntOpenHashMap(1024);
            best.defaultReturnValue(Integer.MAX_VALUE);
            N s = new N(sx, sy, sz, null);
            s.g = 0;
            s.h = h(sx, sy, sz);
            s.f = s.h;
            bestPart = s;
            int startH = s.h;
            open.add(s);
            best.put(s.key, 0);
            int exp = 0;
            long slice = System.nanoTime();
            while (!open.isEmpty() && exp < MAX_NODES) {
                N u = open.poll();
                if (u.g > best.get(u.key)) continue;
                if (goalTest(u.x, u.y, u.z)) return new Plan(build(u), true);
                exp++;
                if ((exp & 31) == 0) {
                    long now = System.nanoTime();
                    boolean ok = budget.use(32, now - slice);
                    slice = now;
                    if (!ok) break;
                }
                expand(u);
            }
            if (bestPart != s && bestPart.h < startH) return new Plan(build(bestPart), false);
            return null;
        }

        private void expand(N u) {
            for (int d = 0; d < 8; d++) {
                boolean diag = (d & 1) == 1;
                if (diag && !single) continue;
                int nx = u.x + DX[d];
                int nz = u.z + DZ[d];
                int base = diag ? DIAG : WALK;
                move(u, nx, u.y, nz, base, diag, false);
                move(u, nx, u.y + 1, nz, base + ASCEND, diag, true);
                for (int k = 1; k <= maxFall; k++) {
                    int ny = u.y - k;
                    Col sup = col(nx, ny - 1, nz);
                    if (sup.kind == SOLID && sup.top >= 0.45 && sup.top <= 1.05) {
                        move(u, nx, ny, nz, base + FALLB * k, diag, false);
                        break;
                    }
                    if (sup.kind != OPEN && sup.kind != WATER) break;
                }
            }
            if (single && allowBreak) {
                Col f = col(u.x, u.y - 1, u.z);
                if (f.kind == SOLID && breakable(u.x, u.y - 1, u.z, f)) {
                    Col b = col(u.x, u.y - 2, u.z);
                    if (b.kind == SOLID && b.top >= 0.45 && b.top <= 1.05) {
                        relax(u, u.x, u.y - 1, u.z, WALK + f.ticks * btc + BPEN,
                                Collections.singletonList(new BlockPos(u.x, u.y - 1, u.z)), false);
                    }
                }
            }
        }

        private void move(N u, int nx, int ny, int nz, int base, boolean diag, boolean ascend) {
            if (ny < level.getMinBuildHeight() + 1 || ny + layers >= level.getMaxBuildHeight()) return;
            double cur = top(u.x, u.y, u.z);
            if (cur < 0) cur = u.y;
            double nt = top(nx, ny, nz);
            if (nt < 0 || nt - cur > maxRise + 0.05) return;
            List<BlockPos> br = allowBreak ? new ArrayList<>(2) : null;
            int water = stand(nx, ny, nz, br);
            if (water < 0) return;
            // Любое падение (включая на 1 блок): колонна над точкой приземления свободна.
            if (ny < u.y) {
                if (br != null && !br.isEmpty()) return;
                if (!clear(nx, ny + layers, nz, u.y + layers - 1)) return;
            }
            if (ascend) {
                for (int i = 0; i < colX.length; i++) {
                    int ax = u.x + colX[i];
                    int az = u.z + colZ[i];
                    Col c = col(ax, u.y + layers, az);
                    if (c.kind == OPEN || c.kind == WATER) continue;
                    if (br != null && (c.kind == SOLID || c.kind == DANGER || c.kind == WEB)
                            && breakable(ax, u.y + layers, az, c)) {
                        add(br, ax, u.y + layers, az);
                    } else {
                        return;
                    }
                }
            }
            if (diag) {
                if (br != null && !br.isEmpty()) return;
                int lo = Math.min(u.y, ny);
                int hi = Math.max(u.y, ny) + layers - 1;
                if (!clear(nx, lo, u.z, hi) || !clear(u.x, lo, nz, hi)) return;
            }
            int cost = base + water;
            if (br != null) {
                for (BlockPos p : br) cost += col(p.getX(), p.getY(), p.getZ()).ticks * btc + BPEN;
            }
            relax(u, nx, ny, nz, cost, br, ascend);
        }

        private void relax(N u, int x, int y, int z, int cost, List<BlockPos> br, boolean asc) {
            long key = BlockPos.asLong(x, y, z);
            int g = u.g + cost;
            if (g >= best.get(key)) return;
            best.put(key, g);
            N n = new N(x, y, z, u);
            n.g = g;
            n.h = h(x, y, z);
            n.f = g + n.h;
            n.breaks = (br == null || br.isEmpty()) ? null : br.toArray(new BlockPos[0]);
            n.ascend = asc && y > u.y;
            open.add(n);
            if (n.h < bestPart.h || (n.h == bestPart.h && n.g > bestPart.g)) bestPart = n;
        }

        // Строим ВСЮ цепочку от старта к цели (без обрезки со стороны цели).
        private List<Step> build(N u) {
            ArrayList<Step> out = new ArrayList<>();
            N c = u;
            while (c != null && c.parent != null) {
                out.add(new Step(BlockPos.of(c.key), c.breaks, c.ascend));
                c = c.parent;
            }
            Collections.reverse(out);
            return out;
        }

        private boolean goalTest(int x, int y, int z) {
            return Math.abs(x - goalRef.getX()) <= accuracy
                    && Math.abs(z - goalRef.getZ()) <= accuracy
                    && Math.abs(y - goalRef.getY()) <= 1;
        }

        // Эвристика допустима: goalTest принимает |dy|<=1, поэтому вертикаль считаем
        // только сверх этой полосы.
        private int h(int x, int y, int z) {
            int dx = Math.abs(x - goalRef.getX());
            int dz = Math.abs(z - goalRef.getZ());
            int ady = Math.max(0, Math.abs(y - goalRef.getY()) - 1);
            int vert = y > goalRef.getY() ? ady * (WALK + ASCEND) : ady * FALLB;
            return max(dx, dz) * WALK + Math.min(dx, dz) * (DIAG - WALK) + vert;
        }

        private static int max(int a, int b) { return Math.max(a, b); }

        private Col col(int x, int y, int z) {
            mut.set(x, y, z);
            long key = mut.asLong();
            Col c = cache.get(key);
            if (c != null) return c;
            c = new Col();
            if (y < level.getMinBuildHeight() || y >= level.getMaxBuildHeight() || !level.isLoaded(mut)) {
                c.kind = UNLOADED;
            } else {
                BlockState s = level.getBlockState(mut);
                c.state = s;
                if (s.isAir()) {
                    c.kind = OPEN;
                } else if (s.getFluidState().is(FluidTags.LAVA)) {
                    c.kind = LAVA;
                } else if (danger(s)) {
                    c.kind = DANGER;
                } else if (s.is(Blocks.COBWEB)) {
                    c.kind = WEB;
                } else {
                    VoxelShape sh = s.getCollisionShape(level, mut);
                    double my = sh.isEmpty() ? 0 : sh.max(Direction.Axis.Y);
                    if (my > 0.125) {
                        c.kind = SOLID;
                        c.top = my;
                    } else if (s.getFluidState().is(FluidTags.WATER)) {
                        c.kind = WATER;
                    } else {
                        c.kind = OPEN;
                    }
                }
            }
            cache.put(key, c);
            return c;
        }

        private BlockState stateAt(BlockPos p) {
            return col(p.getX(), p.getY(), p.getZ()).state;
        }

        private static boolean danger(BlockState s) {
            Block b = s.getBlock();
            return b == Blocks.FIRE || b == Blocks.SOUL_FIRE || b == Blocks.CACTUS
                    || b == Blocks.SWEET_BERRY_BUSH || b == Blocks.MAGMA_BLOCK
                    || b == Blocks.WITHER_ROSE || b == Blocks.POWDER_SNOW
                    || b == Blocks.POINTED_DRIPSTONE
                    || ((b == Blocks.CAMPFIRE || b == Blocks.SOUL_CAMPFIRE)
                    && s.getValue(CampfireBlock.LIT));
        }

        private boolean breakable(int x, int y, int z, Col c) {
            if (!allowBreak || c.state == null || c.kind == LAVA || c.kind == WATER || c.kind == UNLOADED) return false;
            if (!c.checked) {
                c.checked = true;
                BlockPos p = new BlockPos(x, y, z);
                c.breakable = canBreak(level, p, c.state, this::stateAt);
                c.ticks = c.breakable ? expectedTicks(mob, c.state, p) : 0;
                if (c.ticks > MAX_BREAK_TICKS) c.breakable = false; // не ломаем слишком долго
            }
            return c.breakable;
        }

        private double top(int x, int y, int z) {
            Col c = col(x, y - 1, z);
            return (c.kind == SOLID && c.top >= 0.45 && c.top <= 1.05) ? (y - 1) + c.top : -1;
        }

        private int stand(int x, int y, int z, List<BlockPos> br) {
            int water = 0;
            for (int i = 0; i < colX.length; i++) {
                int cx = x + colX[i];
                int cz = z + colZ[i];
                Col sup = col(cx, y - 1, cz);
                if (sup.kind != SOLID || sup.top < 0.45 || sup.top > 1.05) return -1;
                for (int ly = 0; ly < layers; ly++) {
                    Col c = col(cx, y + ly, cz);
                    if (c.kind == OPEN) continue;
                    if (c.kind == WATER) {
                        water += WATERC;
                        continue;
                    }
                    if (br != null && (c.kind == SOLID || c.kind == DANGER || c.kind == WEB)
                            && breakable(cx, y + ly, cz, c)) {
                        add(br, cx, y + ly, cz);
                        continue;
                    }
                    return -1;
                }
            }
            return water;
        }

        private boolean clear(int x, int a, int z, int b) {
            for (int y = a; y <= b; y++) {
                Col c = col(x, y, z);
                if (c.kind != OPEN && c.kind != WATER) return false;
            }
            return true;
        }

        private static void add(List<BlockPos> l, int x, int y, int z) {
            BlockPos p = new BlockPos(x, y, z);
            if (!l.contains(p)) l.add(p);
        }
    }
}