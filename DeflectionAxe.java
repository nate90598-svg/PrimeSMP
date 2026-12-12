package com.customswords;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlotGroup;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.components.UseCooldownComponent;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Deflection Axe. Activate with the swap-hands key (F) while holding it. While active, every hit
 * on you does 0 damage and the damage is sent back to whoever hit you.
 */
class DeflectionAxe implements Listener {

    private final CustomSwords plugin;
    private final NamespacedKey kindKey;
    private final NamespacedKey cooldownGroup;
    /** Active deflections: player uuid -> expiry millis. */
    private final Map<UUID, Long> active = new HashMap<>();
    private boolean reflecting = false;

    DeflectionAxe(CustomSwords plugin) {
        this.plugin = plugin;
        this.kindKey = new NamespacedKey(plugin, "item_kind");
        this.cooldownGroup = new NamespacedKey(plugin, "deflection_axe_cooldown");
        // particle ring + expiry check
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 4L, 4L);
    }

    private double cfg(String key, double def) {
        return plugin.getConfig().getDouble("axe." + key, def);
    }

    ItemStack createAxe() {
        ItemStack item = new ItemStack(Material.NETHERITE_AXE);
        ItemMeta meta = item.getItemMeta();

        String name = plugin.getConfig().getString("axe.display-name", "Deflection Axe");
        meta.displayName(Component.text(name, NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false));
        meta.setUnbreakable(true);

        List<Component> lore = new ArrayList<>();
        for (String line : plugin.getConfig().getStringList("axe.lore")) {
            lore.add(LegacyComponentSerializer.legacyAmpersand().deserialize(line)
                    .decoration(TextDecoration.ITALIC, false));
        }
        if (!lore.isEmpty()) meta.lore(lore);

        meta.addAttributeModifier(Attribute.ATTACK_DAMAGE, new AttributeModifier(
                new NamespacedKey(plugin, "damage_deflection"), cfg("damage", 10.0) - 1.0,
                AttributeModifier.Operation.ADD_NUMBER, EquipmentSlotGroup.MAINHAND));
        meta.addAttributeModifier(Attribute.ATTACK_SPEED, new AttributeModifier(
                new NamespacedKey(plugin, "speed_deflection"), cfg("attack-speed", 1.0) - 4.0,
                AttributeModifier.Operation.ADD_NUMBER, EquipmentSlotGroup.MAINHAND));

        UseCooldownComponent uc = meta.getUseCooldown();
        uc.setCooldownSeconds(Math.max(0.1f, (float) cfg("cooldown", 45)));
        uc.setCooldownGroup(cooldownGroup);
        meta.setUseCooldown(uc);

        meta.getPersistentDataContainer().set(kindKey, PersistentDataType.STRING, "deflection");
        item.setItemMeta(meta);
        return item;
    }

    boolean isAxe(ItemStack item) {
        if (item == null || item.getType() != Material.NETHERITE_AXE || !item.hasItemMeta()) return false;
        return "deflection".equals(item.getItemMeta().getPersistentDataContainer()
                .get(kindKey, PersistentDataType.STRING));
    }

    void activate(Player p, ItemStack item) {
        if (plugin.onCooldown(p, item)) return;

        long now = System.currentTimeMillis();
        active.put(p.getUniqueId(), now + (long) (cfg("duration", 8) * 1000));
        int cd = (int) Math.round(cfg("cooldown", 45) * 20);
        if (cd > 0) p.setCooldown(item, cd);

        plugin.playSound(p.getLocation(), Sound.ENTITY_IRON_GOLEM_DAMAGE, 1.2f, 1f);
        p.sendActionBar(plugin.msg("axe-active"));
    }

    private void tick() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<UUID, Long>> it = active.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Long> e = it.next();
            Player p = Bukkit.getPlayer(e.getKey());
            if (p == null || !p.isOnline()) {
                it.remove();
                continue;
            }
            if (now >= e.getValue()) {
                it.remove();
                p.sendActionBar(plugin.msg("axe-ended"));
                continue;
            }
            Location c = p.getLocation().add(0, 1, 0);
            for (int i = 0; i < 8; i++) {
                double a = (Math.PI * 2 / 8) * i + (now / 200.0);
                p.getWorld().spawnParticle(Particle.END_ROD, c.clone().add(Math.cos(a) * 0.9, 0, Math.sin(a) * 0.9),
                        1, 0, 0, 0, 0);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (reflecting) return;
        if (!(e.getEntity() instanceof Player wielder)) return;
        Long expiry = active.get(wielder.getUniqueId());
        if (expiry == null) return;
        if (System.currentTimeMillis() >= expiry) {
            active.remove(wielder.getUniqueId());
            return;
        }

        double amount = e.getFinalDamage();
        e.setCancelled(true); // the hit does 0 damage to the wielder

        LivingEntity attacker = null;
        Entity damager = e.getDamager();
        if (damager instanceof LivingEntity le) {
            attacker = le;
        } else if (damager instanceof Projectile pr && pr.getShooter() instanceof LivingEntity le2) {
            attacker = le2;
        }

        plugin.playSound(wielder.getLocation(), Sound.ITEM_SHIELD_BLOCK, 1.2f, 1f);
        wielder.getWorld().spawnParticle(Particle.CRIT, wielder.getLocation().add(0, 1, 0), 12, 0.4, 0.5, 0.4, 0.1);

        if (attacker != null && !attacker.equals(wielder) && amount > 0) {
            reflecting = true;
            try {
                plugin.trueDamage(wielder, attacker, amount); // deflected back at them
            } finally {
                reflecting = false;
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        active.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        active.remove(e.getEntity().getUniqueId());
    }
}
