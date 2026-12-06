package dev.prisma.ac.esp;

import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.item.ItemStack;

import java.util.List;

/** Access to the rules of {@link FakeStatsFilter} for the bench. */
public final class FakeStatsFilterAccess {

    private FakeStatsFilterAccess() {
    }

    public static boolean spoof(List<EntityData<?>> data, boolean player, float value) {
        return FakeStatsFilter.spoofMetadata(data, player, value);
    }

    public static boolean item(ItemStack item, boolean durability, boolean count) {
        return FakeStatsFilter.spoofItem(item, durability, count);
    }
}
