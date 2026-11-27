package com.comphenix.protocol.injector;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.logging.Level;

import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import com.comphenix.protocol.AsynchronousManager;
import com.comphenix.protocol.PacketType;
import com.comphenix.protocol.ProtocolLibrary;
import com.comphenix.protocol.async.AsyncFilterManager;
import com.comphenix.protocol.concurrent.PacketTypeListenerSet;
import com.comphenix.protocol.error.ErrorReporter;
import com.comphenix.protocol.error.Report;
import com.comphenix.protocol.error.ReportType;
import com.comphenix.protocol.events.ListenerOptions;
import com.comphenix.protocol.events.ListenerPriority;
import com.comphenix.protocol.events.ListeningWhitelist;
import com.comphenix.protocol.events.NetworkMarker;
import com.comphenix.protocol.events.PacketAdapter;
import com.comphenix.protocol.events.PacketContainer;
import com.comphenix.protocol.events.PacketEvent;
import com.comphenix.protocol.events.PacketListener;
import com.comphenix.protocol.injector.PluginVerifier.VerificationResult;
import com.comphenix.protocol.injector.collection.InboundPacketListenerSet;
import com.comphenix.protocol.injector.collection.OutboundPacketListenerSet;
import com.comphenix.protocol.injector.collection.PacketListenerSet;
import com.comphenix.protocol.injector.netty.Injector;
import com.comphenix.protocol.injector.netty.WirePacket;
import com.comphenix.protocol.injector.netty.manager.NetworkManagerInjector;
import com.comphenix.protocol.injector.packet.PacketRegistry;
import com.comphenix.protocol.utility.MinecraftVersion;
import com.google.common.collect.ImmutableSet;

public class PacketFilterManager implements ListenerManager, InternalManager {

    // plugin verifier reports
    private static final ReportType PLUGIN_VERIFIER_ERROR = new ReportType("Plugin verifier error: %s");
    private static final ReportType INVALID_PLUGIN_VERIFY = new ReportType("Plugin %s does not %s on ProtocolLib");

    // bukkit references
    private final Plugin plugin;
    private final Server server;

    // protocol lib references
    private final ErrorReporter reporter;
    private final MinecraftVersion minecraftVersion;
    private final AsyncFilterManager asyncFilterManager;

    private final PluginVerifier pluginVerifier;

    // packet listeners
    private final PacketTypeListenerSet mainThreadPacketTypes;
    private final InboundPacketListenerSet inboundListeners;
    private final OutboundPacketListenerSet outboundListeners;

    // only for api lookups
    private final Set<PacketListener> registeredListeners;

    // injectors
    private final NetworkManagerInjector networkManagerInjector;

    // status of this manager
    private boolean debug = false;
    private boolean closed = false;
    private boolean injected = false;

    public PacketFilterManager(PacketFilterBuilder builder) {
        // bukkit references
        this.plugin = builder.getLibrary();
        this.server = builder.getServer();

        // protocol lib references
        this.reporter = builder.getReporter();
        this.minecraftVersion = builder.getMinecraftVersion();
        this.asyncFilterManager = builder.getAsyncManager();

        // other stuff
        this.asyncFilterManager.setManager(this);
        this.pluginVerifier = initializePluginVerifier(this, builder.getLibrary(), builder.getReporter());

        // packet listeners
        this.registeredListeners = new HashSet<>();
        this.mainThreadPacketTypes = new PacketTypeListenerSet();
        this.inboundListeners = new InboundPacketListenerSet(mainThreadPacketTypes, this.reporter);
        this.outboundListeners = new OutboundPacketListenerSet(mainThreadPacketTypes, this.reporter);

        // injectors
        this.networkManagerInjector = new NetworkManagerInjector(
                builder.getLibrary(),
                this,
                builder.getReporter());

        // ensure that all packet types are loaded and synced
        PacketRegistry.getClientPacketTypes();
        PacketRegistry.getServerPacketTypes();

        // hook into all connected players
        for (Player player : this.server.getOnlinePlayers()) {
        	this.networkManagerInjector.getInjector(player).inject();
        }
    }

    public static PacketFilterBuilder newBuilder() {
        return new PacketFilterBuilder();
    }

    private static PluginVerifier initializePluginVerifier(
            PacketFilterManager requester,
            Plugin plugin,
            ErrorReporter reporter
    ) {
        try {
            // do this here to prevent us from exploding just because the verifier fails
            return new PluginVerifier(plugin);
        } catch (Exception exception) {
            reporter.reportWarning(requester, Report.newBuilder(PLUGIN_VERIFIER_ERROR)
                    .error(exception)
                    .messageParam(exception.getMessage())
                    .build());
            return null;
        }
    }

    @Override
    public void sendServerPacket(Player receiver, PacketContainer packet) {
        this.sendServerPacket(receiver, packet, true);
    }

    @Override
    public void sendServerPacket(Player receiver, PacketContainer packet, boolean filters) {
        this.sendServerPacket(receiver, packet, null, filters);
    }

    @Override
    public void sendServerPacket(Player receiver, PacketContainer packet, NetworkMarker marker, boolean filters) {
        if (this.closed) {
            return;
        }
        
        // A monitor listener should never modify a packet/event so we can simply invoke monitor listeners
        // independently of our injector pipeline 
        if (!filters && this.hasOutboundListenerFor(packet)) {
            this.runMonitorListeners(packet, () -> {
                PacketEvent event = PacketEvent.fromServer(this, packet, marker, receiver, false);
                this.outboundListeners.invoke(event, ListenerPriority.MONITOR);
            });
        }

        this.networkManagerInjector.getInjector(receiver).sendClientboundPacket(packet.getHandle(), marker, filters);
    }

    @Override
    public void sendWirePacket(Player receiver, int id, byte[] bytes) {
        this.sendWirePacket(receiver, new WirePacket(id, bytes));
    }

    @Override
    public void sendWirePacket(Player receiver, WirePacket packet) {
        if (!this.closed) {
        	this.networkManagerInjector.getInjector(receiver).sendWirePacket(packet);
        }
    }

    @Override
    public void receiveClientPacket(Player sender, PacketContainer packet) {
        this.receiveClientPacket(sender, packet, true);
    }

    @Override
    public void receiveClientPacket(Player sender, PacketContainer packet, boolean filters) {
        this.receiveClientPacket(sender, packet, null, filters);
    }

    @Override
    public void receiveClientPacket(Player sender, PacketContainer packet, NetworkMarker marker, boolean filters) {
        if (this.closed) {
            return;
        }

        // make sure we are on the main thread if any listener of the packet needs it
        if (filters && this.requiresMainThread(packet)) {
            ProtocolLibrary.getScheduler().runTask(
                    () -> this.receiveClientPacket(sender, packet, marker, filters));
            return;
        }

        Object nmsPacket = packet.getHandle();

        if (filters) {
            PacketEvent event = PacketEvent.fromClient(this, packet, marker, sender, false);
            this.invokeInboundPacketListeners(event);

            if (event.isCancelled()) {
                return;
            }

            // Prevent possible de-sync if the packet was replaced by a listener.
            nmsPacket = event.getPacket().getHandle();
        } else if (this.inboundListeners.containsPacketType(packet.getType())) {
            // A monitor listener should never modify a packet/event so we can simply invoke monitor listeners
            // independently of our injector pipeline 
            this.runMonitorListeners(packet, () -> {
                PacketEvent event = PacketEvent.fromClient(this, packet, marker, sender, false);
                this.inboundListeners.invoke(event, ListenerPriority.MONITOR);
            });
        }

        // post to the player inject, reset our cancel state change
        this.networkManagerInjector.getInjector(sender).readServerboundPacket(nmsPacket);
    }

    @Override
    public int getProtocolVersion(Player player) {
        return this.networkManagerInjector.getInjector(player).getProtocolVersion();
    }

    @Override
    public void broadcastServerPacket(PacketContainer packet) {
        this.broadcastServerPacket(packet, this.server.getOnlinePlayers());
    }

    @Override
    public void broadcastServerPacket(PacketContainer packet, Entity entity, boolean includeTracker) {
        if (!this.closed) {
            Collection<Player> trackers = this.getEntityTrackers(entity);
            if (includeTracker && entity instanceof Player) {
                trackers.add((Player) entity);
            }

            this.broadcastServerPacket(packet, trackers);
        }
    }

    @Override
    public void broadcastServerPacket(PacketContainer packet, Location origin, int maxObserverDistance) {
        if (!this.closed) {
            World world = origin.getWorld();
            if (world == null) {
                throw new IllegalArgumentException("The given location " + origin + " has no world associated!");
            }

            Location copy = origin.clone();
            int maxDistance = maxObserverDistance * maxObserverDistance;

            // filter out all target players
            Collection<Player> targetPlayers = new HashSet<>();
            for (Player player : world.getPlayers()) {
                if (player.getLocation().distanceSquared(copy) <= maxDistance) {
                    targetPlayers.add(player);
                }
            }

            this.broadcastServerPacket(packet, targetPlayers);
        }
    }

    @Override
    public void broadcastServerPacket(PacketContainer packet, Collection<? extends Player> targetPlayers) {
        for (Player player : targetPlayers) {
            this.sendServerPacket(player, packet);
        }
    }

    @Override
    public ImmutableSet<PacketListener> getPacketListeners() {
        return ImmutableSet.copyOf(this.registeredListeners);
    }

    @Override
    public void addPacketListener(PacketListener listener) {
        if (!this.closed && !this.registeredListeners.contains(listener)) {
            // get the packet types which we should actually send
            ListeningWhitelist outbound = listener.getSendingWhitelist();
            ListeningWhitelist inbound = listener.getReceivingWhitelist();

            // Remove packets from the lists if they are not supposed to be in those lists
            inbound.getTypes().removeIf(type -> !type.isClient());
            outbound.getTypes().removeIf(type -> !type.isServer());

            // verify plugin if needed
            if (this.shouldVerifyPlugin(outbound, inbound)) {
                this.printPluginWarnings(listener.getPlugin());
            }

            // register as outbound listener if anything outbound is handled
            if (outbound != null && outbound.isEnabled()) {
                // verification
                this.verifyWhitelist(listener, outbound);

                // registration
                this.registeredListeners.add(listener);
                this.outboundListeners.addListener(listener);
            }

            // register as inbound listener if anything outbound is handled
            if (inbound != null && inbound.isEnabled()) {
                // verification
                this.verifyWhitelist(listener, inbound);

                // registration
                this.registeredListeners.add(listener);
                this.inboundListeners.addListener(listener);
            }
        }
    }

    @Override
    public void removePacketListener(PacketListener listener) {
        if (!this.closed && this.registeredListeners.remove(listener)) {
            ListeningWhitelist outbound = listener.getSendingWhitelist();
            ListeningWhitelist inbound = listener.getReceivingWhitelist();

            // remove outbound listeners (if any)
            if (outbound != null && outbound.isEnabled()) {
                this.outboundListeners.removeListener(listener);
            }

            // remove inbound listeners (if any)
            if (inbound != null && inbound.isEnabled()) {
                this.inboundListeners.removeListener(listener);
            }
        }
    }

    @Override
    public void removePacketListeners(Plugin plugin) {
        for (PacketListener listener : this.getPacketListeners()) {
            if (Objects.equals(listener.getPlugin(), plugin)) {
                this.removePacketListener(listener);
            }
        }
    }

    @Override
    public PacketContainer createPacket(PacketType type) {
        return this.createPacket(type, true);
    }

    @Override
    public PacketContainer createPacket(PacketType type, boolean forceDefaults) {
        PacketContainer container = new PacketContainer(type);
        if (forceDefaults) {
            container.getModifier().writeDefaults();
        }

        return container;
    }

    @Override
    public PacketConstructor createPacketConstructor(PacketType type, Object... arguments) {
        return PacketConstructor.DEFAULT.withPacket(type, arguments);
    }

    @Override
    public void updateEntity(Entity entity, List<Player> observers) {
        EntityUtilities.getInstance().updateEntity(entity, observers);
    }

    @Override
    public Entity getEntityFromID(World container, int id) {
        return EntityUtilities.getInstance().getEntity(container, id);
    }

    @Override
    public List<Player> getEntityTrackers(Entity entity) {
        return EntityUtilities.getInstance().getEntityTrackers(entity);
    }

    @Override
    public Set<PacketType> getSendingFilterTypes() {
        return Collections.unmodifiableSet(this.outboundListeners.getPacketTypes());
    }

    @Override
    public Set<PacketType> getReceivingFilterTypes() {
        return Collections.unmodifiableSet(this.inboundListeners.getPacketTypes());
    }

    @Override
    public MinecraftVersion getMinecraftVersion() {
        return this.minecraftVersion;
    }

    @Override
    public boolean isClosed() {
        return this.closed;
    }

    @Override
    public AsynchronousManager getAsynchronousManager() {
        return this.asyncFilterManager;
    }

    @Override
    public void verifyWhitelist(PacketListener listener, ListeningWhitelist whitelist) {
        for (PacketType type : whitelist.getTypes()) {
            if (type == null) {
                throw new IllegalArgumentException("Null packet type in listener of " + PacketAdapter.getPluginName(listener));
            }
        }
    }

    @Override
    public void registerEvents(PluginManager manager, Plugin plugin) {
        if (!this.closed && !this.injected) {
            // prevent duplicate event registrations / injections
            this.injected = true;
            this.networkManagerInjector.inject();

            // Paper disables reconfiguration when any PlayerLoginEvent listener is registered.
            if (!this.networkManagerInjector.isUsingPaperChannelInitializer()) {
                manager.registerEvents(new Listener() {

                    @EventHandler(priority = EventPriority.LOWEST)
                    public void handleLogin(PlayerLoginEvent event) {
                        networkManagerInjector.getInjector(event.getPlayer()).inject();
                    }
                }, plugin);
            }

            // all listeners we need, this is a bit messy, but it makes the job correctly
            manager.registerEvents(new Listener() {

                @EventHandler(priority = EventPriority.LOWEST)
                public void handleJoin(PlayerJoinEvent event) {
                	networkManagerInjector.getInjector(event.getPlayer()).inject();
                }

                @EventHandler(priority = EventPriority.MONITOR)
                public void handleQuit(PlayerQuitEvent event) {
                    PacketFilterManager.this.asyncFilterManager.removePlayer(event.getPlayer());
                }

                @EventHandler(priority = EventPriority.MONITOR)
                public void handlePluginUnload(PluginDisableEvent event) {
                    // don't do this for our plugin!
                    if (event.getPlugin() != PacketFilterManager.this.plugin) {
                        // async handlers run on our own scheduler and keep their worker threads (and the plugin
                        // class loader) alive unless they are cancelled here
                        PacketFilterManager.this.asyncFilterManager.unregisterAsyncHandlers(event.getPlugin());
                        PacketFilterManager.this.removePacketListeners(event.getPlugin());
                    }
                }
            }, plugin);
        }
    }

    @Override
    public void close() {
        if (!this.closed) {
            // mark as closed directly to prevent duplicate calls
            this.closed = true;
            this.injected = false;

            // uninject all clutter
            this.networkManagerInjector.close();

            // clear listener collections
            this.mainThreadPacketTypes.clear();
            this.inboundListeners.clear();
            this.outboundListeners.clear();

            // cleanup
            this.registeredListeners.clear();
            this.asyncFilterManager.cleanupAll();
        }
    }

    @Override
    public boolean isDebug() {
        return this.debug;
    }

    @Override
    public void setDebug(boolean debug) {
        this.debug = debug;
    }

    @Override
    public boolean hasInboundListener(PacketType packetType) {
        return this.inboundListeners.containsPacketType(packetType);
    }

    @Override
    public boolean hasOutboundListener(PacketType packetType) {
        return this.outboundListeners.containsPacketType(packetType);
    }

    @Override
    public boolean mayHaveOutboundListener(Class<?> packetClass) {
        return this.outboundListeners.mayContainPacketClass(packetClass);
    }

    @Override
    public boolean hasMainThreadListener(PacketType packetType) {
        return this.mainThreadPacketTypes.contains(packetType);
    }

    @Override
    public void invokeInboundPacketListeners(PacketEvent event) {
        if (!this.closed) {
            this.postPacketToListeners(this.inboundListeners, event, false);
        }
    }

    @Override
    public void invokeOutboundPacketListeners(PacketEvent event) {
        if (!this.closed) {
            this.postPacketToListeners(this.outboundListeners, event, true);
        }
    }
    
    private boolean hasOutboundListenerFor(PacketContainer packet) {
        if (this.outboundListeners.containsPacketType(packet.getType())) {
            return true;
        }

        return this.anyBundleSubPacket(packet, subPacket -> this.outboundListeners.mayContainPacketClass(subPacket.getClass()));
    }

    private boolean requiresMainThread(PacketContainer packet) {
        if (this.server.isPrimaryThread()) {
            return false;
        }

        if (this.hasMainThreadListener(packet.getType())) {
            return true;
        }

        // the listeners of the packets inside a bundle are invoked as well, so they need the main thread too. The raw
        // packets are inspected: wrapping all of them just to read their types is not needed for this check
        return this.anyBundleSubPacket(packet, subPacket -> {
            PacketType subPacketType = PacketRegistry.getPacketType(PacketType.Protocol.PLAY, subPacket.getClass());
            return subPacketType != null && this.hasMainThreadListener(subPacketType);
        });
    }

    private boolean anyBundleSubPacket(PacketContainer packet, Predicate<Object> predicate) {
        if (packet.getType() != PacketType.Play.Server.BUNDLE) {
            return false;
        }

        Iterable<?> subPackets = packet.getModifier().<Iterable<?>>withType(Iterable.class).readSafely(0);
        if (subPackets == null) {
            return false;
        }

        for (Object subPacket : subPackets) {
            if (subPacket != null && predicate.test(subPacket)) {
                return true;
            }
        }
        return false;
    }

    private void runMonitorListeners(PacketContainer packet, Runnable notifyMonitor) {
        if (this.requiresMainThread(packet)) {
            ProtocolLibrary.getScheduler().runTask(notifyMonitor);
        } else {
            notifyMonitor.run();
        }
    }

    private void postPacketToListeners(PacketListenerSet listeners, PacketEvent event, boolean outbound) {
        try {
            // append async marker if any async listener for the packet was registered
            if (this.asyncFilterManager.hasAsynchronousListeners(event)) {
                Injector injector = this.networkManagerInjector.getInjector(event.getPlayer());
                event.setAsyncMarker(this.asyncFilterManager.createAsyncMarker(injector));
            }

            // post to sync listeners
            listeners.invoke(event);

            // check if we need to post the packet to the async handler
            if (!event.isCancelled() && event.getAsyncMarker() != null && !event.getAsyncMarker().isAsyncCancelled()) {
                this.asyncFilterManager.enqueueSyncPacket(event, event.getAsyncMarker());

                // cancel the packet here for async processing (enqueueSyncPacket will create a copy of the event)
                event.setReadOnly(false);
                event.setCancelled(true);
            }
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "Failed to process " + (outbound ? "outbound" : "inbound") + " packet event: " + event, t);
        }
    }

    private boolean shouldVerifyPlugin(ListeningWhitelist out, ListeningWhitelist in) {
        if (out != null && out.isEnabled() && !out.getOptions().contains(ListenerOptions.SKIP_PLUGIN_VERIFIER)) {
            return true;
        }

        return in != null && in.isEnabled() && !in.getOptions().contains(ListenerOptions.SKIP_PLUGIN_VERIFIER);
    }

    private void printPluginWarnings(Plugin plugin) {
        // check if we were able to initialize the plugin verifier
        if (this.pluginVerifier != null) {
            VerificationResult result = this.pluginVerifier.verify(plugin);
            if (result != VerificationResult.VALID) {
                this.reporter.reportWarning(this, Report.newBuilder(INVALID_PLUGIN_VERIFY)
                        .messageParam(plugin.getName(), result)
                        .build());
            }
        }
    }
}
