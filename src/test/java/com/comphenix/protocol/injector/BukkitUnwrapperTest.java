package com.comphenix.protocol.injector;

import java.util.UUID;

import com.comphenix.protocol.BukkitInitialization;

import net.minecraft.server.level.ServerPlayer;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class BukkitUnwrapperTest {

    @BeforeAll
    public static void beforeClass() {
        BukkitInitialization.initializeAll();
    }

    @Test
    public void testProxyPlayerUnwrapsDelegate() {
        ServerPlayer handle = mock(ServerPlayer.class);
        CraftPlayer craftPlayer = mock(CraftPlayer.class);
        when(craftPlayer.getHandle()).thenReturn(handle);

        Player proxy = mock(Player.class);
        when(proxy.getPlayer()).thenReturn(craftPlayer);

        assertSame(handle, BukkitUnwrapper.getInstance().unwrapItem(proxy));
    }

    @Test
    public void testProxyPlayerThrowingFromGetPlayerFallsBackToUuid() {
        UUID uuid = UUID.randomUUID();
        ServerPlayer handle = mock(ServerPlayer.class);
        CraftPlayer craftPlayer = mock(CraftPlayer.class);
        when(craftPlayer.getHandle()).thenReturn(handle);

        Player proxy = mock(Player.class);
        when(proxy.getPlayer()).thenThrow(new UnsupportedOperationException("no delegate"));
        when(proxy.getUniqueId()).thenReturn(uuid);

        when(Bukkit.getServer().getPlayer(uuid)).thenReturn(craftPlayer);
        try {
            assertSame(handle, BukkitUnwrapper.getInstance().unwrapItem(proxy));
        } finally {
            when(Bukkit.getServer().getPlayer(uuid)).thenReturn(null);
        }
    }

    @Test
    public void testProxyPlayerWithoutDelegateOrOnlinePlayerReturnsNull() {
        UUID uuid = UUID.randomUUID();
        Player proxy = mock(Player.class);
        when(proxy.getPlayer()).thenReturn(null);
        when(proxy.getUniqueId()).thenReturn(uuid);

        assertNull(BukkitUnwrapper.getInstance().unwrapItem(proxy));
    }
}
