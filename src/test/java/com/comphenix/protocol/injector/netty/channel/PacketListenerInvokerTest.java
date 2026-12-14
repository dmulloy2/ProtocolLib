package com.comphenix.protocol.injector.netty.channel;

import java.lang.reflect.Field;

import com.comphenix.protocol.BukkitInitialization;
import com.comphenix.protocol.reflect.accessors.MethodAccessor;
import com.comphenix.protocol.utility.MinecraftReflection;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

public class PacketListenerInvokerTest {

    @BeforeAll
    public static void beforeClass() {
        BukkitInitialization.initializeAll();
    }

    @Test
    public void testInitialization() {
        assertDoesNotThrow(() -> PacketListenerInvoker.ensureStaticInitializedWithoutError());
    }

    @Test
    public void testDisconnectComponentDetection() throws Exception {
        Field disconnectField = PacketListenerInvoker.class.getDeclaredField("PACKET_LISTENER_DISCONNECT");
        disconnectField.setAccessible(true);
        MethodAccessor disconnect = (MethodAccessor) disconnectField.get(null);
        Field usesComponentField = PacketListenerInvoker.class.getDeclaredField("DOES_PACKET_LISTENER_DISCONNECT_USE_COMPONENT");
        usesComponentField.setAccessible(true);

        Class<?> reasonType = disconnect.getMethod().getParameterTypes()[0];
        assertEquals(MinecraftReflection.isIChatBaseComponent(reasonType), usesComponentField.getBoolean(null));
    }
}
