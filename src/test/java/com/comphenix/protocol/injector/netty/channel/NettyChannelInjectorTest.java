package com.comphenix.protocol.injector.netty.channel;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import com.comphenix.protocol.BukkitInitialization;
import com.comphenix.protocol.PacketType;
import com.comphenix.protocol.PacketType.Protocol;
import com.comphenix.protocol.ProtocolLibrary;
import com.comphenix.protocol.error.ErrorReporter;
import com.comphenix.protocol.events.ConnectionSide;
import com.comphenix.protocol.events.NetworkMarker;
import com.comphenix.protocol.events.PacketContainer;
import com.comphenix.protocol.events.PacketEvent;
import com.comphenix.protocol.events.PacketPostListener;
import com.comphenix.protocol.injector.ListenerManager;
import com.comphenix.protocol.injector.temporary.TemporaryPlayerFactory;
import com.comphenix.protocol.scheduler.ProtocolScheduler;
import com.comphenix.protocol.utility.MinecraftFields;

import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.protocol.Packet;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class NettyChannelInjectorTest {

    @BeforeAll
    public static void beforeClass() {
        BukkitInitialization.initializeAll();
    }

    @Test
    public void testBundleNeedsMainThreadForSubPacketListener() {
        ListenerManager listenerManager = createListenerManager(PacketType.Play.Server.SYSTEM_CHAT);
        PacketContainer bundle = createBundle(
                new PacketContainer(PacketType.Play.Server.KEEP_ALIVE),
                new PacketContainer(PacketType.Play.Server.SYSTEM_CHAT));

        assertTrue(NettyChannelInjector.hasMainThreadListener(listenerManager, Protocol.PLAY, bundle));
    }

    @Test
    public void testBundleNeedsMainThreadForBundleListener() {
        ListenerManager listenerManager = createListenerManager(PacketType.Play.Server.BUNDLE);
        PacketContainer bundle = createBundle(new PacketContainer(PacketType.Play.Server.KEEP_ALIVE));

        assertTrue(NettyChannelInjector.hasMainThreadListener(listenerManager, Protocol.PLAY, bundle));
    }

    @Test
    public void testBundleWithoutListenedSubPacketsStaysOffMainThread() {
        ListenerManager listenerManager = createListenerManager(PacketType.Play.Server.SYSTEM_CHAT);
        PacketContainer bundle = createBundle(
                new PacketContainer(PacketType.Play.Server.KEEP_ALIVE),
                new PacketContainer(PacketType.Play.Server.KEEP_ALIVE));

        assertFalse(NettyChannelInjector.hasMainThreadListener(listenerManager, Protocol.PLAY, bundle));
    }

    @Test
    public void testSinglePacketOnlyChecksItsOwnType() {
        ListenerManager listenerManager = createListenerManager(PacketType.Play.Server.SYSTEM_CHAT);

        assertTrue(NettyChannelInjector.hasMainThreadListener(listenerManager, Protocol.PLAY,
                new PacketContainer(PacketType.Play.Server.SYSTEM_CHAT)));
        assertFalse(NettyChannelInjector.hasMainThreadListener(listenerManager, Protocol.PLAY,
                new PacketContainer(PacketType.Play.Server.KEEP_ALIVE)));
    }

    @Test
    public void testRescheduledBundleKeepsNetworkMarker() throws Exception {
        ListenerManager listenerManager = createListenerManager(PacketType.Play.Server.SYSTEM_CHAT);
        PacketContainer bundle = createBundle(
                new PacketContainer(PacketType.Play.Server.KEEP_ALIVE),
                new PacketContainer(PacketType.Play.Server.SYSTEM_CHAT));
        SendAction action = new SendAction((Packet<?>) bundle.getHandle());

        NetworkMarker marker = new NetworkMarker(ConnectionSide.SERVER_SIDE, PacketType.Play.Server.BUNDLE);
        PacketPostListener postListener = mock(PacketPostListener.class);
        marker.addPostListener(postListener);

        // the real Connection can't be loaded in tests, so the injector gets a stand-in and a mocked invoker
        NettyChannelInjector injector;
        try (MockedConstruction<PacketListenerInvoker> ignored = mockConstruction(PacketListenerInvoker.class)) {
            injector = spy(new NettyChannelInjector(null, new FakeNetworkManager(), new EmbeddedChannel(),
                    listenerManager, mock(InjectionFactory.class), mock(ErrorReporter.class)));
        }
        doReturn(Protocol.PLAY).when(injector).getCurrentProtocol(PacketType.Sender.SERVER);
        Field injected = NettyChannelInjector.class.getDeclaredField("injected");
        injected.setAccessible(true);
        injected.setBoolean(injector, true);

        ProtocolScheduler scheduler = mock(ProtocolScheduler.class);
        try (MockedStatic<ProtocolLibrary> protocolLibrary = mockStatic(ProtocolLibrary.class, CALLS_REAL_METHODS)) {
            protocolLibrary.when(ProtocolLibrary::getScheduler).thenReturn(scheduler);

            // a plugin sends the bundle with a marker off the main thread
            when(Bukkit.getServer().isPrimaryThread()).thenReturn(false);
            injector.sendClientboundPacket(action.packet, marker, true);
            assertNull(injector.processOutbound(action));

            ArgumentCaptor<Runnable> rescheduled = ArgumentCaptor.forClass(Runnable.class);
            verify(scheduler).runTask(rescheduled.capture());
            verify(listenerManager, never()).invokeOutboundPacketListeners(any());

            // the rescheduled send runs on the main thread and is written again
            when(Bukkit.getServer().isPrimaryThread()).thenReturn(true);
            rescheduled.getValue().run();
            Runnable sent = injector.processOutbound(action);
            assertNotNull(sent);
            sent.run();
        } finally {
            when(Bukkit.getServer().isPrimaryThread()).thenReturn(true);
        }

        assertTrue(action.ran);
        verify(postListener).onPostEvent(any(PacketEvent.class));
    }

    @Test
    public void testSkippedPacketsAreComparedByIdentity() throws Exception {
        // two different packets with the same content: record packets compare equal
        Object first = new PacketContainer(PacketType.Play.Server.SYSTEM_CHAT).getHandle();
        Object second = new PacketContainer(PacketType.Play.Server.SYSTEM_CHAT).getHandle();

        ListenerManager listenerManager = mock(ListenerManager.class);
        when(listenerManager.hasOutboundListener(PacketType.Play.Server.SYSTEM_CHAT)).thenReturn(true);
        when(listenerManager.mayHaveOutboundListener(first.getClass())).thenReturn(true);
        assertEquals(first, second);
        assertNotSame(first, second);

        NettyChannelInjector injector = createInjector(listenerManager);

        // the first packet is sent without filters, which must not affect the equal second packet
        injector.sendClientboundPacket(first, null, false);
        injector.processOutbound(new SendAction((Packet<?>) second));
        verify(listenerManager, times(1)).invokeOutboundPacketListeners(any());

        injector.processOutbound(new SendAction((Packet<?>) first));
        verify(listenerManager, times(1)).invokeOutboundPacketListeners(any());
    }

    @Test
    public void testGetPlayerMatchesOnlySameNetworkManager() throws Exception {
        Player temporaryPlayer = TemporaryPlayerFactory.createTemporaryPlayer();
        FakeNetworkManager ownManager = new FakeNetworkManager();
        FakeNetworkManager otherManager = new FakeNetworkManager();
        InjectionFactory factory = mock(InjectionFactory.class);

        NettyChannelInjector injector;
        try (MockedConstruction<PacketListenerInvoker> ignored = mockConstruction(PacketListenerInvoker.class)) {
            injector = new NettyChannelInjector(temporaryPlayer, ownManager, new EmbeddedChannel(),
                    mock(ListenerManager.class), factory, mock(ErrorReporter.class));
        }
        Field playerNameField = NettyChannelInjector.class.getDeclaredField("playerName");
        playerNameField.setAccessible(true);
        playerNameField.set(injector, "Alex");

        Player otherPlayer = mock(Player.class);
        Player matchingPlayer = mock(Player.class);

        // non-NMS mock player should not throw and should not match
        when(Bukkit.getServer().getPlayerExact("Alex")).thenReturn(otherPlayer);
        assertSame(temporaryPlayer, injector.getPlayer());
        verify(factory, never()).cacheInjector(any(Player.class), any());

        try (MockedStatic<MinecraftFields> fields = mockStatic(MinecraftFields.class)) {
            // another player with the same name but a different connection must not be attached
            fields.when(() -> MinecraftFields.getNetworkManager(otherPlayer)).thenReturn(otherManager);
            assertSame(temporaryPlayer, injector.getPlayer());
            verify(factory, never()).cacheInjector(any(Player.class), any());

            // once the real player owns this connection, getPlayer() resolves and caches it
            when(Bukkit.getServer().getPlayerExact("Alex")).thenReturn(matchingPlayer);
            fields.when(() -> MinecraftFields.getNetworkManager(matchingPlayer)).thenReturn(ownManager);
            assertSame(matchingPlayer, injector.getPlayer());
            verify(factory).cacheInjector(matchingPlayer, injector);
        } finally {
            when(Bukkit.getServer().getPlayerExact("Alex")).thenReturn(null);
        }
    }

    @Test
    public void testChannelAccessorDoesNotCacheForeignClassLoader() throws Exception {
        ClassLoader foreignLoader = new ClassLoader(NettyChannelInjectorTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(ForeignNetworkManager.class.getName())) {
                    return super.loadClass(name, resolve);
                }
                try (InputStream input = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                    byte[] bytes = input.readAllBytes();
                    return defineClass(name, bytes, 0, bytes.length);
                } catch (IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }
        };

        Class<?> foreignClass = foreignLoader.loadClass(ForeignNetworkManager.class.getName());
        assertNotNull(NettyChannelInjector.getChannelAccessor(foreignClass));

        Field cacheField = NettyChannelInjector.class.getDeclaredField("CHANNEL_ACCESSORS");
        cacheField.setAccessible(true);
        Map<?, ?> cache = (Map<?, ?>) cacheField.get(null);
        assertFalse(cache.containsKey(foreignClass));
    }

    private static NettyChannelInjector createInjector(ListenerManager listenerManager) throws Exception {
        // the real Connection can't be loaded in tests, so the injector gets a stand-in and a mocked invoker
        NettyChannelInjector injector;
        try (MockedConstruction<PacketListenerInvoker> ignored = mockConstruction(PacketListenerInvoker.class)) {
            injector = spy(new NettyChannelInjector(null, new FakeNetworkManager(), new EmbeddedChannel(),
                    listenerManager, mock(InjectionFactory.class), mock(ErrorReporter.class)));
        }
        doReturn(Protocol.PLAY).when(injector).getCurrentProtocol(PacketType.Sender.SERVER);
        Field injected = NettyChannelInjector.class.getDeclaredField("injected");
        injected.setAccessible(true);
        injected.setBoolean(injector, true);
        return injector;
    }

    private static final class FakeNetworkManager {

        private Channel channel;
    }

    @Test
    public void testInjectSkipsChannelWithoutMinecraftCodec() {
        // server side actors such as bots can be given an active channel that never got the vanilla en-/decoder
        EmbeddedChannel channel = new EmbeddedChannel();
        FakeNetworkManager networkManager = new FakeNetworkManager();
        networkManager.channel = channel;

        NettyChannelInjector injector = createInjector(networkManager, channel);
        injector.inject();

        assertFalse(injector.isInjected());
        assertSame(channel, networkManager.channel);
        assertNull(channel.pipeline().get("protocol_lib_inbound_interceptor"));
        assertNull(channel.pipeline().get("protocol_lib_wire_packet_encoder"));
    }

    @Test
    public void testInjectHooksIntoChannelWithMinecraftCodec() {
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast("decoder", new ChannelInboundHandlerAdapter());
        channel.pipeline().addLast("encoder", new ChannelOutboundHandlerAdapter());
        FakeNetworkManager networkManager = new FakeNetworkManager();
        networkManager.channel = channel;

        NettyChannelInjector injector = createInjector(networkManager, channel);
        injector.inject();

        assertTrue(injector.isInjected());
        assertNotSame(channel, networkManager.channel);
        assertNotNull(channel.pipeline().get("protocol_lib_inbound_interceptor"));
        assertNotNull(channel.pipeline().get("protocol_lib_wire_packet_encoder"));
    }

    private static NettyChannelInjector createInjector(FakeNetworkManager networkManager, Channel channel) {
        try (MockedConstruction<PacketListenerInvoker> ignored = mockConstruction(PacketListenerInvoker.class)) {
            return new NettyChannelInjector(null, networkManager, channel,
                    mock(ListenerManager.class), mock(InjectionFactory.class), mock(ErrorReporter.class));
        }
    }

    private static final class SendAction implements Runnable {

        private final Packet<?> packet;
        private boolean ran;

        private SendAction(Packet<?> packet) {
            this.packet = packet;
        }

        @Override
        public void run() {
            this.ran = true;
        }
    }

    private static ListenerManager createListenerManager(PacketType mainThreadPacketType) {
        ListenerManager listenerManager = mock(ListenerManager.class);
        when(listenerManager.hasMainThreadListener(mainThreadPacketType)).thenReturn(true);
        return listenerManager;
    }

    private static PacketContainer createBundle(PacketContainer... packets) {
        PacketContainer bundle = new PacketContainer(PacketType.Play.Server.BUNDLE);
        bundle.getPacketBundles().write(0, List.of(packets));
        return bundle;
    }

    @SuppressWarnings("unused")
    private static final class ForeignNetworkManager {
        private Channel channel;
    }
}
