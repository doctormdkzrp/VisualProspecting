package com.sinthoras.visualprospecting.network;

import java.util.ArrayList;
import java.util.List;

import com.sinthoras.visualprospecting.VP;
import com.sinthoras.visualprospecting.database.ClientCache;
import com.sinthoras.visualprospecting.database.OreVeinPosition;
import com.sinthoras.visualprospecting.database.UndergroundFluidPosition;
import com.sinthoras.visualprospecting.utils.VPByteBufUtils;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Server to client transfer of the team's whole prospection record, sent once per login.
 * <p>
 * The payload is split over as many packets as needed to stay below {@link VP#uploadSizePerPacketInBytes}. The first
 * packet resets the client side accumulation, the last one applies it to {@link ClientCache}. An empty snapshot is sent
 * as a single first-and-last packet so the client always flushes.
 */
public class TeamSnapshotMessage implements IMessage {

    private static final int BYTES_OVERHEAD = 2 * Byte.BYTES + 2 * Integer.BYTES;

    private final List<OreVeinPosition> oreVeins = new ArrayList<>();
    private final List<UndergroundFluidPosition> undergroundFluids = new ArrayList<>();
    private int bytesUsed = BYTES_OVERHEAD;
    private boolean isFirstMessage = false;
    private boolean isLastMessage = false;

    public TeamSnapshotMessage() {}

    public int putOreVeins(List<OreVeinPosition> oreVeins) {
        int addedOreVeins = 0;
        for (OreVeinPosition vein : oreVeins) {
            final int veinByteSize = vein.getPacketBytes();
            if ((bytesUsed + veinByteSize) > VP.uploadSizePerPacketInBytes) break;
            this.oreVeins.add(vein);
            bytesUsed += veinByteSize;
            addedOreVeins++;
        }
        return addedOreVeins;
    }

    public int putUndergroundFluids(List<UndergroundFluidPosition> undergroundFluids) {
        final int availableBytes = VP.uploadSizePerPacketInBytes - bytesUsed;
        final int maxAddedUndergroundFluids = Math.max(0, availableBytes / UndergroundFluidPosition.BYTES);
        final int addedUndergroundFluids = Math.min(undergroundFluids.size(), maxAddedUndergroundFluids);
        this.undergroundFluids.addAll(undergroundFluids.subList(0, addedUndergroundFluids));
        bytesUsed += addedUndergroundFluids * UndergroundFluidPosition.BYTES;
        return addedUndergroundFluids;
    }

    public boolean isEmpty() {
        return oreVeins.isEmpty() && undergroundFluids.isEmpty();
    }

    public void setFirstMessage(boolean isFirstMessage) {
        this.isFirstMessage = isFirstMessage;
    }

    public void setLastMessage(boolean isLastMessage) {
        this.isLastMessage = isLastMessage;
    }

    public int getPacketBytes() {
        return BYTES_OVERHEAD + oreVeins.stream().mapToInt(OreVeinPosition::getPacketBytes).sum()
                + UndergroundFluidPosition.BYTES * undergroundFluids.size();
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        isFirstMessage = buf.readBoolean();
        isLastMessage = buf.readBoolean();
        oreVeins.addAll(VPByteBufUtils.ReadOreVeinPositions(buf));
        undergroundFluids.addAll(VPByteBufUtils.ReadUndergroundFluidPositions(buf));
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeBoolean(isFirstMessage);
        buf.writeBoolean(isLastMessage);
        VPByteBufUtils.WriteOreVeinPositions(buf, oreVeins);
        VPByteBufUtils.WriteUndergroundFluidPositions(buf, undergroundFluids);
    }

    public static class ClientHandler implements IMessageHandler<TeamSnapshotMessage, IMessage> {

        private static List<OreVeinPosition> oreVeins;
        private static List<UndergroundFluidPosition> undergroundFluids;

        @Override
        public IMessage onMessage(TeamSnapshotMessage message, MessageContext ctx) {
            if (message.isFirstMessage) {
                oreVeins = new ArrayList<>();
                undergroundFluids = new ArrayList<>();
            }
            if (oreVeins == null || undergroundFluids == null) {
                return null;
            }
            oreVeins.addAll(message.oreVeins);
            undergroundFluids.addAll(message.undergroundFluids);
            if (message.isLastMessage) {
                final List<OreVeinPosition> veins = oreVeins;
                final List<UndergroundFluidPosition> fluids = undergroundFluids;
                oreVeins = null;
                undergroundFluids = null;
                ClientCache.instance.applyTeamSnapshot(veins, fluids);
            }
            return null;
        }
    }
}
