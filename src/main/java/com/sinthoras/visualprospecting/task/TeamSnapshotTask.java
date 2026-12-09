package com.sinthoras.visualprospecting.task;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;

import com.gtnewhorizon.gtnhlib.teams.Team;
import com.gtnewhorizon.gtnhlib.teams.TeamManager;
import com.sinthoras.visualprospecting.Config;
import com.sinthoras.visualprospecting.VP;
import com.sinthoras.visualprospecting.database.OreVeinPosition;
import com.sinthoras.visualprospecting.database.ServerCache;
import com.sinthoras.visualprospecting.database.UndergroundFluidPosition;
import com.sinthoras.visualprospecting.database.veintypes.VeinType;
import com.sinthoras.visualprospecting.network.TeamSnapshotMessage;
import com.sinthoras.visualprospecting.teams.TeamProspectionData;

/**
 * Sends the team's whole prospection record to {@code player} once, right after login.
 * <p>
 * The snapshot is only built when team sharing is enabled and the player is in a GTNHLib team; otherwise the task
 * finishes silently without sending anything. Packets are rate limited by {@link Config#uploadPacketsPerSecond} and
 * share the payload of a single packet via {@link TeamSnapshotMessage}.
 */
public class TeamSnapshotTask implements ITask {

    private final EntityPlayerMP player;

    private List<OreVeinPosition> pendingVeins;
    private List<UndergroundFluidPosition> pendingFluids;
    private int skippedVeins = 0;
    private int skippedFluids = 0;
    private int sentVeins = 0;
    private int sentFluids = 0;
    private long lastUpload = 0;
    private boolean firstMessage = true;
    private boolean initialized = false;

    public TeamSnapshotTask(EntityPlayerMP player) {
        this.player = player;
    }

    @Override
    public boolean process() {
        if (!initialized) {
            initialized = true;
            if (!buildSnapshot()) return true;
        }

        if (!MinecraftServer.getServer().getConfigurationManager().playerEntityList.contains(player)) return true;

        final long timestamp = System.currentTimeMillis();
        final int packetsPerSecond = Math.max(1, Config.uploadPacketsPerSecond);
        if (timestamp - lastUpload < 1000 / packetsPerSecond) return false;
        lastUpload = timestamp;

        final TeamSnapshotMessage packet = new TeamSnapshotMessage();

        final int addedVeins = packet.putOreVeins(pendingVeins);
        pendingVeins.subList(0, addedVeins).clear();
        sentVeins += addedVeins;

        final int addedFluids = packet.putUndergroundFluids(pendingFluids);
        pendingFluids.subList(0, addedFluids).clear();
        sentFluids += addedFluids;

        final boolean lastMessage = listsEmpty();
        packet.setFirstMessage(firstMessage);
        firstMessage = false;
        packet.setLastMessage(lastMessage);
        VP.network.sendTo(packet, player);

        if (lastMessage) {
            VP.LOG.info(
                    "队伍探矿数据下发完成：下发 {} 条矿脉、{} 条地下流体，跳过 {} 条矿脉、{} 条地下流体",
                    sentVeins,
                    sentFluids,
                    skippedVeins,
                    skippedFluids);
        }

        return lastMessage;
    }

    private boolean buildSnapshot() {
        pendingVeins = new ArrayList<>();
        pendingFluids = new ArrayList<>();

        if (!Config.enableTeamSharing) return false;

        final Team team = TeamManager.getTeamByPlayer(player.getUniqueID());
        if (team == null) return false;

        final TeamProspectionData data = (TeamProspectionData) team.getData(TeamProspectionData.DATA_KEY);
        if (data == null) return false;

        for (int dim : data.knownDimensions()) {
            data.forEachDiscoveredVein(dim, key -> {
                final int chunkX = TeamProspectionData.veinChunkX(key);
                final int chunkZ = TeamProspectionData.veinChunkZ(key);
                final OreVeinPosition source = ServerCache.instance.getOreVein(dim, chunkX, chunkZ);
                if (source == OreVeinPosition.EMPTY_VEIN || source.veinType == VeinType.NO_VEIN) {
                    skippedVeins++;
                    return;
                }
                pendingVeins.add(
                        new OreVeinPosition(
                                dim,
                                chunkX,
                                chunkZ,
                                source.veinType,
                                data.isVeinDepleted(dim, chunkX, chunkZ),
                                source.getSource()));
            });
            data.forEachDiscoveredFluid(dim, key -> {
                final int chunkX = TeamProspectionData.fluidChunkX(key);
                final int chunkZ = TeamProspectionData.fluidChunkZ(key);
                final UndergroundFluidPosition source = ServerCache.instance.getUndergroundFluid(dim, chunkX, chunkZ);
                if (!source.isProspected()) {
                    skippedFluids++;
                    return;
                }
                pendingFluids.add(source);
            });
        }

        return true;
    }

    private boolean listsEmpty() {
        return pendingVeins.isEmpty() && pendingFluids.isEmpty();
    }
}
