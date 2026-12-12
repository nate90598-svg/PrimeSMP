package com.customswords;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityCombustEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.ItemDespawnEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Vector;
import org.bukkit.World;
import org.bukkit.Color;
import org.bukkit.entity.Display;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Only one ritual can run at a time. State survives restarts (data.yml). */
class RitualManager implements Listener {

    private final CustomSwords plugin;
    private final File file;

    private CustomSwords.SwordType sword;
    private String world = "world";
    private int x, y_, z;
    private long endMillis, totalMillis;
    private UUID crafter;
    private BossBar bar;
    private BukkitTask task;
    private BukkitTask holdTask;
    private UUID floating;
    private final NamespacedKey floatKey;
    private final Map<UUID, List<String>> pending = new HashMap<>();

    RitualManager(CustomSwords plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "data.yml");
        this.floatKey = new NamespacedKey(plugin, "ritual_item");
    }

    boolean isActive() {
        return sword != null;
    }

    // ------------------------------------------------------------------ persistence

    void load() {
        if (!file.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);

        ConfigurationSection ps = y.getConfigurationSection("pending");
        if (ps != null) {
            for (String k : ps.getKeys(false)) {
                try {
                    pending.put(UUID.fromString(k), new ArrayList<>(ps.getStringList(k)));
                } catch (IllegalArgumentException ignored) {
                }
            }
        }

        if (y.getBoolean("ritual.active")) {
            CustomSwords.SwordType t = CustomSwords.SwordType.fromString(y.getString("ritual.sword"));
            if (t == null) return;
            sword = t;
            world = y.getString("ritual.world", "world");
            x = y.getInt("ritual.x");
            y_ = y.getInt("ritual.y");
            z = y.getInt("ritual.z");
            endMillis = y.getLong("ritual.end");
            totalMillis = Math.max(1000L, y.getLong("ritual.total"));
            try {
                String c = y.getString("ritual.crafter");
                crafter = c == null ? null : UUID.fromString(c);
            } catch (IllegalArgumentException ex) {
                crafter = null;
            }
            try {
                String it = y.getString("ritual.item");
                floating = it == null ? null : UUID.fromString(it);
            } catch (IllegalArgumentException ex) {
                floating = null;
            }
            if (System.currentTimeMillis() >= endMillis) finish();
            else beginBar();
        }
    }

    void save() {
        plugin.getDataFolder().mkdirs();
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("ritual.active", sword != null);
        if (sword != null) {
            cfg.set("ritual.sword", sword.id);
            cfg.set("ritual.world", world);
            cfg.set("ritual.x", x);
            cfg.set("ritual.y", y_);
            cfg.set("ritual.z", z);
            cfg.set("ritual.end", endMillis);
            cfg.set("ritual.total", totalMillis);
            cfg.set("ritual.crafter", crafter == null ? null : crafter.toString());
            cfg.set("ritual.item", floating == null ? null : floating.toString());
        }
        for (Map.Entry<UUID, List<String>> e : pending.entrySet()) {
            if (!e.getValue().isEmpty()) cfg.set("pending." + e.getKey(), e.getValue());
        }
        try {
            cfg.save(file);
        } catch (IOException ex) {
            plugin.getLogger().warning("Could not save data.yml: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ lifecycle

    void start(Player player, CustomSwords.SwordType t, Location table) {
        sword = t;
        world = table.getWorld().getName();
        x = table.getBlockX();
        y_ = table.getBlockY();
        z = table.getBlockZ();
        crafter = player.getUniqueId();
        totalMillis = Math.max(1, plugin.getConfig().getLong("ritual.duration-seconds", 900)) * 1000L;
        endMillis = System.currentTimeMillis() + totalMillis;
        save();

        // Ender dragon roar for the whole server.
        for (Player pl : Bukkit.getOnlinePlayers()) {
            pl.playSound(pl.getLocation(), Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.MASTER, 1f, 1f);
        }
        if (dropMode()) spawnFloating(t);

        Bukkit.broadcast(plugin.msg("ritual-started", placeholders()));
        // Exact coordinates are sent 1 second after the first message.
        Bukkit.getScheduler().runTaskLater(plugin,
                () -> Bukkit.broadcast(plugin.msg("ritual-coordinates", placeholders())), 20L);

        beginBar();

        if (plugin.getConfig().getString("ritual.give-sword", "end").equalsIgnoreCase("start")) {
            giveOrQueue(player.getUniqueId(), t);
        }
    }

    private void beginBar() {
        bar = BossBar.bossBar(title(), progress(), barColor(), BossBar.Overlay.PROGRESS);
        Bukkit.getServer().showBossBar(bar);
        if (task != null) task.cancel();
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
        if (holdTask != null) holdTask.cancel();
        holdTask = Bukkit.getScheduler().runTaskTimer(plugin, this::hold, 10L, 2L);
    }

    private void tick() {
        if (sword == null) return;
        if (System.currentTimeMillis() >= endMillis) {
            finish();
            return;
        }
        bar.name(title());
        bar.progress(progress());
    }

    private void finish() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        if (holdTask != null) {
            holdTask.cancel();
            holdTask = null;
        }
        if (bar != null) {
            Bukkit.getServer().hideBossBar(bar);
            bar = null;
        }
        CustomSwords.SwordType t = sword;
        UUID c = crafter;
        sword = null;
        crafter = null;

        if (t != null) {
            Bukkit.broadcast(plugin.msg("ritual-ended", Map.of("sword", nameOf(t))));
            String mode = plugin.getConfig().getString("ritual.give-sword", "drop");
            if (mode.equalsIgnoreCase("drop")) {
                dropAtTable(t, c);
            } else if (mode.equalsIgnoreCase("end") && c != null) {
                giveOrQueue(c, t);
            }
        }
        save();
    }

    void shutdown() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        if (holdTask != null) {
            holdTask.cancel();
            holdTask = null;
        }
        if (bar != null) {
            Bukkit.getServer().hideBossBar(bar);
            bar = null;
        }
        save();
    }

    void onJoin(Player p) {
        if (bar != null) p.showBossBar(bar);
        List<String> list = pending.remove(p.getUniqueId());
        if (list != null) {
            for (String id : list) {
                CustomSwords.SwordType t = CustomSwords.SwordType.fromString(id);
                if (t != null) deliver(p, t);
            }
            save();
        }
    }

    // ------------------------------------------------------------------ delivery

    private boolean dropMode() {
        return plugin.getConfig().getString("ritual.give-sword", "end").equalsIgnoreCase("drop");
    }

    private Location center(double dy) {
        World w = Bukkit.getWorld(world);
        return w == null ? null : new Location(w, x + 0.5, y_ + dy, z + 0.5);
    }

    private ItemDisplay findDisplay(UUID id) {
        if (id == null) return null;
        Entity e = Bukkit.getEntity(id);
        return (e instanceof ItemDisplay d && d.isValid()) ? d : null;
    }

    private Color glowColor(CustomSwords.SwordType t) {
        if (t == CustomSwords.SwordType.VOID) return Color.fromRGB(0x7A3FD1); // black would not glow visibly
        return Color.fromRGB(t.color.value());
    }

    /**
     * The sword is shown by an item display entity: it has no hitbox, can't be picked up, and
     * explosions / water / pistons can't move or destroy it, so it stays exactly in place.
     */
    private void spawnFloating(CustomSwords.SwordType t) {
        Location loc = center(1.6);
        if (loc == null) return;
        loc.getChunk().load();
        ItemDisplay d = loc.getWorld().spawn(loc, ItemDisplay.class, disp -> {
            disp.setItemStack(plugin.createSword(t));
            disp.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.GROUND);
            disp.setBillboard(Display.Billboard.FIXED);
            disp.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(),
                    new Vector3f(2.2f, 2.2f, 2.2f), new AxisAngle4f()));
            disp.setTeleportDuration(2);
            disp.setViewRange(2f);
            disp.setGlowing(true);
            disp.setGlowColorOverride(glowColor(t));
            disp.setPersistent(true);
            disp.getPersistentDataContainer().set(floatKey, PersistentDataType.BYTE, (byte) 1);
        });
        floating = d.getUniqueId();
        save();
    }

    private float spin = 0f;

    /** Spins the floating sword, keeps it in place, and recreates it if it went missing. */
    private void hold() {
        if (sword == null || !dropMode()) return;
        Location base = center(1.6);
        if (base == null) return;
        World w = base.getWorld();
        int cx = x >> 4, cz = z >> 4;
        if (!w.isChunkLoaded(cx, cz) || !w.getChunkAt(cx, cz).isEntitiesLoaded()) return;
        ItemDisplay d = findDisplay(floating);
        if (d == null) {
            spawnFloating(sword);
            return;
        }
        if (d.getLocation().distanceSquared(base) > 0.01) d.teleport(base);
        spin = (spin + 8f) % 360f;
        d.setRotation(spin, 0f);
    }

    /** Ritual over: the floating sword is replaced by a real item that drops onto the crafting table. */
    private void dropAtTable(CustomSwords.SwordType t, UUID fallbackCrafter) {
        World w = Bukkit.getWorld(world);
        if (w == null) {
            if (fallbackCrafter != null) giveOrQueue(fallbackCrafter, t);
            return;
        }
        Location loc = center(1.2);
        loc.getChunk().load();

        ItemDisplay d = findDisplay(floating);
        if (d != null) d.remove();
        for (Entity e : w.getNearbyEntities(loc, 4, 4, 4)) { // clear any leftover floating displays
            if (e instanceof ItemDisplay i && i.getPersistentDataContainer().has(floatKey, PersistentDataType.BYTE)) {
                i.remove();
            }
        }
        floating = null;

        Item it = w.dropItem(loc, plugin.createSword(t));
        it.setVelocity(new Vector(0, 0, 0));
        it.setPickupDelay(20);
        it.setInvulnerable(true);
        it.setUnlimitedLifetime(true);
        it.setGlowing(true);

        Bukkit.broadcast(plugin.msg("ritual-dropped", Map.of(
                "sword", nameOf(t),
                "x", String.valueOf(x),
                "y", String.valueOf(y_),
                "z", String.valueOf(z),
                "world", world,
                "dimension", dimension())));
    }

    // ------------------------------------------------------------------ protection

    private boolean isTable(Block b) {
        return sword != null
                && plugin.getConfig().getBoolean("ritual.protect-table", true)
                && b.getX() == x && b.getY() == y_ && b.getZ() == z
                && b.getWorld().getName().equals(world);
    }

    private boolean guardedItem(Entity en) {
        return en instanceof Item it && it.isInvulnerable() && plugin.getType(it.getItemStack()) != null;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onTableBreak(BlockBreakEvent e) {
        if (isTable(e.getBlock())) {
            e.setCancelled(true);
            e.getPlayer().sendActionBar(plugin.msg("table-protected"));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntityExplode(EntityExplodeEvent e) {
        e.blockList().removeIf(this::isTable);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBlockExplode(BlockExplodeEvent e) {
        e.blockList().removeIf(this::isTable);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBurn(BlockBurnEvent e) {
        if (isTable(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onChangeBlock(EntityChangeBlockEvent e) {
        if (isTable(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPistonExtend(BlockPistonExtendEvent e) {
        for (Block b : e.getBlocks()) {
            if (isTable(b)) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPistonRetract(BlockPistonRetractEvent e) {
        for (Block b : e.getBlocks()) {
            if (isTable(b)) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onItemDamage(EntityDamageEvent e) {
        if (guardedItem(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onItemCombust(EntityCombustEvent e) {
        if (guardedItem(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onItemDespawn(ItemDespawnEvent e) {
        if (guardedItem(e.getEntity())) e.setCancelled(true);
    }

    // ------------------------------------------------------------------ delivery

    private void giveOrQueue(UUID uuid, CustomSwords.SwordType t) {
        Player p = Bukkit.getPlayer(uuid);
        if (p != null) {
            deliver(p, t);
        } else {
            pending.computeIfAbsent(uuid, k -> new ArrayList<>()).add(t.id);
            save();
        }
    }

    private void deliver(Player p, CustomSwords.SwordType t) {
        for (ItemStack extra : p.getInventory().addItem(plugin.createSword(t)).values()) {
            p.getWorld().dropItemNaturally(p.getLocation(), extra);
        }
        p.sendMessage(plugin.msg("sword-ready", Map.of("sword", nameOf(t))));
    }

    // ------------------------------------------------------------------ boss bar helpers

    private String nameOf(CustomSwords.SwordType t) {
        return plugin.getConfig().getString(t.path("display-name"), t.defaultName);
    }

    /** Overworld / The Nether / The End (falls back to the world name for custom dimensions). */
    private String dimension() {
        World w = Bukkit.getWorld(world);
        if (w == null) return world;
        return switch (w.getEnvironment()) {
            case NORMAL -> "Overworld";
            case NETHER -> "The Nether";
            case THE_END -> "The End";
            default -> world;
        };
    }

    private Map<String, String> placeholders() {
        return Map.of(
                "sword", nameOf(sword),
                "x", String.valueOf(x),
                "y", String.valueOf(y_),
                "z", String.valueOf(z),
                "world", world,
                "dimension", dimension());
    }

    private float progress() {
        long rem = Math.max(0L, endMillis - System.currentTimeMillis());
        return Math.max(0f, Math.min(1f, (float) rem / (float) totalMillis));
    }

    private Component title() {
        long rem = Math.max(0L, endMillis - System.currentTimeMillis());
        long secs = (rem + 999) / 1000;
        String s = plugin.getConfig().getString("ritual.bossbar-title", "{sword} - {x}, {y}, {z} - {dimension} - {time}")
                .replace("{sword}", nameOf(sword))
                .replace("{x}", String.valueOf(x))
                .replace("{y}", String.valueOf(y_))
                .replace("{z}", String.valueOf(z))
                .replace("{world}", world)
                .replace("{dimension}", dimension())
                .replace("{time}", String.format(Locale.ROOT, "%d:%02d", secs / 60, secs % 60));
        // Black text is hard to read over the game world, so Void's title is dark gray.
        TextColor color = sword == CustomSwords.SwordType.VOID ? NamedTextColor.DARK_GRAY : sword.color;
        return Component.text(s, color);
    }

    private BossBar.Color barColor() {
        String def = switch (sword) {
            case DASH -> "GREEN";
            case BOLT -> "YELLOW";
            case HEART -> "RED";
            case VOID -> "PURPLE"; // Minecraft has no black boss bar color
        };
        String name = plugin.getConfig().getString("ritual.bossbar-colors." + sword.id, def);
        try {
            return BossBar.Color.valueOf(name.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return BossBar.Color.valueOf(def);
        }
    }
}
