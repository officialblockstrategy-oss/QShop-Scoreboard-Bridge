package com.qshop.scoreboard;

import com.qshop.api.CurrencyChangedEvent;
import com.qshop.api.CurrencyService;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stat;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps vanilla scoreboard objectives in sync with each player's QShop
 * default currency balance and selected vanilla statistics.
 */
public final class QShopScoreboardBridge implements ModInitializer {

    public static final String MOD_ID = "qshop_scoreboard_bridge";
    public static final String DEFAULT_CURRENCY_ID = "coins";
    public static final String OBJECTIVE_NAME = "qshop_balance";
    public static final String OBJECTIVE_DISPLAY_NAME = "Balance";
    public static final String DISTANCE_OBJECTIVE_NAME = "dist_blocks";
    public static final String DISTANCE_OBJECTIVE_DISPLAY_NAME = "Distance Traveled";
    public static final String BLOCKS_BROKEN_OBJECTIVE_NAME = "blocks_broken";
    public static final String BLOCKS_BROKEN_OBJECTIVE_DISPLAY_NAME = "Blocks Broken";
    public static final String BLOCKS_PLACED_OBJECTIVE_NAME = "blocks_placed";
    public static final String BLOCKS_PLACED_OBJECTIVE_DISPLAY_NAME = "Blocks Placed";
    private static final int FALLBACK_INTERVAL_TICKS = 20;

    private static final List<Identifier> MOVEMENT_STATS = List.of(
            Stats.WALK_ONE_CM,
            Stats.SPRINT_ONE_CM,
            Stats.CROUCH_ONE_CM,
            Stats.SWIM_ONE_CM,
            Stats.WALK_ON_WATER_ONE_CM,
            Stats.WALK_UNDER_WATER_ONE_CM,
            Stats.CLIMB_ONE_CM,
            Stats.FALL_ONE_CM,
            Stats.FLY_ONE_CM,
            Stats.AVIATE_ONE_CM,
            Stats.BOAT_ONE_CM,
            Stats.MINECART_ONE_CM,
            Stats.HORSE_ONE_CM,
            Stats.PIG_ONE_CM,
            Stats.STRIDER_ONE_CM,
            Stats.HAPPY_GHAST_ONE_CM,
            Stats.NAUTILUS_ONE_CM);

    private final Map<UUID, Integer> lastScores = new ConcurrentHashMap<>();
    private int ticksSinceFallback;

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(server ->
                ensureStatObjectives(server.getScoreboard()));

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            Scoreboard scoreboard = server.getScoreboard();
            ensureStatObjectives(scoreboard);
            initializeStatScores(scoreboard, handler.player);
            syncPlayer(handler.player);
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
                lastScores.remove(handler.player.getUUID()));

        // QShop fires this Fabric event after every committed balance change
        // made through CurrencyService (trades, commands, API, addon payouts).
        CurrencyChangedEvent.EVENT.register(change -> {
            ServerPlayer player = change.getPlayer();
            if (player != null) {
                syncPlayer(player);
            }
        });

        // Count each broken block once, after Fabric confirms the break succeeded.
        PlayerBlockBreakEvents.AFTER.register(this::onBlockBroken);

        // Refresh the balance fallback and the stats that are read from vanilla
        // statistics once per second.
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ticksSinceFallback < FALLBACK_INTERVAL_TICKS) {
                return;
            }
            ticksSinceFallback = 0;
            Scoreboard scoreboard = ensureStatObjectives(server.getScoreboard());
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                syncPlayer(player);
                syncPlacedBlocks(scoreboard, player);
                syncDistance(scoreboard, player);
            }
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            lastScores.clear();
            ticksSinceFallback = 0;
        });
    }

    private static Scoreboard ensureStatObjectives(Scoreboard scoreboard) {
        ensureObjective(scoreboard, BLOCKS_BROKEN_OBJECTIVE_NAME, BLOCKS_BROKEN_OBJECTIVE_DISPLAY_NAME);
        ensureObjective(scoreboard, BLOCKS_PLACED_OBJECTIVE_NAME, BLOCKS_PLACED_OBJECTIVE_DISPLAY_NAME);
        ensureObjective(scoreboard, DISTANCE_OBJECTIVE_NAME, DISTANCE_OBJECTIVE_DISPLAY_NAME);
        return scoreboard;
    }

    private static Objective ensureObjective(Scoreboard scoreboard, String name, String displayName) {
        Objective objective = scoreboard.getObjective(name);
        if (objective == null) {
            objective = scoreboard.addObjective(
                    name,
                    ObjectiveCriteria.DUMMY,
                    Component.literal(displayName),
                    ObjectiveCriteria.RenderType.INTEGER,
                    false,
                    null);
        }
        return objective;
    }

    private static void initializeStatScores(Scoreboard scoreboard, ServerPlayer player) {
        setIfMissing(scoreboard, player, BLOCKS_BROKEN_OBJECTIVE_NAME,
                sumMinedBlocks(player));
        setIfMissing(scoreboard, player, BLOCKS_PLACED_OBJECTIVE_NAME,
                sumPlacedBlocks(player));
        setIfMissing(scoreboard, player, DISTANCE_OBJECTIVE_NAME,
                sumDistanceBlocks(player));
    }

    private static void setIfMissing(Scoreboard scoreboard, ServerPlayer player,
                                     String objectiveName, int value) {
        Objective objective = scoreboard.getObjective(objectiveName);
        if (objective == null) {
            return;
        }
        if (scoreboard.getPlayerScoreInfo(player, objective) == null) {
            scoreboard.getOrCreatePlayerScore(player, objective).set(value);
        }
    }

    private void onBlockBroken(Level level, Player player, BlockPos pos,
                               BlockState state, BlockEntity blockEntity) {
        if (level.isClientSide() || !(player instanceof ServerPlayer serverPlayer)) {
            return;
        }
        MinecraftServer server = serverPlayer.level().getServer();
        if (server == null) {
            return;
        }
        Scoreboard scoreboard = server.getScoreboard();
        Objective objective = ensureObjective(scoreboard, BLOCKS_BROKEN_OBJECTIVE_NAME,
                BLOCKS_BROKEN_OBJECTIVE_DISPLAY_NAME);
        ReadOnlyScoreInfo info = scoreboard.getPlayerScoreInfo(serverPlayer, objective);
        int current = info == null ? sumMinedBlocks(serverPlayer) : info.value();
        ScoreAccess score = scoreboard.getOrCreatePlayerScore(serverPlayer, objective);
        score.set(incrementScore(current));
    }

    private void syncPlacedBlocks(Scoreboard scoreboard, ServerPlayer player) {
        updateScore(scoreboard, player, BLOCKS_PLACED_OBJECTIVE_NAME,
                sumPlacedBlocks(player));
    }

    private void syncDistance(Scoreboard scoreboard, ServerPlayer player) {
        updateScore(scoreboard, player, DISTANCE_OBJECTIVE_NAME,
                sumDistanceBlocks(player));
    }

    private static void updateScore(Scoreboard scoreboard, ServerPlayer player,
                                    String objectiveName, int value) {
        Objective objective = scoreboard.getObjective(objectiveName);
        if (objective == null) {
            return;
        }
        ReadOnlyScoreInfo info = scoreboard.getPlayerScoreInfo(player, objective);
        if (info == null || info.value() != value) {
            scoreboard.getOrCreatePlayerScore(player, objective).set(value);
        }
    }

    private static int sumMinedBlocks(ServerPlayer player) {
        long total = 0L;
        for (Stat<Block> stat : Stats.BLOCK_MINED) {
            total += player.getStats().getValue(stat);
            if (total >= Integer.MAX_VALUE) {
                return Integer.MAX_VALUE;
            }
        }
        return (int) total;
    }

    private static int sumPlacedBlocks(ServerPlayer player) {
        long total = 0L;
        for (Stat<Item> stat : Stats.ITEM_USED) {
            if (stat.getValue() instanceof BlockItem) {
                total += player.getStats().getValue(stat);
                if (total >= Integer.MAX_VALUE) {
                    return Integer.MAX_VALUE;
                }
            }
        }
        return (int) total;
    }

    private static int sumDistanceBlocks(ServerPlayer player) {
        long totalCentimeters = 0L;
        for (Identifier id : MOVEMENT_STATS) {
            totalCentimeters += player.getStats().getValue(Stats.CUSTOM.get(id));
        }
        long blocks = totalCentimeters / 100L;
        return blocks > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) blocks;
    }

    private static int incrementScore(int current) {
        return current >= Integer.MAX_VALUE ? Integer.MAX_VALUE : current + 1;
    }

    private void syncPlayer(ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) {
            return;
        }
        double balance = CurrencyService.INSTANCE.getBalance(player, DEFAULT_CURRENCY_ID);
        int scoreValue = toScore(balance);

        Scoreboard scoreboard = server.getScoreboard();
        Objective objective = scoreboard.getObjective(OBJECTIVE_NAME);
        boolean objectiveCreated = false;
        if (objective == null) {
            objective = scoreboard.addObjective(
                    OBJECTIVE_NAME,
                    ObjectiveCriteria.DUMMY,
                    Component.literal(OBJECTIVE_DISPLAY_NAME),
                    ObjectiveCriteria.RenderType.INTEGER,
                    false,
                    null);
            objectiveCreated = true;
            if (scoreboard.getDisplayObjective(DisplaySlot.SIDEBAR) == null) {
                scoreboard.setDisplayObjective(DisplaySlot.SIDEBAR, objective);
            }
        }

        UUID uuid = player.getUUID();
        Integer previous = lastScores.get(uuid);
        if (!objectiveCreated && previous != null && previous == scoreValue) {
            return;
        }

        ScoreAccess score = scoreboard.getOrCreatePlayerScore(player, objective);
        if (previous == null || previous != scoreValue || score.get() != scoreValue) {
            score.set(scoreValue);
        }
        lastScores.put(uuid, scoreValue);
    }

    /** Rounds the balance and clamps it to the vanilla scoreboard int range. */
    static int toScore(double balance) {
        if (!Double.isFinite(balance) || balance <= 0D) {
            return 0;
        }
        long rounded = Math.round(balance);
        return rounded > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) rounded;
    }
}
