package com.dristmechanic.dristmechanic.entity;

import com.dristmechanic.dristmechanic.Dristmechanic;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.FloatGoal;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.RandomLookAroundGoal;
import net.minecraft.world.entity.ai.goal.WaterAvoidingRandomStrollGoal;
import net.minecraft.world.entity.ai.goal.target.HurtByTargetGoal;
import net.minecraft.world.entity.ai.goal.target.NearestAttackableTargetGoal;
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.entity.animal.IronGolem;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.phys.Vec3;

import java.util.EnumSet;

/**
 * Общая база всех ботов: рейд-цель (NBT), состояние атаки/копания для AnimatedAttacker,
 * единые правила спавна, общий пул целей и партиклы scrap/flash.
 * Связь с фермой хранится в persistentData самого моба — переживает рестарт сервера.
 */
public abstract class AbstractBotEntity extends Monster implements AnimatedAttacker {

    public static final String TAG_FARM_CHUNK = "DristFarmChunk";
    public static final String TAG_RAID_VALUE = "DristRaidValue";

    private final double idleSpeed;
    private final double aggroSpeed;

    private BlockPos raidTarget;
    private int stuckTicks;
    private Vec3 lastPos;
    private int attackTicks;
    private BlockPos breakingBlock;
    private boolean attacking;

    protected AbstractBotEntity(EntityType<? extends Monster> type, Level level, double idleSpeed, double aggroSpeed) {
        super(type, level);
        this.idleSpeed = idleSpeed;
        this.aggroSpeed = aggroSpeed;
    }

    // ---- скорость: меняем базу только при смене состояния, а не каждый тик ----
    @Override
    public void setAggressive(boolean aggressive) {
        super.setAggressive(aggressive);
        var attr = this.getAttribute(Attributes.MOVEMENT_SPEED);
        if (attr != null) attr.setBaseValue(aggressive ? aggroSpeed : idleSpeed);
    }

    // ---- единые правила спавна (используются и в ModSpawns) ----
    public static boolean checkBotSpawnRules(LevelAccessor level, MobSpawnType type, BlockPos pos) {
        BlockPos below = pos.below();
        if (!level.getBlockState(below).isFaceSturdy(level, below, Direction.UP)) return false;
        if (!level.getBlockState(pos).isAir() || !level.getBlockState(pos.above()).isAir()) return false;
        if (type == MobSpawnType.NATURAL) {
            if (!(level instanceof ServerLevel sl) || !sl.canSeeSky(pos)) return false;
            if (level.getMaxLocalRawBrightness(pos) < 9) return false;
        }
        return true;
    }

    @Override
    public boolean checkSpawnRules(LevelAccessor level, MobSpawnType type) {
        return checkBotSpawnRules(level, type, this.blockPosition());
    }

    // ---- цели ----
    @Override
    protected void registerGoals() {
        this.goalSelector.addGoal(0, new FloatGoal(this));
        addCombatGoals();
        this.goalSelector.addGoal(5, new WaterAvoidingRandomStrollGoal(this, 0.7));
        this.goalSelector.addGoal(6, new RandomLookAroundGoal(this));
        this.targetSelector.addGoal(0, new HurtByTargetGoal(this));
        this.targetSelector.addGoal(1, raidAwareTarget(Player.class));
        this.targetSelector.addGoal(2, raidAwareTarget(Villager.class));
        this.targetSelector.addGoal(2, raidAwareTarget(Cow.class));
        this.targetSelector.addGoal(2, raidAwareTarget(IronGolem.class));
    }

    protected abstract void addCombatGoals();

    /** Пока бот идёт к ферме, он не отвлекается на цели дальше 16 блоков. */
    protected <T extends LivingEntity> NearestAttackableTargetGoal<T> raidAwareTarget(Class<T> clazz) {
        return new NearestAttackableTargetGoal<>(this, clazz, false) {
            @Override
            public boolean canContinueToUse() {
                LivingEntity target = this.mob.getTarget();
                if (target != null && AbstractBotEntity.this.raidTarget != null
                        && AbstractBotEntity.this.distanceToSqr(target) > 16.0 * 16.0) {
                    return false;
                }
                return super.canContinueToUse();
            }
        };
    }

    // ---- рейд-цель ----
    public BlockPos getRaidTarget() { return raidTarget; }
    public void setRaidTarget(BlockPos raidTarget) { this.raidTarget = raidTarget; }

    @Override
    public void addAdditionalSaveData(CompoundTag tag) {
        super.addAdditionalSaveData(tag);
        if (raidTarget != null) {
            tag.putInt("RaidTargetX", raidTarget.getX());
            tag.putInt("RaidTargetY", raidTarget.getY());
            tag.putInt("RaidTargetZ", raidTarget.getZ());
        }
    }

    @Override
    public void readAdditionalSaveData(CompoundTag tag) {
        super.readAdditionalSaveData(tag);
        if (tag.contains("RaidTargetX")) {
            raidTarget = new BlockPos(tag.getInt("RaidTargetX"), tag.getInt("RaidTargetY"), tag.getInt("RaidTargetZ"));
        }
    }

    // ---- AnimatedAttacker (Totebot переопределяет атаку на синхронизируемую) ----
    @Override public int getStuckTicks() { return stuckTicks; }
    @Override public void setStuckTicks(int ticks) { this.stuckTicks = ticks; }
    @Override public Vec3 getLastPos() { return lastPos; }
    @Override public void setLastPos(Vec3 pos) { this.lastPos = pos; }
    @Override public int getAttackTicks() { return attackTicks; }
    @Override public void setAttackTicks(int ticks) { this.attackTicks = ticks; }
    @Override public BlockPos getBreakingBlock() { return breakingBlock; }
    @Override public void setBreakingBlock(BlockPos pos) { this.breakingBlock = pos; }
    @Override public void setAttackingState(boolean value) { this.attacking = value; }
    @Override public boolean isAttackingState() { return attacking; }
    @Override public int getAttackAnimationLength() { return 14; }
    @Override public int getAttackImpactFrame() { return 13; }

    // ---- эффекты и смерть ----
    protected void scrapBurst(int count, double sx, double sy, double sz, double speed) {
        ((ServerLevel) this.level()).sendParticles(Dristmechanic.SCRAP.get(),
                getX(), getY(0.3), getZ(), count, sx, sy, sz, speed);
    }

    @Override
    public boolean hurt(DamageSource source, float amount) {
        // Боты невосприимчивы к химическому облаку (пестициду): прямой источник урона — само облако.
        if (source.getDirectEntity() instanceof ChemicalCloudEntity) return false;
        boolean hurt = super.hurt(source, amount);
        if (hurt && !this.level().isClientSide) scrapBurst(5, 0.1, 0.5, 0.1, 0.15);
        return hurt;
    }

    @Override
    public void die(DamageSource source) {
        super.die(source);
        if (!this.level().isClientSide) {
            ((ServerLevel) this.level()).sendParticles(Dristmechanic.FLASH.get(),
                    getX(), getY(0.5), getZ(), 25, 0, 0, 0, 0.075);
            scrapBurst(5, 0, 0, 0, 0.15);
        }
    }

    @Override
    protected void tickDeath() {
        if (++this.deathTime >= 3) this.discard();
    }

    /** Единая цель «дойти до центра фермы». Репас не чаще раза в 20 тиков (фикс A*-спама). */
    public static class MoveToRaidCenterGoal extends Goal {
        protected final AbstractBotEntity mob;
        protected final double speed;
        private int repathCooldown;

        public MoveToRaidCenterGoal(AbstractBotEntity mob, double speed) {
            this.mob = mob;
            this.speed = speed;
            this.setFlags(EnumSet.of(Goal.Flag.MOVE));
        }

        private boolean far() {
            BlockPos t = mob.getRaidTarget();
            return t != null && mob.distanceToSqr(t.getX() + 0.5, t.getY(), t.getZ() + 0.5) > 4.0;
        }

        @Override public boolean canUse() { return far(); }

        @Override
        public boolean canContinueToUse() {
            if (mob.getRaidTarget() == null) return false;
            if (!far()) {
                mob.setRaidTarget(null);
                return false;
            }
            return true;
        }

        @Override
        public void start() {
            repathCooldown = 20;
            move();
            mob.setAggressive(true);
            mob.resetStuckDetection();
        }

        private void move() {
            BlockPos t = mob.getRaidTarget();
            if (t != null) mob.getNavigation().moveTo(t.getX() + 0.5, t.getY(), t.getZ() + 0.5, speed);
        }

        @Override
        public void stop() {
            mob.setAggressive(false);
            mob.resetStuckDetection();
            if (mob.getBreakingBlock() != null) {
                mob.setBreakingBlock(null);
                mob.setAttackingState(false);
            }
            mob.getNavigation().stop();
        }

        @Override
        public void tick() {
            if (--repathCooldown <= 0 && mob.getNavigation().isDone()) {
                repathCooldown = 20;
                move();
            }
        }
    }
}