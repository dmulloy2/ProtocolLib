package com.comphenix.protocol.injector.netty.channel;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.comphenix.protocol.BukkitInitialization;
import com.comphenix.protocol.PacketType;
import com.comphenix.protocol.PacketType.Protocol;
import com.comphenix.protocol.error.ErrorReporter;
import com.comphenix.protocol.events.PacketEvent;
import com.comphenix.protocol.injector.ListenerManager;

import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.ScheduledFuture;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.ping.ClientboundPongResponsePacket;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

public class NettyEventLoopProxyTest {

    private static final List<Packet<?>> PACKETS = List.of(new ClientboundPongResponsePacket(1),
            new ClientboundPongResponsePacket(2), new ClientboundPongResponsePacket(3));

    private final EmbeddedChannel channel = new EmbeddedChannel();
    private final List<Object> processedPackets = new ArrayList<>();

    @BeforeAll
    public static void beforeClass() {
        BukkitInitialization.initializeAll();
    }

    @Test
    public void testScheduledCallableOfCancelledPacketIsReplaced() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        NettyChannelInjector injector = mock(NettyChannelInjector.class);
        // a listener cancelled the packet sent by the callable
        when(injector.processOutbound(any())).thenReturn(null);

        NettyEventLoopProxy proxy = new NettyEventLoopProxy(channel.eventLoop(), injector);
        boolean[] called = new boolean[1];
        Callable<String> callable = () -> {
            called[0] = true;
            return "sent";
        };

        // used to pass null to netty instead of the no-op callable
        ScheduledFuture<String> future = proxy.schedule(callable, 0, TimeUnit.MILLISECONDS);
        assertNotNull(future);

        channel.runScheduledPendingTasks();
        assertFalse(called[0]);
    }

    @Test
    public void testPacketsWrittenByOneTaskAreProcessed() {
        Channel proxy = this.createChannelProxy(event -> { });

        proxy.eventLoop().execute(() -> PACKETS.forEach(proxy::write));
        this.channel.runPendingTasks();

        this.assertProcessedOnceAndSent();
    }

    @Test
    public void testPacketWrittenAfterFlushTaskIsProcessed() {
        Channel proxy = this.createChannelProxy(event -> { });

        for (Packet<?> packet : PACKETS) {
            proxy.eventLoop().execute(proxy::flush);
            this.channel.runPendingTasks();
            proxy.write(packet);
        }

        this.assertProcessedOnceAndSent();
    }

    @Test
    public void testPacketWrittenAfterPacketWithNetworkMarkerIsProcessed() {
        // a bundle gets a network marker when one of its packets has a listener
        Channel proxy = this.createChannelProxy(PacketEvent::getNetworkMarker);

        PACKETS.forEach(proxy::write);

        this.assertProcessedOnceAndSent();
    }

    @Test
    public void testPacketOfTaskIsProcessedOnce() {
        Channel proxy = this.createChannelProxy(event -> { });

        this.scheduleWrites(proxy);

        this.assertProcessedOnceAndSent();
    }

    @Test
    public void testPacketOfTaskWithNetworkMarkerIsProcessedOnce() {
        Channel proxy = this.createChannelProxy(PacketEvent::getNetworkMarker);

        this.scheduleWrites(proxy);

        this.assertProcessedOnceAndSent();
    }

    private void scheduleWrites(Channel proxy) {
        // the tasks need a field of the type Packet, like the ones of the Connection
        Packet<?> first = PACKETS.get(0);
        Packet<?> second = PACKETS.get(1);
        Packet<?> third = PACKETS.get(2);
        Callable<Object> callable = () -> proxy.write(third);

        proxy.eventLoop().execute(() -> proxy.write(first));
        proxy.eventLoop().execute(() -> proxy.write(second));
        proxy.eventLoop().submit(callable);
        this.channel.runPendingTasks();
    }

    private void assertProcessedOnceAndSent() {
        this.channel.flush();
        assertEquals(PACKETS, this.processedPackets);
        assertEquals(PACKETS, new ArrayList<>(this.channel.outboundMessages()));
    }

    private Channel createChannelProxy(Consumer<PacketEvent> listener) {
        ListenerManager listenerManager = mock(ListenerManager.class);
        when(listenerManager.mayHaveOutboundListener(any())).thenReturn(true);
        when(listenerManager.hasOutboundListener(any())).thenReturn(true);
        doAnswer(invocation -> {
            PacketEvent event = invocation.getArgument(0);
            this.processedPackets.add(event.getPacket().getHandle());
            listener.accept(event);
            return null;
        }).when(listenerManager).invokeOutboundPacketListeners(any());

        // the real Connection can't be loaded in tests, so the injector gets a stand-in and a mocked invoker
        NettyChannelInjector injector;
        try (MockedConstruction<PacketListenerInvoker> ignored = mockConstruction(PacketListenerInvoker.class)) {
            injector = spy(new NettyChannelInjector(null, new FakeNetworkManager(), this.channel, listenerManager,
                    mock(InjectionFactory.class), mock(ErrorReporter.class)));
        }
        doReturn(Protocol.PLAY).when(injector).getCurrentProtocol(PacketType.Sender.SERVER);
        return LegacyNettyChannelProxy.createChannelProxy(this.channel,
                new NettyEventLoopProxy(this.channel.eventLoop(), injector), injector);
    }

    private static final class FakeNetworkManager {

        private Channel channel;
    }
}
