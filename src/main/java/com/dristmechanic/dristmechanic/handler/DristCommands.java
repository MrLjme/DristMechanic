package com.dristmechanic.dristmechanic.handler;

import com.dristmechanic.dristmechanic.Config;
import com.dristmechanic.dristmechanic.Dristmechanic;
import com.dristmechanic.dristmechanic.entity.BotNavigation;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@EventBusSubscriber(modid = Dristmechanic.MODID)
public class DristCommands {

    private static final int MARKER_LIFE_TICKS = 200;
    private static final Map<ResourceKey<Level>, List<MarkerEntry>> activeMarkers = new ConcurrentHashMap<>();

    private record MarkerEntry(UUID uuid, long removeAtTick) {}

    @SubscribeEvent
    public static void registerCommands(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        dispatcher.register(Commands.literal("drist")
                .then(Commands.literal("farm")
                        .executes(DristCommands::farmInfo)
                        .then(Commands.literal("start")
                                .requires(s -> s.hasPermission(2))
                                .executes(DristCommands::farmStart))
                        .then(Commands.literal("cancel")
                                .requires(s -> s.hasPermission(2))
                                .executes(DristCommands::farmCancel)))
                .then(Commands.literal("debug")
                        .requires(s -> s.hasPermission(2))
                        .then(Commands.literal("nav").executes(DristCommands::toggleNavDebug))));
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        for (ServerLevel level : event.getServer().getAllLevels()) {
            List<MarkerEntry> markers = activeMarkers.get(level.dimension());
            if (markers == null) continue;
            long now = level.getGameTime();
            Iterator<MarkerEntry> it = markers.iterator();
            while (it.hasNext()) {
                MarkerEntry entry = it.next();
                if (now >= entry.removeAtTick()) {
                    Entity entity = level.getEntity(entry.uuid());
                    if (entity != null) entity.discard();
                    it.remove();
                }
            }
            if (markers.isEmpty()) activeMarkers.remove(level.dimension());
        }
    }

    private static FarmManager.FarmData requireFarm(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendFailure(Component.translatable("command.dristmechanic.player_only").withStyle(ChatFormatting.RED));
            return null;
        }
        FarmManager.FarmData farm = findNearestFarm(player.serverLevel(), player.blockPosition());
        if (farm == null) {
            source.sendFailure(Component.translatable("command.dristmechanic.farm_not_found").withStyle(ChatFormatting.RED));
        }
        return farm;
    }

    private static int farmInfo(CommandContext<CommandSourceStack> ctx) {
        FarmManager.FarmData farm = requireFarm(ctx);
        if (farm == null) return 0;
        CommandSourceStack source = ctx.getSource();
        ServerPlayer player = source.getPlayer();
        ServerLevel level = player.serverLevel();

        clearMarkers(level);
        spawnChunkMarkers(level, farm, player.blockPosition().getY() + 2);

        ChunkPos main = farm.getMainChunk();
        Vec3 center = farm.getFarmCenter() != null ? farm.getFarmCenter()
                : new Vec3(main.getMiddleBlockX(), player.getY(), main.getMiddleBlockZ());
        double distance = Math.sqrt(center.distanceToSqr(player.getX(), player.getY(), player.getZ()));
        long countdown = farm.getRaidCountdown(level);

        source.sendSuccess(() -> Component.translatable("command.dristmechanic.farm.header")
                .withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD), false);
        source.sendSuccess(() -> Component.translatable("command.dristmechanic.farm.center",
                String.format("%.1f %.1f %.1f", center.x, center.y, center.z)).withStyle(ChatFormatting.YELLOW), false);
        source.sendSuccess(() -> Component.translatable("command.dristmechanic.farm.chunk", main.x, main.z)
                .withStyle(ChatFormatting.YELLOW), false);
        source.sendSuccess(() -> Component.translatable("command.dristmechanic.farm.crops",
                farm.getRawCropCount(), farm.getSpentCropCount()).withStyle(ChatFormatting.YELLOW), false);
        source.sendSuccess(() -> Component.translatable("command.dristmechanic.farm.value",
                farm.getAccumulatedValue(), Config.MAX_CROP_VALUE.get()).withStyle(ChatFormatting.GOLD), false);

        Component raidLine;
        if (farm.isRaidActive()) {
            raidLine = Component.translatable("command.dristmechanic.farm.raid_active").withStyle(ChatFormatting.RED, ChatFormatting.BOLD);
        } else if (countdown > 0) {
            long s = countdown / 20;
            raidLine = Component.translatable("command.dristmechanic.farm.raid_in",
                    String.format("%02d:%02d", s / 60, s % 60)).withStyle(ChatFormatting.YELLOW, ChatFormatting.BOLD);
        } else if (farm.getAccumulatedValue() > 0) {
            raidLine = Component.translatable("command.dristmechanic.farm.raid_soon").withStyle(ChatFormatting.YELLOW);
        } else {
            raidLine = Component.translatable("command.dristmechanic.farm.raid_none").withStyle(ChatFormatting.GRAY);
        }
        source.sendSuccess(() -> raidLine, false);
        source.sendSuccess(() -> Component.translatable("command.dristmechanic.farm.distance",
                String.format("%.1f", distance)).withStyle(ChatFormatting.AQUA), false);
        source.sendSuccess(() -> Component.translatable("command.dristmechanic.farm.markers")
                .withStyle(ChatFormatting.GREEN), false);
        return 1;
    }

    private static int farmStart(CommandContext<CommandSourceStack> ctx) {
        FarmManager.FarmData farm = requireFarm(ctx);
        if (farm == null) return 0;
        ServerLevel level = ctx.getSource().getPlayer().serverLevel();
        if (farm.startRaidNow(level)) {
            ctx.getSource().sendSuccess(() -> Component.translatable("command.dristmechanic.farm.started")
                    .withStyle(ChatFormatting.GREEN), true);
            return 1;
        }
        ctx.getSource().sendFailure(Component.translatable("command.dristmechanic.farm.start_no_value"));
        return 0;
    }

    private static int farmCancel(CommandContext<CommandSourceStack> ctx) {
        FarmManager.FarmData farm = requireFarm(ctx);
        if (farm == null) return 0;
        farm.cancelRaid(ctx.getSource().getPlayer().serverLevel());
        ctx.getSource().sendSuccess(() -> Component.translatable("command.dristmechanic.farm.cancelled")
                .withStyle(ChatFormatting.GREEN), true);
        return 1;
    }

    private static int toggleNavDebug(CommandContext<CommandSourceStack> ctx) {
        BotNavigation.DEBUG = !BotNavigation.DEBUG;
        Component msg = Component.translatable(BotNavigation.DEBUG
                ? "command.dristmechanic.debug.nav_on" : "command.dristmechanic.debug.nav_off");
        ctx.getSource().sendSuccess(() -> msg, true);
        return 1;
    }

    private static void clearMarkers(ServerLevel level) {
        List<MarkerEntry> old = activeMarkers.remove(level.dimension());
        if (old == null) return;
        for (MarkerEntry entry : old) {
            Entity entity = level.getEntity(entry.uuid());
            if (entity != null) entity.discard();
        }
    }

    private static void spawnChunkMarkers(ServerLevel level, FarmManager.FarmData farm, int markerY) {
        List<MarkerEntry> markers = new ArrayList<>();
        long removeAt = level.getGameTime() + MARKER_LIFE_TICKS;
        // Исправлено: маркеры по ВСЕМ чанкам фермы (раньше — только главный).
        for (ChunkPos chunk : farm.getChunks()) {
            int baseX = chunk.x << 4;
            int baseZ = chunk.z << 4;
            int[][] corners = {{0, 0}, {15, 0}, {0, 15}, {15, 15}};
            for (int[] corner : corners) {
                ArmorStand marker = EntityType.ARMOR_STAND.create(level);
                if (marker == null) continue;
                marker.setPos(baseX + corner[0] + 0.5, markerY, baseZ + corner[1] + 0.5);
                marker.setInvisible(true);
                marker.setNoGravity(true);
                marker.setInvulnerable(true);
                marker.setNoBasePlate(true);
                marker.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.GLOWSTONE));
                level.addFreshEntity(marker);
                markers.add(new MarkerEntry(marker.getUUID(), removeAt));
            }
        }
        if (!markers.isEmpty()) activeMarkers.put(level.dimension(), markers);
    }

    private static FarmManager.FarmData findNearestFarm(ServerLevel level, BlockPos pos) {
        FarmManager.FarmData nearest = null;
        double best = Double.MAX_VALUE;
        for (FarmManager.FarmData farm : FarmManager.getAllFarms(level)) {
            Vec3 center = farm.getFarmCenter();
            if (center == null) {
                ChunkPos chunk = farm.getMainChunk();
                center = new Vec3(chunk.getMiddleBlockX(), pos.getY(), chunk.getMiddleBlockZ());
            }
            double dist = center.distanceToSqr(pos.getX(), pos.getY(), pos.getZ());
            if (dist < best) { best = dist; nearest = farm; }
        }
        return nearest;
    }
}