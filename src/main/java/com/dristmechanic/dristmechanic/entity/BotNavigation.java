package com.dristmechanic.dristmechanic.entity;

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
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Навигация ботов: ломание блоков - ЧАСТЬ пути (Baritone-lite), не надстройка.
 * A* по клеткам "ног"; каждое движение несёт список блоков для слома и стоимость в тиках.
 * Исполнитель: сломать -> перейти -> сломать... Устойчивость: таймаут шага, чёрный список
 * клеток, физический выход из застревания, пересчёт при изменении мира, трекинг цели.
 * Поиск бюджетный (ноды+нс на тик, общие на всех ботов).
 *
 * КРАШ-ФИКС: level.destroyBlock синхронно зовёт ServerLevel.sendBlockUpdated ->
 * shouldRecomputePath -> requestRecompute -> stopMining -> mineQueue=null, затем advanceMine
 * читал null. Флаг breakingOwnBlock запрещает повторный вход + null-страховки.
 *
 * ВЗГЛЯД (переписано): ванильный LookControl не годится для копания, потому что:
 *  - Mob.serverAiStep тикает navigation.tick() РАНЬШЕ lookControl.tick(), т.е. LookControl
 *    перетирает поворот, выставленный навигацией;
 *  - LookControl.resetXRotOnTick() по умолчанию true: каждый тик pitch сбрасывается в 0 и
 *    доворачивается не более чем на xMaxRotAngle => угол НЕ накапливается выше лимита.
 *    Для блока под ногами (pitch ~90) взгляд застревает на ~45 и гейт dot никогда не проходит;
 *  - clampHeadYaw() режет yaw головы до bodyYaw +/- getMaxHeadYRot() (75), пока навигация не idle.
 * Поэтому во время копания навигация САМА ведёт сглаженный взгляд с полным диапазоном pitch,
 * доворачивает корпус к цели и скармливает LookControl ту же сглаженную точку с лимитами 360,
 * чтобы тот воспроизводил наш угол, а не сбрасывал его. Остальная логика пути не тронута.
 */
public class BotNavigation extends PathNavigation {

    private static final boolean DEBUG = false;

    private static final int WALK = 10, DIAG = 14, ASCEND = 6, FALL_PER = 2, WATERC = 6;
    private static final int BREAK_FACTOR = 2, BREAK_PENALTY = 4;
    private static final double MINING_SPEED = 1.0;
    private static final double BREAK_REACH = 4.5;
    private static final int MAX_FALL = 3;
    private static final int STEP_TIMEOUT_SLACK = 100;
    private static final int MAX_NODES = 2500;
    private static final int NODES_PER_TICK = 5000;
    private static final long NANOS_PER_TICK = 1_500_000L;
    private static final int PATH_CAP = 512;

    // Параметры взгляда при копании: скорость доворота (град/тик) и порог выравнивания.
    private static final float AIM_YAW_SPEED = 45.0F;
    private static final float AIM_PITCH_SPEED = 45.0F;
    private static final double AIM_DOT = 0.9063; // cos(25 град) - ждём, пока взгляд войдёт в конус

    private static long bTick = Long.MIN_VALUE;
    private static int bNodes;
    private static long bNanos;
    private static void bReset(Level l) { long t = l.getGameTime(); if (t != bTick) { bTick = t; bNodes = 0; bNanos = 0; } }
    private static boolean bHas(Level l) { bReset(l); return bNodes < NODES_PER_TICK && bNanos < NANOS_PER_TICK; }
    private static boolean bUse(Level l, int n, long ns) { bReset(l); bNodes += n; bNanos += ns; return bNodes <= NODES_PER_TICK && bNanos <= NANOS_PER_TICK; }

    private List<Move> plan;
    private int planIndex;
    private Path wrapped;
    private BlockPos goal;
    private LivingEntity tracked;
    private int accuracy = 1;
    private boolean computing;
    private long computeAt;
    private int searchFails;
    private long cooldownUntil;
    private BlockPos cooldownGoal;
    private final HashMap<Long, Long> avoid = new HashMap<>();

    private BlockPos[] mineQueue;
    private int mineIndex;
    private int mineTicks;
    private int mineTotal;
    private int mineExpected;
    private int lastStage = -1;
    private boolean breakingOwnBlock;

    // Сглаженный взгляд, которым навигация управляет напрямую во время копания.
    private float aimYaw;
    private float aimPitch;
    private boolean aimInit;

    private int stepTicks;
    private Vec3 lastPos = Vec3.ZERO;
    private int stuckTicks;
    private int unsticks;
    private int strafeTicks;
    private long lastTrack;

    public BotNavigation(Mob mob, Level level) {
        super(mob, level);
        setCanFloat(true);
    }

    @Override
    protected PathFinder createPathFinder(int n) {
        this.nodeEvaluator = new WalkNodeEvaluator();
        return new PathFinder(this.nodeEvaluator, 1);
    }

    @Override protected boolean canUpdatePath() { return !mob.isPassenger(); }
    @Override protected Vec3 getTempMobPos() { return mob.position(); }
    @Override protected void trimPath() { }

    @Override
    public boolean moveTo(double x, double y, double z, double s) {
        return setTarget(BlockPos.containing(x, y, z), null, 0, s);
    }

    @Override
    public boolean moveTo(double x, double y, double z, int acc, double s) {
        return setTarget(BlockPos.containing(x, y, z), null, acc, s);
    }

    @Override
    public boolean moveTo(Entity e, double s) {
        return setTarget(e.blockPosition(), e instanceof LivingEntity le ? le : null, 0, s);
    }

    @Override
    public boolean moveTo(@Nullable Path p, double s) {
        if (p == null) { stop(); return false; }
        if (p == wrapped && plan != null && !computing) { this.speedModifier = s; return true; }
        return setTarget(p.getTarget(), null, this.accuracy, s);
    }

    @Override
    public Path createPath(BlockPos p, int acc) {
        setTarget(p, null, Math.max(0, acc), speedModifier <= 0 ? 1 : speedModifier);
        return wrapped;
    }

    @Override public Path createPath(BlockPos p, int acc, int u) { return createPath(p, acc); }

    @Override
    public Path createPath(Entity e, int acc) {
        setTarget(e.blockPosition(), e instanceof LivingEntity le ? le : null, Math.max(0, acc), 1);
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
    @Override public boolean isDone() { return plan == null && !computing && mineQueue == null; }
    @Override public boolean isInProgress() { return !isDone(); }
    @Override public boolean isStuck() { return stuckTicks > 20; }

    @Override
    public boolean isStableDestination(BlockPos p) {
        BlockPos b = p.below();
        BlockState s = level.getBlockState(b);
        return !s.isAir() && s.getCollisionShape(level, b).max(Direction.Axis.Y) >= 0.45;
    }

    @Override
    public boolean shouldRecomputePath(BlockPos p) {
        if (breakingOwnBlock) return false; // свой сломанный блок: не сбрасываем очередь
        if (plan == null) return false;
        for (int i = planIndex; i < plan.size(); i++) {
            Move m = plan.get(i);
            if (m.to().distSqr(p) <= 4) { requestRecompute(1, true); return true; }
            if (m.breaks() != null) {
                for (BlockPos b : m.breaks()) {
                    if (b.distSqr(p) <= 2) { requestRecompute(1, true); return true; }
                }
            }
        }
        return false;
    }

    @Override
    public void stop() {
        stopMining();
        plan = null;
        wrapped = null;
        this.path = null;
        goal = null;
        tracked = null;
        computing = false;
        searchFails = 0;
        stuckTicks = 0;
        unsticks = 0;
        strafeTicks = 0;
        breakingOwnBlock = false;
        aimInit = false;
        hold();
    }

    private boolean setTarget(BlockPos p, LivingEntity e, int acc, double s) {
        this.speedModifier = s;
        if (p == null) { stop(); return false; }
        long now = level.getGameTime();
        acc = Math.max(0, acc);
        if (now < cooldownUntil && p.equals(cooldownGoal)) { tracked = e; return false; }
        boolean same = goal != null && this.accuracy == acc
                && goal.distSqr(p) <= (acc == 0 ? 0 : acc * acc + 1);
        if (same && plan != null && !computing) { tracked = e; return true; }
        stopMining();
        goal = p.immutable();
        tracked = e;
        accuracy = acc;
        searchFails = 0;
        stuckTicks = 0;
        unsticks = 0;
        strafeTicks = 0;
        stepTicks = 0;
        lastPos = mob.position();
        plan = null;
        wrapped = null;
        this.path = null;
        computing = true;
        computeAt = now;
        compute(now);
        return true;
    }

    private void requestRecompute(int delay, boolean keepPath) {
        stopMining();
        computing = true;
        computeAt = level.getGameTime() + delay;
        if (!keepPath) { plan = null; wrapped = null; this.path = null; }
    }

    private boolean compute(long now) {
        if (goal == null) { computing = false; return false; }
        if (now < cooldownUntil && goal.equals(cooldownGoal)) { computing = false; return false; }
        if (!avoid.isEmpty()) avoid.values().removeIf(u -> u <= now);
        if (!bHas(level)) { computeAt = now + 1; return false; }
        boolean allowBreak = mob.isAggressive() || tracked != null;
        Plan p = new Planner(mob, level, allowBreak, avoid, now).find(mob.blockPosition(), goal, accuracy);
        if (DEBUG) System.out.println("[BotNav] compute " + mob.getName().getString() + " goal=" + goal
                + " -> " + (p == null ? "NULL" : p.moves().size() + " reached=" + p.reached()));
        if (p == null || (!p.reached() && p.moves().isEmpty())) {
            if (++searchFails >= 3) {
                cooldownUntil = now + 100;
                cooldownGoal = goal;
                computing = false;
                plan = null; wrapped = null; this.path = null;
            } else {
                computeAt = now + 15;
            }
            return false;
        }
        searchFails = 0;
        plan = p.moves();
        planIndex = 0;
        wrapped = wrap(p);
        this.path = wrapped;
        computing = false;
        stepTicks = 0;
        stuckTicks = 0;
        lastPos = mob.position();
        return true;
    }

    private Path wrap(Plan p) {
        List<Node> ns = new ArrayList<>(p.moves().size() + 1);
        BlockPos mp = mob.blockPosition();
        Node f = new Node(mp.getX(), mp.getY(), mp.getZ());
        f.type = PathType.WALKABLE;
        ns.add(f);
        for (Move m : p.moves()) {
            Node n = new Node(m.to().getX(), m.to().getY(), m.to().getZ());
            n.type = PathType.WALKABLE;
            ns.add(n);
        }
        return new Path(ns, goal, p.reached());
    }

    private static boolean withinAccuracy(BlockPos a, BlockPos b, int acc) {
        return Math.abs(a.getX() - b.getX()) <= acc
                && Math.abs(a.getZ() - b.getZ()) <= acc
                && Math.abs(a.getY() - b.getY()) <= 1;
    }

    private void blacklist(BlockPos pos, long until) { avoid.put(pos.asLong(), until); }

    private void invalidateStep(long now) {
        if (plan != null && planIndex < plan.size()) blacklist(plan.get(planIndex).to(), now + 120);
        stopMining();
        plan = null; wrapped = null; this.path = null;
        requestRecompute(1, false);
    }

    @Override
    public void tick() {
        this.tick++;
        if (mob.isRemoved() || mob.isDeadOrDying()) { stop(); return; }
        long now = level.getGameTime();

        if (mineQueue != null) {
            hold();
            tickMining(now);
            if (mineQueue != null || plan == null) return;
        }

        if (computing && now >= computeAt && !compute(now)) return;

        if (tracked != null && now - lastTrack >= 10) {
            lastTrack = now;
            if (!tracked.isAlive()) { stop(); return; }
            BlockPos ep = tracked.blockPosition();
            if (goal == null || !ep.equals(goal)) {
                boolean need = plan == null || wrapped == null || !wrapped.canReach()
                        || !withinAccuracy(ep, wrapped.getTarget(), accuracy);
                goal = ep;
                if (need) requestRecompute(0, true);
            }
        }

        List<Move> path = this.plan;
        if (path == null) {
            if (!computing) hold();
            return;
        }

        if (strafeTicks > 0) {
            strafeTicks--;
            mob.getMoveControl().setWantedPosition(mob.getX(), mob.getY(), mob.getZ(), Math.max(speedModifier, 0.5));
            mob.getMoveControl().strafe(-0.35F, (mob.getRandom().nextFloat() - 0.5F) * 1.0F);
            return;
        }

        while (planIndex < path.size()) {
            Move m = path.get(planIndex);
            if (m.breaks() != null) {
                BlockPos target = null;
                boolean blocked = false;
                for (BlockPos bp : m.breaks()) {
                    BlockState st = level.getBlockState(bp);
                    if (st.isAir()) continue;
                    if (canBreak(level, bp, st)) { target = bp; break; }
                    if (!st.getCollisionShape(level, bp).isEmpty()) { blocked = true; break; }
                }
                if (blocked) { invalidateStep(now); return; }
                if (target != null) {
                    if (mob.getEyePosition().distanceTo(Vec3.atCenterOf(target)) <= BREAK_REACH) {
                        startMining(m.breaks(), target);
                        return;
                    }
                    invalidateStep(now); return;
                }
                path.set(planIndex, m.withoutBreaks());
                m = path.get(planIndex);
            }
            Vec3 t = Vec3.atBottomCenterOf(m.to());
            double hx = t.x - mob.getX();
            double hz = t.z - mob.getZ();
            double h2 = hx * hx + hz * hz;
            double dy = mob.getY() - m.to().getY();
            if (h2 < 0.16 && dy > -0.6 && dy < 1.25) {
                planIndex++;
                stepTicks = 0;
                continue;
            }
            stepTicks++;
            if (stepTicks > m.cost() + STEP_TIMEOUT_SLACK) { invalidateStep(now); return; }
            mob.getMoveControl().setWantedPosition(t.x, m.to().getY(), t.z, speedModifier);
            if (m.ascend() && mob.onGround() && mob.maxUpStep() < 1.0 && h2 < 0.64) {
                mob.getJumpControl().jump();
            }
            break;
        }

        if (this.plan != null && planIndex >= path.size()) {
            boolean reached = wrapped != null && wrapped.canReach();
            BlockPos end = path.isEmpty() ? mob.blockPosition() : path.get(path.size() - 1).to();
            this.plan = null;
            wrapped = null;
            this.path = null;
            if (tracked != null && tracked.isAlive()) {
                BlockPos ep = tracked.blockPosition();
                goal = ep;
                if (!withinAccuracy(end, ep, accuracy)) requestRecompute(0, false);
            } else if (!reached && goal != null) {
                requestRecompute(0, false);
            }
        }

        if (this.plan != null && mineQueue == null) {
            Vec3 p = mob.position();
            if (p.distanceToSqr(lastPos) > 0.0025) {
                lastPos = p;
                stuckTicks = 0;
                unsticks = 0;
            } else {
                stuckTicks += mob.horizontalCollision ? 3 : 1;
                if (stuckTicks > 25) {
                    stuckTicks = 0;
                    if (++unsticks <= 2) {
                        if (mob.getAttributeValue(Attributes.JUMP_STRENGTH) > 0) mob.getJumpControl().jump();
                        mob.setYRot(mob.getYRot() + (mob.getRandom().nextFloat() - 0.5F) * 120F);
                        strafeTicks = 6;
                    } else {
                        unsticks = 0;
                        if (planIndex < path.size()) blacklist(path.get(planIndex).to(), now + 120);
                        this.plan = null; wrapped = null; this.path = null;
                        requestRecompute(1, false);
                    }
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

    // ============================ ВЗГЛЯД ============================

    /** Точка прицеливания: центр формы коллизии блока (для неполных блоков - их реальный центр). */
    private Vec3 aimPoint(BlockPos bp) {
        VoxelShape sh = level.getBlockState(bp).getCollisionShape(level, bp);
        if (sh.isEmpty()) return Vec3.atCenterOf(bp);
        AABB b = sh.bounds();
        return new Vec3(bp.getX() + (b.minX + b.maxX) * 0.5,
                bp.getY() + (b.minY + b.maxY) * 0.5,
                bp.getZ() + (b.minZ + b.maxZ) * 0.5);
    }

    private static float stepAngle(float cur, float target, float max) {
        return cur + Mth.clamp(Mth.wrapDegrees(target - cur), -max, max);
    }

    /**
     * Наводит взгляд на блок: полный диапазон pitch, сглаженный доворот, корпус к цели.
     * LookControl тикает после навигации и иначе сбрасывает pitch (resetXRotOnTick) и режет
     * yaw головы, поэтому скармливаем ему ту же сглаженную точку с лимитами 360 - он
     * воспроизводит наш угол, а не сбрасывает его.
     */
    private void aimAt(BlockPos bp) {
        Vec3 eye = mob.getEyePosition();
        Vec3 aim = aimPoint(bp);
        double dx = aim.x - eye.x, dy = aim.y - eye.y, dz = aim.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float wantYaw = (float) (Math.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0F;
        float wantPitch = (float) (-(Math.atan2(dy, horiz) * (180.0 / Math.PI)));

        if (!aimInit) { aimYaw = mob.getYRot(); aimPitch = mob.getXRot(); aimInit = true; }
        aimYaw = stepAngle(aimYaw, wantYaw, AIM_YAW_SPEED);
        aimPitch = Mth.clamp(aimPitch + Mth.clamp(wantPitch - aimPitch, -AIM_PITCH_SPEED, AIM_PITCH_SPEED), -89.9F, 89.9F);

        // Полный контроль поворота: голова, корпус и "взгляд" (yRot) - на цель.
        mob.setYRot(aimYaw);
        mob.setYHeadRot(aimYaw);
        mob.setXRot(aimPitch);
        mob.yBodyRot = aimYaw; // корпус к цели, чтобы clamp головы +/-75 не резал yaw

        // Точка вдоль нашего сглаженного взгляда: LookControl вычислит из неё ровно наш угол.
        double d = Math.max(1.0, eye.distanceTo(aim));
        double yr = Math.toRadians(aimYaw), pr = Math.toRadians(aimPitch);
        double fx = -Math.sin(yr) * Math.cos(pr);
        double fy = -Math.sin(pr);
        double fz = Math.cos(yr) * Math.cos(pr);
        mob.getLookControl().setLookAt(eye.x + fx * d, eye.y + fy * d, eye.z + fz * d, 360.0F, 360.0F);
    }

    // ============================ КОПАНИЕ ============================

    private void startMining(BlockPos[] queue, BlockPos first) {
        hold();
        mineQueue = queue;
        mineIndex = 0;
        for (int i = 0; i < queue.length; i++) if (queue[i].equals(first)) { mineIndex = i; break; }
        mineTicks = 0;
        mineTotal = 0;
        lastStage = -1;
        aimInit = false; // взгляд стартует от текущего поворота и плавно доворачивает
        mineExpected = expectedTicks(mob, level.getBlockState(first), first);
        if (mob instanceof AnimatedAttacker aa) {
            aa.setBreakingBlock(first);
            aa.setAttackTicks(0);
            aa.setAttackingState(true);
        }
        mob.swing(InteractionHand.MAIN_HAND);
    }

    private void stopMining() {
        if (mineQueue == null) return; // не трогаем анимацию атаки, если не копаем
        level.destroyBlockProgress(mob.getId(), mineQueue[mineIndex], -1);
        mineQueue = null;
        lastStage = -1;
        aimInit = false;
        if (mob instanceof AnimatedAttacker aa) {
            aa.setBreakingBlock(null);
            aa.setAttackingState(false);
        }
    }

    private void finishMining() {
        mineQueue = null;
        lastStage = -1;
        aimInit = false;
        if (mob instanceof AnimatedAttacker aa) {
            aa.setBreakingBlock(null);
            aa.setAttackingState(false);
        }
        if (plan != null && planIndex < plan.size()) {
            Move m = plan.get(planIndex);
            if (m.breaks() != null) plan.set(planIndex, m.withoutBreaks());
        }
    }

    private void advanceMine() {
        if (mineQueue == null) return; // страховка от повторного входа
        level.destroyBlockProgress(mob.getId(), mineQueue[mineIndex], -1);
        mineIndex++;
        if (mineIndex >= mineQueue.length) { finishMining(); return; }
        mineTicks = 0;
        mineTotal = 0;
        lastStage = -1;
        aimInit = false;
        BlockPos nx = mineQueue[mineIndex];
        mineExpected = expectedTicks(mob, level.getBlockState(nx), nx);
        if (mob instanceof AnimatedAttacker aa) {
            aa.setBreakingBlock(nx);
            aa.setAttackTicks(0);
        }
    }

    private void tickMining(long now) {
        if (tracked != null) {
            if (!tracked.isAlive()) { stop(); return; }
            if (goal != null && tracked.blockPosition().distSqr(goal) > 16) {
                stopMining();
                goal = tracked.blockPosition();
                requestRecompute(0, false);
                return;
            }
        }
        BlockPos bp = mineQueue[mineIndex];
        BlockState st = level.getBlockState(bp);
        if (st.isAir()) { advanceMine(); return; }
        if (!canBreak(level, bp, st) || mob.getEyePosition().distanceTo(Vec3.atCenterOf(bp)) > BREAK_REACH) {
            stopMining();
            requestRecompute(1, false);
            return;
        }
        if (++mineTotal > mineExpected * 3 + 60) {
            stopMining();
            if (plan != null && planIndex < plan.size()) blacklist(plan.get(planIndex).to(), now + 120);
            requestRecompute(1, false);
            return;
        }

        Vec3 c = Vec3.atCenterOf(bp);
        aimAt(bp); // <-- переписанный взгляд: полный диапазон, сглаживание, корпус к цели
        if (mob instanceof AnimatedAttacker aa) {
            int len = Math.max(2, aa.getAttackAnimationLength());
            if (mineTotal % len == len - 1) aa.setAttackingState(false);
            else if (!aa.isAttackingState()) aa.setAttackingState(true);
            aa.setAttackTicks(mineTicks);
        }
        Vec3 view = mob.getViewVector(1F);
        Vec3 to = aimPoint(bp).subtract(mob.getEyePosition()).normalize();
        if (view.dot(to) < AIM_DOT) return; // ждём, пока взгляд войдёт в конус

        mineTicks++;
        if (mineTicks % 6 == 1) mob.swing(InteractionHand.MAIN_HAND);
        int stage = Math.min(9, mineTicks * 10 / mineExpected);
        if (stage != lastStage) {
            level.destroyBlockProgress(mob.getId(), bp, stage);
            lastStage = stage;
        }
        if (mineTicks % 4 == 0) {
            SoundType snd = st.getSoundType(level, bp, mob);
            level.playSound(null, bp, snd.getHitSound(), SoundSource.BLOCKS,
                    (snd.getVolume() + 1F) / 4F, snd.getPitch() * 0.875F);
            if (level instanceof ServerLevel sl) {
                sl.sendParticles(new BlockParticleOption(ParticleTypes.BLOCK, st),
                        c.x, c.y, c.z, 4, 0.15, 0.15, 0.15, 0.02);
            }
        }
        if (mineTicks >= mineExpected) {
            breakingOwnBlock = true;
            try {
                level.destroyBlock(bp, true, mob);
            } finally {
                breakingOwnBlock = false;
            }
            if (mineQueue == null) return; // очередь могли сбросить извне
            advanceMine();
        }
    }

    static boolean canBreak(Level level, BlockPos pos, BlockState st) {
        if (st.isAir() || !st.getFluidState().isEmpty()) return false;
        if (st.getDestroySpeed(level, pos) < 0) return false;
        Block b = st.getBlock();
        if (b == Blocks.OBSIDIAN || b == Blocks.CRYING_OBSIDIAN || b == Blocks.REINFORCED_DEEPSLATE) return false;
        BlockState above = level.getBlockState(pos.above());
        if (above.getBlock() instanceof FallingBlock || above.getFluidState().is(FluidTags.LAVA)) return false;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            if (level.getBlockState(pos.relative(d)).getFluidState().is(FluidTags.LAVA)) return false;
        }
        return true;
    }

    static int expectedTicks(Mob mob, BlockState st, BlockPos pos) {
        float h = st.getDestroySpeed(mob.level(), pos);
        if (h < 0) return Integer.MAX_VALUE;
        if (h == 0) return 1;
        int div = st.requiresCorrectToolForDrops() ? 100 : 30;
        return Math.max(1, (int) Math.ceil(h * div / MINING_SPEED));
    }

    private record Move(BlockPos to, BlockPos[] breaks, boolean ascend, int cost) {
        Move withoutBreaks() { return new Move(to, null, ascend, cost); }
    }

    private record Plan(List<Move> moves, boolean reached) { }

    private static final class Planner {
        private static final byte UNLOADED = 0, OPEN = 1, SOLID = 2, WATER = 3, LAVA = 4, DANGER = 5;
        private static final int TRAVERSE = 0, ASCEND_M = 1, FALL_M = 2;
        private static final int[] DX = {1, 1, 0, -1, -1, -1, 0, 1};
        private static final int[] DZ = {0, 1, 1, 1, 0, -1, -1, -1};

        private final Level level;
        private final Mob mob;
        private final boolean allowBreak;
        private final HashMap<Long, Long> avoid;
        private final long now;
        private final int layers, maxFall;
        private final double maxRise;
        private final boolean single;
        private final int[] colX, colZ;
        private final HashMap<Long, Cell> cache = new HashMap<>(2048);
        private final BlockPos.MutableBlockPos mut = new BlockPos.MutableBlockPos();
        private BlockPos goalRef;
        private int accuracy;
        private PriorityQueue<N> open;
        private HashMap<Long, Integer> best;
        private N bestPart;

        private static final class Cell {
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
            int g, h, f, cost;
            BlockPos[] breaks;
            boolean ascend;
            N(int x, int y, int z, N p) { this.x = x; this.y = y; this.z = z; key = BlockPos.asLong(x, y, z); parent = p; }
        }

        Planner(Mob mob, Level level, boolean allowBreak, HashMap<Long, Long> avoid, long now) {
            this.mob = mob;
            this.level = level;
            this.allowBreak = allowBreak;
            this.avoid = avoid;
            this.now = now;
            float w = mob.getBbWidth();
            int mn = Mth.floor(0.5 - w / 2 + 1e-4);
            int mx = Mth.floor(0.5 + w / 2 - 1e-4);
            List<int[]> cs = new ArrayList<>();
            for (int ox = mn; ox <= mx; ox++)
                for (int oz = mn; oz <= mx; oz++)
                    cs.add(new int[]{ox, oz});
            colX = new int[cs.size()];
            colZ = new int[cs.size()];
            for (int i = 0; i < cs.size(); i++) { colX[i] = cs.get(i)[0]; colZ[i] = cs.get(i)[1]; }
            single = cs.size() == 1;
            layers = Math.max(1, Mth.ceil(mob.getBbHeight() - 1e-4));
            boolean jump = mob.getAttributeValue(Attributes.JUMP_STRENGTH) > 0;
            maxRise = Math.max(mob.maxUpStep(), jump ? 1.25 : 0);
            maxFall = Math.min(MAX_FALL, Math.max(1, mob.getMaxFallDistance()));
        }

        Plan find(BlockPos start, BlockPos goal, int acc) {
            this.accuracy = Math.max(0, acc);
            this.goalRef = goal;
            int sx = start.getX(), sy = start.getY(), sz = start.getZ();
            for (int d : new int[]{0, 1, -1, 2, -2}) {
                if (stand(sx, sy + d, sz, null) >= 0) { sy += d; break; }
            }
            if (goalTest(sx, sy, sz)) return new Plan(new ArrayList<>(), true);
            open = new PriorityQueue<>((a, b) -> Integer.compare(a.f, b.f));
            best = new HashMap<>(1024);
            N s = new N(sx, sy, sz, null);
            s.g = 0; s.h = h(sx, sy, sz); s.f = s.h;
            bestPart = s;
            int startH = s.h;
            open.add(s);
            best.put(s.key, 0);
            int exp = 0;
            long slice = System.nanoTime();
            while (!open.isEmpty() && exp < MAX_NODES) {
                N u = open.poll();
                Integer bg = best.get(u.key);
                if (bg != null && u.g > bg) continue;
                if (goalTest(u.x, u.y, u.z)) return finish(u, true);
                exp++;
                if ((exp & 31) == 0) {
                    long t = System.nanoTime();
                    boolean ok = bUse(level, 32, t - slice);
                    slice = t;
                    if (!ok) break;
                }
                expand(u);
            }
            if (bestPart != s && bestPart.h < startH) return finish(bestPart, false);
            return null;
        }

        private Plan finish(N u, boolean reached) {
            List<Move> out = new ArrayList<>();
            N c = u;
            while (c != null && c.parent != null && out.size() < PATH_CAP) {
                out.add(new Move(BlockPos.of(c.key), c.breaks, c.ascend, c.cost));
                c = c.parent;
            }
            Collections.reverse(out);
            if (reached && !out.isEmpty()) {
                reached = withinAccuracy(out.get(out.size() - 1).to(), goalRef, accuracy);
            }
            return new Plan(out, reached);
        }

        private void expand(N u) {
            for (int d = 0; d < 8; d++) {
                boolean diag = (d & 1) == 1;
                if (diag && !single) continue;
                int nx = u.x + DX[d], nz = u.z + DZ[d];
                int base = diag ? DIAG : WALK;
                attempt(u, nx, u.y, nz, base, diag, TRAVERSE);
                attempt(u, nx, u.y + 1, nz, base + ASCEND, diag, ASCEND_M);
                for (int k = 1; k <= maxFall; k++) {
                    int ny = u.y - k;
                    Cell sup = cell(nx, ny - 1, nz);
                    if (standable(sup)) { attempt(u, nx, ny, nz, base + FALL_PER * k, diag, FALL_M); break; }
                    if (sup.kind != OPEN && sup.kind != WATER) break;
                }
            }
            if (allowBreak) {
                Cell below = cell(u.x, u.y - 1, u.z);
                if (below.kind == SOLID && breakable(below, u.x, u.y - 1, u.z)) {
                    Cell below2 = cell(u.x, u.y - 2, u.z);
                    if (standable(below2)) {
                        relax(u, u.x, u.y - 1, u.z, WALK + below.ticks * BREAK_FACTOR + BREAK_PENALTY,
                                new BlockPos[]{new BlockPos(u.x, u.y - 1, u.z)}, false);
                    }
                }
            }
        }

        private void attempt(N u, int nx, int ny, int nz, int base, boolean diag, int mode) {
            if (ny < level.getMinBuildHeight() + 1 || ny + layers >= level.getMaxBuildHeight()) return;
            double cur = supportTop(u.x, u.y, u.z);
            if (cur < 0) cur = u.y;
            double nt = supportTop(nx, ny, nz);
            if (nt < 0) return;
            if (mode != FALL_M && nt - cur > maxRise + 0.05) return;

            List<BlockPos> br = allowBreak ? new ArrayList<>(4) : null;
            int water = 0;
            if (mode == TRAVERSE) {
                water = body(nx, ny, nz, br);
                if (water < 0) return;
            } else if (mode == ASCEND_M) {
                for (int i = 0; i < colX.length; i++) {
                    Cell c = cell(u.x + colX[i], u.y + layers, u.z + colZ[i]);
                    if (c.kind == OPEN || c.kind == WATER) continue;
                    if (c.kind == LAVA || c.kind == UNLOADED) return;
                    if (br != null && breakable(c, u.x + colX[i], u.y + layers, u.z + colZ[i])) {
                        add(br, u.x + colX[i], u.y + layers, u.z + colZ[i]);
                    } else return;
                }
                water = body(nx, ny, nz, br);
                if (water < 0) return;
            } else {
                for (int cy = ny; cy <= u.y + layers - 1; cy++) {
                    Cell c = cell(nx, cy, nz);
                    if (c.kind == OPEN) continue;
                    if (c.kind == WATER) { water++; continue; }
                    if (c.kind == LAVA || c.kind == UNLOADED) return;
                    if (br != null && breakable(c, nx, cy, nz)) add(br, nx, cy, nz);
                    else return;
                }
            }
            if (diag) {
                if (br != null && !br.isEmpty()) return;
                int lo = Math.min(u.y, ny), hi = Math.max(u.y, ny) + layers - 1;
                if (!corridor(nx, lo, u.z, hi) || !corridor(u.x, lo, nz, hi)) return;
            }
            int cost = base + water * WATERC;
            if (br != null) {
                for (BlockPos p : br) cost += cell(p.getX(), p.getY(), p.getZ()).ticks * BREAK_FACTOR + BREAK_PENALTY;
            }
            relax(u, nx, ny, nz, cost, br == null || br.isEmpty() ? null : br.toArray(new BlockPos[0]),
                    mode == ASCEND_M && ny > u.y);
        }

        private void relax(N u, int x, int y, int z, int cost, BlockPos[] br, boolean asc) {
            long key = BlockPos.asLong(x, y, z);
            Long until = avoid.get(key);
            if (until != null && until > now) return;
            int g = u.g + cost;
            Integer old = best.get(key);
            if (old != null && g >= old) return;
            best.put(key, g);
            N n = new N(x, y, z, u);
            n.g = g; n.h = h(x, y, z); n.f = g + n.h; n.cost = cost;
            n.breaks = br;
            n.ascend = asc;
            open.add(n);
            if (n.h < bestPart.h || (n.h == bestPart.h && n.g > bestPart.g)) bestPart = n;
        }

        private boolean goalTest(int x, int y, int z) {
            return Math.abs(x - goalRef.getX()) <= accuracy
                    && Math.abs(z - goalRef.getZ()) <= accuracy
                    && Math.abs(y - goalRef.getY()) <= 1;
        }

        private int h(int x, int y, int z) {
            int dx = Math.abs(x - goalRef.getX()), dz = Math.abs(z - goalRef.getZ());
            int dy = y - goalRef.getY();
            return Math.max(dx, dz) * WALK + Math.min(dx, dz) * (DIAG - WALK)
                    + (dy > 0 ? dy * (WALK + ASCEND) : -dy * FALL_PER);
        }

        private Cell cell(int x, int y, int z) {
            mut.set(x, y, z);
            long key = mut.asLong();
            Cell c = cache.get(key);
            if (c != null) return c;
            c = new Cell();
            if (y < level.getMinBuildHeight() || y >= level.getMaxBuildHeight() || !level.isLoaded(mut)) {
                c.kind = UNLOADED;
            } else {
                BlockState s = level.getBlockState(mut);
                c.state = s;
                if (s.isAir()) c.kind = OPEN;
                else if (s.getFluidState().is(FluidTags.LAVA)) c.kind = LAVA;
                else if (danger(s)) c.kind = DANGER;
                else {
                    VoxelShape sh = s.getCollisionShape(level, mut);
                    double my = sh.isEmpty() ? 0 : sh.max(Direction.Axis.Y);
                    if (my > 0.125) { c.kind = SOLID; c.top = my; }
                    else if (s.getFluidState().is(FluidTags.WATER)) c.kind = WATER;
                    else c.kind = OPEN;
                }
            }
            cache.put(key, c);
            return c;
        }

        private static boolean danger(BlockState s) {
            Block b = s.getBlock();
            return b == Blocks.FIRE || b == Blocks.SOUL_FIRE || b == Blocks.CACTUS
                    || b == Blocks.SWEET_BERRY_BUSH || b == Blocks.MAGMA_BLOCK
                    || b == Blocks.WITHER_ROSE || b == Blocks.POWDER_SNOW
                    || b == Blocks.POINTED_DRIPSTONE
                    || ((b == Blocks.CAMPFIRE || b == Blocks.SOUL_CAMPFIRE) && s.getValue(CampfireBlock.LIT));
        }

        private boolean standable(Cell c) { return c.kind == SOLID && c.top >= 0.45 && c.top <= 1.05; }

        private double supportTop(int x, int y, int z) {
            double best = -1;
            for (int i = 0; i < colX.length; i++) {
                Cell c = cell(x + colX[i], y - 1, z + colZ[i]);
                if (!standable(c)) return -1;
                double t = (y - 1) + c.top;
                if (best < 0 || t < best) best = t;
            }
            return best;
        }

        private boolean breakable(Cell c, int x, int y, int z) {
            if (!allowBreak || c.state == null || c.kind == LAVA || c.kind == WATER || c.kind == UNLOADED) return false;
            if (!c.checked) {
                c.checked = true;
                BlockPos p = new BlockPos(x, y, z);
                c.breakable = canBreak(level, p, c.state);
                c.ticks = c.breakable ? expectedTicks(mob, c.state, p) : 0;
            }
            return c.breakable;
        }

        private int body(int x, int y, int z, List<BlockPos> br) {
            int water = 0;
            for (int i = 0; i < colX.length; i++) {
                int cx = x + colX[i], cz = z + colZ[i];
                if (!standable(cell(cx, y - 1, cz))) return -1;
                for (int ly = 0; ly < layers; ly++) {
                    Cell c = cell(cx, y + ly, cz);
                    if (c.kind == OPEN) continue;
                    if (c.kind == WATER) { water++; continue; }
                    if (c.kind == LAVA || c.kind == UNLOADED) return -1;
                    if (br != null && breakable(c, cx, y + ly, cz)) { add(br, cx, y + ly, cz); continue; }
                    return -1;
                }
            }
            return water;
        }

        private int stand(int x, int y, int z, List<BlockPos> br) { return body(x, y, z, br); }

        private boolean corridor(int x, int a, int z, int b) {
            for (int y = a; y <= b; y++) {
                Cell c = cell(x, y, z);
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