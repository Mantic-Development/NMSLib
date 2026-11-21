package me.fullpage.nmslib.packet;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Shows per-player item copies in the four equipped armor slots without modifying server inventory.
 */
public final class EquippedArmorDisplay implements Listener, AutoCloseable {
    private final Plugin owner;
    private final String name;
    private final Layout layout;
    private final Map<UUID, Channel> channels = new HashMap<>();
    private final Map<UUID, Object[][]> snapshots = new ConcurrentHashMap<>();

    public EquippedArmorDisplay(Plugin owner) throws ReflectiveOperationException {
        this.owner = owner;
        name = owner.getName() + "_armor_display_" + System.identityHashCode(this);
        Class<?> server = Bukkit.getServer().getClass();
        layout = new Layout(server.getPackage().getName(), server.getClassLoader());
        try {
            Bukkit.getPluginManager().registerEvents(this, owner);
            for (Player player : Bukkit.getOnlinePlayers()) inject(player);
        } catch (RuntimeException | LinkageError failure) {
            close();
            throw failure;
        }
    }

    /**
     * Publishes detached item copies on the server thread. Both arrays are ordered helmet to boots.
     * A null display entry leaves the corresponding item untouched.
     */
    public void update(Player player, ItemStack[] original, ItemStack[] display) throws ReflectiveOperationException {
        if (!Bukkit.isPrimaryThread())
            throw new IllegalStateException("Armor displays must be updated on the server thread");
        if (original.length != 4 || display.length != 4)
            throw new IllegalArgumentException("Expected four armor slots");
        Object[][] pairs = new Object[4][];
        boolean hasDisplay = false;
        for (int i = 0; i < 4; i++) {
            if (original[i] == null || display[i] == null) continue;
            pairs[i] = new Object[]{
                    layout.toNative.invoke(null, original[i]), layout.toNative.invoke(null, display[i])
            };
            hasDisplay = true;
        }
        UUID id = player.getUniqueId();
        if (hasDisplay) snapshots.put(id, pairs);
        else snapshots.remove(id);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        inject(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        snapshots.remove(id);
        remove(channels.remove(id));
    }

    @Override
    public void close() {
        snapshots.clear();
        HandlerList.unregisterAll(this);
        channels.values().forEach(this::remove);
        channels.clear();
    }

    private void inject(Player player) {
        try {
            Object handle = layout.handle.invoke(player);
            Object listener = layout.listener.get(handle);
            if (listener == null) return;
            Object connection = layout.connection.get(listener);
            Channel channel = (Channel) layout.channel.get(connection);
            if (channel == null) return;
            UUID id = player.getUniqueId();
            remove(channels.put(id, channel));
            channel.eventLoop().execute(() -> {
                if (channel.pipeline().get("packet_handler") != null && channel.pipeline().get(name) == null) {
                    channel.pipeline().addBefore("packet_handler", name, new Handler(id));
                }
            });
        } catch (ReflectiveOperationException | RuntimeException failure) {
            owner.getLogger().log(Level.WARNING, "Could not attach equipped armor display", failure);
        }
    }

    private void remove(Channel channel) {
        if (channel == null) return;
        channel.eventLoop().execute(() -> {
            if (channel.pipeline().get(name) != null) channel.pipeline().remove(name);
        });
    }

    private final class Handler extends ChannelOutboundHandlerAdapter {
        private final UUID player;
        private boolean logged;

        Handler(UUID player) {
            this.player = player;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object packet, ChannelPromise promise) {
            Object[][] pairs = snapshots.get(player);
            Object outgoing = packet;
            List<Object> updates = null;
            try {
                if (pairs != null && packet.getClass() == layout.slotPacket && layout.slotWindow.getInt(packet) == 0) {
                    int slot = layout.slotNumber.getInt(packet);
                    if (slot >= 5 && slot <= 8) {
                        outgoing = replacement(pairs[slot - 5], layout.slotItem.get(packet), layout.slotState, packet, slot);
                        if (outgoing == null) outgoing = packet;
                    }
                } else if (pairs != null && packet.getClass() == layout.contentPacket && layout.contentWindow.getInt(packet) == 0) {
                    Object content = layout.contentItems.get(packet);
                    if (content != null) {
                        List<?> items = content instanceof List ? (List<?>) content : Arrays.asList((Object[]) content);
                        if (items.size() > 8) {
                            for (int slot = 5; slot <= 8; slot++) {
                                Object update = replacement(pairs[slot - 5], items.get(slot), layout.contentState, packet, slot);
                                if (update == null) continue;
                                if (updates == null) updates = new ArrayList<>(4);
                                updates.add(update);
                            }
                        }
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                outgoing = packet;
                updates = null;
                if (!logged) {
                    logged = true;
                    owner.getLogger().log(Level.WARNING, "Could not render equipped armor display", failure);
                }
            }

            ctx.write(outgoing, promise);
            // Follow a full inventory sync with slot updates so the native contents and cursor stay intact.
            if (updates != null) for (Object update : updates) ctx.write(update, ctx.voidPromise());
        }

        private Object replacement(Object[] pair, Object original, Field state, Object packet, int slot)
                throws ReflectiveOperationException {
            if (pair == null || original == null || !(boolean) layout.matches.invoke(null, original, pair[0]))
                return null;
            return state == null ? layout.slotConstructor.newInstance(0, slot, pair[1])
                    : layout.slotConstructor.newInstance(0, state.getInt(packet), slot, pair[1]);
        }
    }

    private static final class Layout {
        final Class<?> slotPacket, contentPacket;
        final Method handle, toNative, matches;
        final Field listener, connection, channel, slotWindow, slotState, slotNumber, slotItem;
        final Field contentWindow, contentState, contentItems;
        final Constructor<?> slotConstructor;

        Layout(String craft, ClassLoader loader) throws ReflectiveOperationException {
            Class<?> craftPlayer = Class.forName(craft + ".entity.CraftPlayer", false, loader);
            handle = craftPlayer.getMethod("getHandle");
            listener = field(handle.getReturnType(), "ServerGamePacketListenerImpl", "PlayerConnection");
            connection = field(listener.getType(), "Connection", "NetworkManager");
            channel = field(connection.getType(), "Channel");
            String legacy = "net.minecraft.server." + craft.substring(craft.lastIndexOf('.') + 1) + ".";
            String game = "net.minecraft.network.protocol.game.";
            Class<?> nativeItem = load(loader, "net.minecraft.world.item.ItemStack", legacy + "ItemStack");
            Class<?> craftItem = Class.forName(craft + ".inventory.CraftItemStack", false, loader);
            toNative = craftItem.getMethod("asNMSCopy", ItemStack.class);
            matches = findMatcher(nativeItem, toNative);

            slotPacket = load(loader, game + "ClientboundContainerSetSlotPacket", game + "PacketPlayOutSetSlot", legacy + "PacketPlayOutSetSlot");
            contentPacket = load(loader, game + "ClientboundContainerSetContentPacket", game + "PacketPlayOutWindowItems", legacy + "PacketPlayOutWindowItems");
            List<Field> slotInts = intFields(slotPacket);
            List<Field> contentInts = intFields(contentPacket);
            if ((slotInts.size() != 2 && slotInts.size() != 3) || contentInts.size() != slotInts.size() - 1) {
                throw new NoSuchFieldException("Unexpected player inventory packet fields");
            }
            slotWindow = slotInts.get(0);
            slotNumber = slotInts.get(slotInts.size() - 1);
            slotItem = field(slotPacket, nativeItem.getSimpleName());
            contentWindow = contentInts.get(0);
            contentItems = field(contentPacket, "List", "NonNullList", "ItemStack[]");
            slotState = slotInts.size() == 3 ? slotInts.get(1) : null;
            contentState = contentInts.size() == 2 ? contentInts.get(1) : null;
            slotConstructor = slotState == null ? slotPacket.getConstructor(int.class, int.class, nativeItem)
                    : slotPacket.getConstructor(int.class, int.class, int.class, nativeItem);
        }

        private static Method findMatcher(Class<?> item, Method toNative) throws ReflectiveOperationException {
            ItemStack sample = new ItemStack(org.bukkit.Material.LEATHER_HELMET);
            ItemStack named = sample.clone();
            org.bukkit.inventory.meta.ItemMeta meta = named.getItemMeta();
            meta.setDisplayName("NMSLib inventory display probe");
            named.setItemMeta(meta);
            Object original = toNative.invoke(null, sample);
            Object same = toNative.invoke(null, sample);
            Object differentData = toNative.invoke(null, named);
            Object differentType = toNative.invoke(null, new ItemStack(org.bukkit.Material.IRON_HELMET));
            for (Method method : item.getDeclaredMethods()) {
                if (!Modifier.isPublic(method.getModifiers()) || !Modifier.isStatic(method.getModifiers())
                        || method.getReturnType() != boolean.class
                        || !Arrays.equals(method.getParameterTypes(), new Class<?>[]{item, item})) continue;
                if ((boolean) method.invoke(null, original, same)
                        && !(boolean) method.invoke(null, original, differentData)
                        && !(boolean) method.invoke(null, original, differentType)) return method;
            }
            throw new NoSuchMethodException("No native item comparison includes metadata");
        }

        private static List<Field> intFields(Class<?> type) {
            List<Field> fields = new ArrayList<>(3);
            for (Field member : type.getDeclaredFields()) {
                if (!Modifier.isStatic(member.getModifiers()) && member.getType() == int.class) {
                    member.setAccessible(true);
                    fields.add(member);
                }
            }
            return fields;
        }

        private static Class<?> load(ClassLoader loader, String... names) throws ClassNotFoundException {
            for (String name : names) {
                try {
                    return Class.forName(name, false, loader);
                } catch (ClassNotFoundException ignored) {
                    // Try the other server mappings.
                }
            }
            throw new ClassNotFoundException(Arrays.toString(names));
        }

        private static Field field(Class<?> type, String... names) throws NoSuchFieldException {
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                for (Field member : current.getDeclaredFields()) {
                    if (!Modifier.isStatic(member.getModifiers()) && Arrays.asList(names).contains(member.getType().getSimpleName())) {
                        member.setAccessible(true);
                        return member;
                    }
                }
            }
            throw new NoSuchFieldException(type.getName() + " " + Arrays.toString(names));
        }
    }
}
