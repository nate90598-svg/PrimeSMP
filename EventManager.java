package com.customswords;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Slime;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.SlimeSplitEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * /eventdeflection <x> <y> <z> [world]  - starts a 20 minute event at those exact coordinates.
 * A huge netherite axe (an invisible, un-killable slime hitbox with a giant axe model) appears.
 * Whoever deals the most damage to it before the timer ends receives the Deflection Axe.
 */
class EventManager implements Listener, CommandExecutor, TabCompleter {

    private final CustomSwords plugin;
    private final DeflectionAxe axe;
    private final File file;
    private final NamespacedKey eventKey;

    private boolean active = false;
    private String world = "world";
    private double x, y_, z;
    private long endMillis, totalMillis;
    private UUID hitbox, display;
    private final Map<UUID, Double> damage = new LinkedHashMap<>();
    private final List<UUID> pending = new ArrayList<>();
    private BossBar bar;
    private BukkitTask task, holdTask;

    EventManager(CustomSwords plugin, DeflectionAxe axe) {
        this.plugin = plugin;
        this.axe = axe;
        this.file = new File(plugin.getDataFolder(), "event.yml");
        this.eventKey = new NamespacedKey(plugin, "deflection_event");
    }

    // ------------------------------------------------------------------ persistence

    void load() {
        if (!file.exists()) return;
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(file);

        for (String s : cfg.getStringList("pending")) {
            try {
                pending.add(UUID.fromString(s));
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (!cfg.getBoolean("event.active")) return;

        active = true;
        world = cfg.getString("event.world", "world");
        x = cfg.getDouble("event.x");
        y_ = cfg.getDouble("event.y");
        z = cfg.getDouble("event.z");
        endMillis = cfg.getLong("event.end");
        totalMillis = Math.max(1000L, cfg.getLong("event.total"));
        hitbox = uuidOrNull(cfg.getString("event.hitbox"));
        display = uuidOrNull(cfg.getString("event.display"));
        ConfigurationSection dm = cfg.getConfigurationSection("damage");
        if (dm != null) {
            for (String k : dm.getKeys(false)) {
                UUID id = uuidOrNull(k);
                if (id != null) damage.put(id, dm.getDouble(k));
            }
        }
        if (System.currentTimeMillis() >= endMillis) finish();
        else begin();
    }

    private static UUID uuidOrNull(String s) {
        try {
            return s == null ? null : UUID.fromString(s);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private void save() {
        plugin.getDataFolder().mkdirs();
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("event.active", active);
        if (active) {
            cfg.set("event.world", world);
            cfg.set("event.x", x);
            cfg.set("event.y", y_);
            cfg.set("event.z", z);
            cfg.set("event.end", endMillis);
            cfg.set("event.total", totalMillis);
            cfg.set("event.hitbox", hitbox == null ? null : hitbox.toString());
            cfg.set("event.display", display == null ? null : display.toString());
            for (Map.Entry<UUID, Double> e : damage.entrySet()) {
                cfg.set("damage." + e.getKey(), e.getValue());
            }
        }
        List<String> p = new ArrayList<>();
        for (UUID id : pending) p.add(id.toString());
        cfg.set("pending", p);
        try {
            cfg.save(file);
        } catch (IOException ex) {
            plugin.getLogger().warning("Could not save event.yml: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ command

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("customswords.admin")) {
            sender.sendMessage(plugin.msg("no-permission"));
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("end")) {
            if (!active) {
                sender.sendMessage(plugin.msg("event-none"));
            } else {
                finish();
            }
            return true;
        }
        if (args.length < 3) {
            sender.sendMessage(plugin.msg("event-usage"));
            return true;
        }
        if (active) {
            sender.sendMessage(plugin.msg("event-already"));
            return true;
        }

        World w;
        Location base = null;
        if (args.length >= 4) {
            w = Bukkit.getWorld(args[3]);
            if (w == null) {
                sender.sendMessage(plugin.msg("event-bad-coords"));
                return true;
            }
        } else if (sender instanceof Player p) {
            w = p.getWorld();
            base = p.getLocation();
        } else {
            w = Bukkit.getWorlds().get(0);
        }

        Double cx = parse(args[0], base == null ? null : base.getX());
        Double cy = parse(args[1], base == null ? null : base.getY());
        Double cz = parse(args[2], base == null ? null : base.getZ());
        if (cx == null || cy == null || cz == null) {
            sender.sendMessage(plugin.msg("event-bad-coords"));
            return true;
        }
        start(w, cx, cy, cz);
        return true;
    }

    /** Parses a number, or ~ / ~5 relative to the sender's position. */
    private static Double parse(String s, Double relativeTo) {
        try {
            if (s.startsWith("~")) {
                if (relativeTo == null) return null;
                return s.length() == 1 ? relativeTo : relativeTo + Double.parseDouble(s.substring(1));
            }
            return Double.parseDouble(s);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (!sender.hasPermission("customswords.admin")) return out;
        if (args.length == 1) {
            out.add("~");
            out.add("end");
        } else if (args.length <= 3) {
            out.add("~");
        } else if (args.length == 4) {
            for (World w : Bukkit.getWorlds()) out.add(w.getName());
        }
        return out;
    }

    // ------------------------------------------------------------------ lifecycle

    private void start(World w, double cx, double cy, double cz) {
        world = w.getName();
        x = cx;
        y_ = cy;
        z = cz;
        damage.clear();
        active = true;
        totalMillis = Math.max(1, plugin.getConfig().getLong("event.duration-seconds", 1200)) * 1000L;
        endMillis = System.currentTimeMillis() + totalMillis;

        spawnEntities(true, true);
        save();

        for (Player pl : Bukkit.getOnlinePlayers()) {
            pl.playSound(pl.getLocation(), Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.MASTER, 1f, 1f);
        }
        Bukkit.broadcast(plugin.msg("event-started"));
        // exact coordinates 1 second after the first message
        Bukkit.getScheduler().runTaskLater(plugin,
                () -> Bukkit.broadcast(plugin.msg("event-coordinates", placeholders())), 20L);
        begin();
    }

    private void begin() {
        bar = BossBar.bossBar(title(), progress(), barColor(), BossBar.Overlay.PROGRESS);
        Bukkit.getServer().showBossBar(bar);
        if (task != null) task.cancel();
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
        if (holdTask != null) holdTask.cancel();
        holdTask = Bukkit.getScheduler().runTaskTimer(plugin, this::hold, 10L, 2L);
    }

    private void tick() {
        if (!active) return;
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
        removeEntities();

        UUID winner = null;
        double best = 0;
        for (Map.Entry<UUID, Double> e : damage.entrySet()) {
            if (e.getValue() > best) {
                best = e.getValue();
                winner = e.getKey();
            }
        }
        active = false;
        Bukkit.broadcast(plugin.msg("event-ended"));
        if (winner != null) {
            String name = Bukkit.getOfflinePlayer(winner).getName();
            Bukkit.broadcast(plugin.msg("event-winner", Map.of(
                    "player", name == null ? "Someone" : name,
                    "damage", String.format(Locale.ROOT, "%.1f", best))));
            giveOrQueue(winner);
        } else {
            Bukkit.broadcast(plugin.msg("event-no-winner"));
        }
        damage.clear();
        hitbox = null;
        display = null;
        save();
    }

    void shutdown() {
        if (task != null) task.cancel();
        if (holdTask != null) holdTask.cancel();
        if (bar != null) Bukkit.getServer().hideBossBar(bar);
        task = holdTask = null;
        bar = null;
        save();
    }

    void onJoin(Player p) {
        if (bar != null) p.showBossBar(bar);
        if (pending.remove(p.getUniqueId())) {
            deliver(p);
            save();
        }
    }

    // ------------------------------------------------------------------ delivery

    private void giveOrQueue(UUID id) {
        Player p = Bukkit.getPlayer(id);
        if (p != null) {
            deliver(p);
        } else {
            pending.add(id);
        }
    }

    /** Like /give: goes into the inventory, or drops at the player's feet if there is no room. */
    private void deliver(Player p) {
        for (ItemStack extra : p.getInventory().addItem(axe.createAxe()).values()) {
            p.getWorld().dropItem(p.getLocation(), extra);
        }
        p.sendMessage(plugin.msg("axe-ready"));
    }

    // ------------------------------------------------------------------ entities

    private double hitboxSize() {
        return Math.max(1, plugin.getConfig().getInt("event.hitbox-size", 8));
    }

    private double hitboxHeight() {
        return 0.52 * hitboxSize();
    }

    private Location base() {
        World w = Bukkit.getWorld(world);
        return w == null ? null : new Location(w, x, y_, z);
    }

    private Entity find(UUID id) {
        if (id == null) return null;
        Entity e = Bukkit.getEntity(id);
        return (e != null && e.isValid()) ? e : null;
    }

    private void spawnEntities(boolean slime, boolean model) {
        Location loc = base();
        if (loc == null) return;
        loc.getChunk().load();
        World w = loc.getWorld();

        if (slime) {
            final int size = (int) hitboxSize();
            Slime s = w.spawn(loc, Slime.class, sl -> {
                sl.setSize(size);
                sl.setAI(false);
                sl.setInvisible(true);
                sl.setSilent(true);
                sl.setCollidable(false);
                sl.setRemoveWhenFarAway(false);
                sl.setPersistent(true);
                sl.setCanPickupItems(false);
                sl.getPersistentDataContainer().set(eventKey, PersistentDataType.BYTE, (byte) 1);
            });
            hitbox = s.getUniqueId();
        }
        if (model) {
            final float scale = (float) plugin.getConfig().getDouble("event.axe-scale", 6.0);
            Location center = loc.clone().add(0, hitboxHeight() / 2.0, 0);
            ItemDisplay d = w.spawn(center, ItemDisplay.class, disp -> {
                disp.setItemStack(new ItemStack(Material.NETHERITE_AXE));
                disp.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
                disp.setBillboard(Display.Billboard.VERTICAL);
                disp.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(),
                        new Vector3f(scale, scale, scale), new AxisAngle4f()));
                disp.setViewRange(4f);
                disp.setGlowing(true);
                disp.setGlowColorOverride(Color.fromRGB(0x55FFFF));
                disp.setPersistent(true);
                disp.getPersistentDataContainer().set(eventKey, PersistentDataType.BYTE, (byte) 1);
            });
            display = d.getUniqueId();
        }
    }

    private void removeEntities() {
        Entity h = find(hitbox);
        if (h != null) h.remove();
        Entity d = find(display);
        if (d != null) d.remove();
        Location loc = base();
        if (loc != null && loc.getWorld().isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) {
            for (Entity e : loc.getWorld().getNearbyEntities(loc, 8, 8, 8)) {
                if (e.getPersistentDataContainer().has(eventKey, PersistentDataType.BYTE)) e.remove();
            }
        }
    }

    /** Keeps the hitbox in place (explosions can't push it) and recreates anything that went missing. */
    private void hold() {
        if (!active) return;
        Location loc = base();
        if (loc == null) return;
        World w = loc.getWorld();
        int cx = loc.getBlockX() >> 4, cz = loc.getBlockZ() >> 4;
        if (!w.isChunkLoaded(cx, cz) || !w.getChunkAt(cx, cz).isEntitiesLoaded()) return;

        Entity h = find(hitbox);
        Entity d = find(display);
        if (h == null || d == null) {
            // remove stray halves, then rebuild what is missing
            if (h == null && d != null) { d.remove(); d = null; }
            spawnEntities(h == null, d == null);
            save();
            return;
        }
        if (h.getLocation().distanceSquared(loc) > 0.01) h.teleport(loc);
        h.setVelocity(new Vector(0, 0, 0));
    }

    // ------------------------------------------------------------------ damage tracking

    private boolean isHitbox(Entity e) {
        return e instanceof Slime && e.getPersistentDataContainer().has(eventKey, PersistentDataType.BYTE);
    }

    /** The axe can't be killed: every damage is cancelled, but hits from players are counted. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onHitboxDamage(EntityDamageEvent e) {
        if (!isHitbox(e.getEntity())) return;
        boolean alreadyCancelled = e.isCancelled();
        e.setCancelled(true);
        if (alreadyCancelled || !active) return;
        if (!(e instanceof EntityDamageByEntityEvent byEntity)) return;
        EntityDamageEvent.DamageCause cause = e.getCause();
        if (cause != EntityDamageEvent.DamageCause.ENTITY_ATTACK
                && cause != EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK
                && cause != EntityDamageEvent.DamageCause.PROJECTILE) return; // only real hits count

        Player attacker = null;
        Entity damager = byEntity.getDamager();
        if (damager instanceof Player p) {
            attacker = p;
        } else if (damager instanceof Projectile pr && pr.getShooter() instanceof Player p2) {
            attacker = p2;
        }
        if (attacker == null) return;

        double dealt = byEntity.getFinalDamage();
        if (dealt <= 0) return;
        double total = damage.merge(attacker.getUniqueId(), dealt, Double::sum);

        Location at = e.getEntity().getLocation().add(0, hitboxHeight() / 2.0, 0);
        at.getWorld().spawnParticle(Particle.DAMAGE_INDICATOR, at, 6, 0.6, 0.6, 0.6, 0.1);
        attacker.sendActionBar(plugin.msg("event-hit", Map.of(
                "damage", String.format(Locale.ROOT, "%.1f", dealt),
                "total", String.format(Locale.ROOT, "%.1f", total))));
    }

    @EventHandler
    public void onSplit(SlimeSplitEvent e) {
        if (isHitbox(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler
    public void onJoinEvent(PlayerJoinEvent e) {
        onJoin(e.getPlayer());
    }

    // ------------------------------------------------------------------ boss bar helpers

    private String fmt(double v) {
        return v == Math.floor(v) ? String.valueOf((long) v) : String.format(Locale.ROOT, "%.1f", v);
    }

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
        return Map.of("x", fmt(x), "y", fmt(y_), "z", fmt(z), "world", world, "dimension", dimension());
    }

    private float progress() {
        long rem = Math.max(0L, endMillis - System.currentTimeMillis());
        return Math.max(0f, Math.min(1f, (float) rem / (float) totalMillis));
    }

    private Component title() {
        long rem = Math.max(0L, endMillis - System.currentTimeMillis());
        long secs = (rem + 999) / 1000;
        String s = plugin.getConfig().getString("event.bossbar-title", "Deflection axe, {x}, {y}, {z} {dimension} {time}")
                .replace("{x}", fmt(x))
                .replace("{y}", fmt(y_))
                .replace("{z}", fmt(z))
                .replace("{world}", world)
                .replace("{dimension}", dimension())
                .replace("{time}", String.format(Locale.ROOT, "%d:%02d", secs / 60, secs % 60));
        return Component.text(s, NamedTextColor.AQUA);
    }

    private BossBar.Color barColor() {
        try {
            return BossBar.Color.valueOf(plugin.getConfig().getString("event.bossbar-color", "BLUE").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return BossBar.Color.BLUE;
        }
    }
}
