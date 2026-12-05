package dev.arcsmp.polaritysteal;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Keyed;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class PolaritySteal extends JavaPlugin implements Listener, TabExecutor {

    private static final int MAX = 10;
    private static final String BAN_REASON = "You have exceeded the limit of negative polarity points";

    private NamespacedKey levelKey;
    private NamespacedKey itemKey;
    private final Set<NamespacedKey> recipeKeys = new HashSet<>();

    private final List<PotionEffectType> positive = new ArrayList<>();
    private final List<PotionEffectType> negative = new ArrayList<>();
    private final Set<PotionEffectType> managed = new HashSet<>();
    private boolean loseOnAnyDeath;
    private int amplifier;
    private int reviveLevel;

    // players banned by this plugin (uuid -> name), the only ones a Revival Magnet can bring back
    private File revivableFile;
    private YamlConfiguration revivable;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        levelKey = new NamespacedKey(this, "polarity");
        itemKey = new NamespacedKey(this, "item");
        revivableFile = new File(getDataFolder(), "revivable.yml");
        revivable = YamlConfiguration.loadConfiguration(revivableFile);
        loadSettings();
        registerRecipes();

        getServer().getPluginManager().registerEvents(this, this);
        var cmd = getCommand("polarity");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }

        getServer().getScheduler().runTaskTimer(this, () -> {
            for (Player p : getServer().getOnlinePlayers()) applyEffects(p);
        }, 100L, 100L);
    }

    @Override
    public void onDisable() {
        for (Player p : getServer().getOnlinePlayers()) clearManaged(p);
        for (NamespacedKey k : recipeKeys) Bukkit.removeRecipe(k);
    }

    private void loadSettings() {
        reloadConfig();
        loseOnAnyDeath = getConfig().getBoolean("lose-point-on-any-death", true);
        amplifier = Math.max(0, getConfig().getInt("effect-amplifier", 0));
        reviveLevel = Math.max(-MAX, Math.min(MAX, getConfig().getInt("revive-level", 0)));
        positive.clear();
        negative.clear();
        managed.clear();
        readEffects("positive", positive);
        readEffects("negative", negative);
        managed.addAll(positive);
        managed.addAll(negative);
    }

    private void readEffects(String path, List<PotionEffectType> out) {
        for (String raw : getConfig().getStringList(path)) {
            NamespacedKey k = NamespacedKey.fromString(raw.toLowerCase());
            PotionEffectType type = k == null ? null : Registry.EFFECT.get(k);
            if (type == null) {
                getLogger().warning("Unknown effect '" + raw + "' in " + path + " - skipped.");
            } else if (!out.contains(type)) {
                out.add(type);
            }
        }
    }

    // ---------- Custom items & recipes ----------

    public ItemStack polarityPoint(int amount) {
        ItemStack it = new ItemStack(Material.NETHER_STAR, amount);
        ItemMeta m = it.getItemMeta();
        m.displayName(Component.text("Polarity Point", NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false));
        m.lore(List.of(
                Component.text("Right-click to gain +1 polarity.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)));
        m.setEnchantmentGlintOverride(true);
        m.setItemModel(new NamespacedKey(this, "polarity_point")); // resource pack texture
        m.getPersistentDataContainer().set(itemKey, PersistentDataType.STRING, "polarity_point");
        it.setItemMeta(m);
        return it;
    }

    public ItemStack revivalMagnet(int amount) {
        ItemStack it = new ItemStack(Material.RECOVERY_COMPASS, amount);
        ItemMeta m = it.getItemMeta();
        m.displayName(Component.text("Revival Magnet", NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false));
        m.lore(List.of(
                Component.text("Hold it and use /polarity revive <player>", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("to bring back a banned player.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)));
        m.setEnchantmentGlintOverride(true);
        m.setItemModel(new NamespacedKey(this, "revival_magnet")); // resource pack texture
        m.getPersistentDataContainer().set(itemKey, PersistentDataType.STRING, "revival_magnet");
        it.setItemMeta(m);
        return it;
    }

    private boolean isItem(ItemStack it, String id) {
        if (it == null || !it.hasItemMeta()) return false;
        String v = it.getItemMeta().getPersistentDataContainer().get(itemKey, PersistentDataType.STRING);
        return id.equals(v);
    }

    private boolean isCustom(ItemStack it) {
        return it != null && it.hasItemMeta()
                && it.getItemMeta().getPersistentDataContainer().has(itemKey, PersistentDataType.STRING);
    }

    private void registerRecipes() {
        // Polarity Point:
        //  G D G
        //  A E A
        //  G D G      G=Gold Ingot, D=Diamond, A=Amethyst Shard, E=Ender Pearl
        NamespacedKey pk = new NamespacedKey(this, "polarity_point");
        ShapedRecipe pr = new ShapedRecipe(pk, polarityPoint(1));
        pr.shape("GDG", "AEA", "GDG");
        pr.setIngredient('G', Material.GOLD_INGOT);
        pr.setIngredient('D', Material.DIAMOND);
        pr.setIngredient('A', Material.AMETHYST_SHARD);
        pr.setIngredient('E', Material.ENDER_PEARL);
        Bukkit.removeRecipe(pk);
        Bukkit.addRecipe(pr);
        recipeKeys.add(pk);

        // Revival Magnet:
        //  I P I
        //  P T P
        //  I P I      I=Iron Block, P=Polarity Point, T=Totem of Undying
        NamespacedKey mk = new NamespacedKey(this, "revival_magnet");
        ShapedRecipe mr = new ShapedRecipe(mk, revivalMagnet(1));
        mr.shape("IPI", "PTP", "IPI");
        mr.setIngredient('I', Material.IRON_BLOCK);
        mr.setIngredient('P', new RecipeChoice.ExactChoice(polarityPoint(1)));
        mr.setIngredient('T', Material.TOTEM_OF_UNDYING);
        Bukkit.removeRecipe(mk);
        Bukkit.addRecipe(mr);
        recipeKeys.add(mk);
    }

    /** Stops custom items being used as ingredients in vanilla recipes (e.g. Polarity Point -> Beacon). */
    @EventHandler
    public void onPrepareCraft(PrepareItemCraftEvent e) {
        var recipe = e.getRecipe();
        if (recipe == null) return;
        if (recipe instanceof Keyed k && recipeKeys.contains(k.getKey())) return;
        for (ItemStack it : e.getInventory().getMatrix()) {
            if (isCustom(it)) {
                e.getInventory().setResult(null);
                return;
            }
        }
    }

    @EventHandler
    public void onUse(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        ItemStack held = e.getItem();
        if (!isCustom(held)) return;

        if (isItem(held, "polarity_point")) {
            e.setCancelled(true);
            Player p = e.getPlayer();
            int lvl = getLevel(p);
            if (lvl >= MAX) {
                p.sendMessage(Component.text("You are already at +10. The Polarity Point was not used.", NamedTextColor.RED));
                return;
            }
            held.subtract(1);
            setLevel(p, lvl + 1);
            p.sendMessage(Component.text("You absorbed a Polarity Point. Polarity: "
                    + format(lvl) + " -> " + format(lvl + 1), NamedTextColor.GREEN));
        } else if (isItem(held, "revival_magnet")) {
            e.setCancelled(true);
            e.getPlayer().sendMessage(Component.text("Use /polarity revive <player> while holding this.", NamedTextColor.AQUA));
        }
    }

    // ---------- Polarity data ----------

    public int getLevel(Player p) {
        return p.getPersistentDataContainer().getOrDefault(levelKey, PersistentDataType.INTEGER, 0);
    }

    public void setLevel(Player p, int level) {
        level = Math.max(-MAX, Math.min(MAX, level));
        p.getPersistentDataContainer().set(levelKey, PersistentDataType.INTEGER, level);
        applyEffects(p);
    }

    // ---------- Effects ----------

    private List<PotionEffectType> desiredEffects(int level) {
        if (level > 0) return positive.subList(0, Math.min(level, positive.size()));
        if (level < 0) return negative.subList(0, Math.min(-level, negative.size()));
        return List.of();
    }

    private boolean isOurs(PotionEffect e) {
        return e != null && e.getDuration() == PotionEffect.INFINITE_DURATION;
    }

    private void clearManaged(Player p) {
        for (PotionEffectType t : managed) {
            if (isOurs(p.getPotionEffect(t))) p.removePotionEffect(t);
        }
    }

    public void applyEffects(Player p) {
        List<PotionEffectType> desired = desiredEffects(getLevel(p));
        for (PotionEffectType t : managed) {
            if (!desired.contains(t) && isOurs(p.getPotionEffect(t))) p.removePotionEffect(t);
        }
        for (PotionEffectType t : desired) {
            PotionEffect cur = p.getPotionEffect(t);
            if (!isOurs(cur) || cur.getAmplifier() != amplifier) {
                p.addPotionEffect(new PotionEffect(t, PotionEffect.INFINITE_DURATION, amplifier, true, false, true));
            }
        }
    }

    // ---------- Events ----------

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        applyEffects(e.getPlayer());
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        getServer().getScheduler().runTask(this, () -> applyEffects(p));
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Player victim = e.getEntity();
        Player killer = victim.getKiller();
        boolean pvp = killer != null && !killer.equals(victim);
        boolean victimWasAtLimit = getLevel(victim) <= -MAX;

        if (pvp) {
            if (getLevel(killer) >= MAX) {
                // Already at +10: the point can't be absorbed, so it is handed over as an item.
                giveItems(killer, polarityPoint(1));
                killer.sendMessage(Component.text("You killed " + victim.getName() + " while at +10. "
                        + "You received a Polarity Point item instead.", NamedTextColor.GOLD));
            } else {
                change(killer, +1, "You killed " + victim.getName() + ".");
            }
        }

        // Killed by a player while already at -10 -> ban.
        if (pvp && victimWasAtLimit) {
            banForLimit(victim);
            return;
        }

        if (pvp || loseOnAnyDeath) {
            change(victim, -1, "You died.");
        }
    }

    private void banForLimit(Player victim) {
        setLevel(victim, reviveLevel); // they come back fresh when revived
        revivable.set(victim.getUniqueId().toString(), victim.getName());
        saveRevivable();
        Bukkit.broadcast(Component.text(victim.getName() + " exceeded the limit of negative polarity points and was banished.",
                NamedTextColor.DARK_RED));
        String name = victim.getName();
        getServer().getScheduler().runTask(this, () ->
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "ban " + name + " " + BAN_REASON));
    }

    private void saveRevivable() {
        try {
            revivable.save(revivableFile);
        } catch (IOException ex) {
            getLogger().warning("Could not save revivable.yml: " + ex.getMessage());
        }
    }

    private void change(Player p, int delta, String reason) {
        int before = getLevel(p);
        int after = Math.max(-MAX, Math.min(MAX, before + delta));
        if (after == before) {
            p.sendMessage(Component.text(reason + " Polarity stays at " + format(after) + " (limit).", NamedTextColor.GRAY));
            return;
        }
        setLevel(p, after);
        p.sendMessage(Component.text(reason + " Polarity: " + format(before) + " -> " + format(after),
                after > before ? NamedTextColor.GREEN : NamedTextColor.RED));
    }

    private static String format(int level) {
        return level > 0 ? "+" + level : String.valueOf(level);
    }

    // ---------- Commands ----------

    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        if (a.length == 0) {
            if (s instanceof Player p) show(s, p);
            else s.sendMessage("Usage: /polarity <player>");
            return true;
        }

        String sub = a[0].toLowerCase();
        if ((sub.equals("reload") || sub.equals("set") || sub.equals("reset") || sub.equals("give")) && !s.hasPermission("polaritysteal.admin")) {
            s.sendMessage(Component.text("No permission.", NamedTextColor.RED));
            return true;
        }

        switch (sub) {
            case "withdraw" -> withdraw(s, a);
            case "recipe" -> recipe(s, a);
            case "give" -> {
                // /polarity give <point|magnet> [amount] [player]
                if (a.length < 2) return usage(s, "/polarity give <point|magnet> [amount] [player]");
                Player t = a.length >= 4 ? getServer().getPlayerExact(a[3]) : (s instanceof Player pl ? pl : null);
                if (t == null) return notFound(s);
                int n = 1;
                if (a.length >= 3) {
                    try { n = Math.max(1, Math.min(64, Integer.parseInt(a[2]))); } catch (NumberFormatException ex) { n = 1; }
                }
                if (a[1].equalsIgnoreCase("point")) giveItems(t, polarityPoint(n));
                else if (a[1].equalsIgnoreCase("magnet")) giveItems(t, revivalMagnet(n));
                else return usage(s, "/polarity give <point|magnet> [amount] [player]");
                s.sendMessage(Component.text("Gave " + n + " " + a[1].toLowerCase() + " to " + t.getName() + ".", NamedTextColor.GREEN));
            }
            case "revive" -> revive(s, a);
            case "reload" -> {
                loadSettings();
                getServer().getOnlinePlayers().forEach(this::applyEffects);
                s.sendMessage(Component.text("PolaritySteal reloaded.", NamedTextColor.GREEN));
            }
            case "set" -> {
                if (a.length < 3) return usage(s, "/polarity set <player> <-10..10>");
                Player t = getServer().getPlayerExact(a[1]);
                if (t == null) return notFound(s);
                try {
                    int v = Integer.parseInt(a[2].replace("+", ""));
                    if (v < -MAX || v > MAX) throw new NumberFormatException();
                    setLevel(t, v);
                    s.sendMessage(Component.text(t.getName() + " is now " + format(v) + ".", NamedTextColor.GREEN));
                } catch (NumberFormatException ex) {
                    s.sendMessage(Component.text("Level must be a whole number from -10 to 10.", NamedTextColor.RED));
                }
            }
            case "reset" -> {
                if (a.length < 2) return usage(s, "/polarity reset <player>");
                Player t = getServer().getPlayerExact(a[1]);
                if (t == null) return notFound(s);
                setLevel(t, 0);
                s.sendMessage(Component.text(t.getName() + " reset to 0.", NamedTextColor.GREEN));
            }
            default -> {
                Player t = getServer().getPlayerExact(a[0]);
                if (t == null) return notFound(s);
                if (!t.equals(s) && !s.hasPermission("polaritysteal.view.others")) {
                    s.sendMessage(Component.text("No permission.", NamedTextColor.RED));
                    return true;
                }
                show(s, t);
            }
        }
        return true;
    }

    private void withdraw(CommandSender s, String[] a) {
        if (!(s instanceof Player p)) {
            s.sendMessage("Players only.");
            return;
        }
        if (a.length < 2) {
            usage(s, "/polarity withdraw <amount>");
            return;
        }
        int amount;
        try {
            amount = Integer.parseInt(a[1]);
        } catch (NumberFormatException ex) {
            amount = 0;
        }
        if (amount < 1) {
            p.sendMessage(Component.text("Amount must be a whole number of 1 or more.", NamedTextColor.RED));
            return;
        }
        int lvl = getLevel(p);
        if (lvl - amount < -MAX) {
            p.sendMessage(Component.text("You can't withdraw " + amount + ". That would drop you below -10. "
                    + "The most you can withdraw right now is " + (lvl + MAX) + ".", NamedTextColor.RED));
            return;
        }

        setLevel(p, lvl - amount);
        int left = amount;
        while (left > 0) {
            int stack = Math.min(left, 64);
            giveItems(p, polarityPoint(stack));
            left -= stack;
        }
        p.sendMessage(Component.text("You withdrew " + amount + " Polarity Point" + (amount == 1 ? "" : "s")
                + ". Polarity: " + format(lvl) + " -> " + format(lvl - amount), NamedTextColor.GOLD));
    }

    // ---------- Recipe viewer (crafting-table style GUI) ----------

    private static final class RecipeHolder implements InventoryHolder {
        private Inventory inv;

        @Override
        public Inventory getInventory() {
            return inv;
        }
    }

    private void recipe(CommandSender s, String[] a) {
        if (!(s instanceof Player p)) {
            s.sendMessage("Players only.");
            return;
        }
        String q = a.length < 2 ? "" : String.join(" ", java.util.Arrays.copyOfRange(a, 1, a.length)).toLowerCase();
        ItemStack[] grid;
        ItemStack result;
        String title;
        if (q.contains("point") || q.contains("polarity")) {
            title = "Polarity Point Recipe";
            result = polarityPoint(1);
            ItemStack g = new ItemStack(Material.GOLD_INGOT);
            ItemStack d = new ItemStack(Material.DIAMOND);
            ItemStack am = new ItemStack(Material.AMETHYST_SHARD);
            ItemStack e = new ItemStack(Material.ENDER_PEARL);
            grid = new ItemStack[]{g, d, g.clone(), am, e, am.clone(), g.clone(), d.clone(), g.clone()};
        } else if (q.contains("magnet") || q.contains("revival")) {
            title = "Revival Magnet Recipe";
            result = revivalMagnet(1);
            ItemStack i = new ItemStack(Material.IRON_BLOCK);
            ItemStack pp = polarityPoint(1);
            ItemStack t = new ItemStack(Material.TOTEM_OF_UNDYING);
            grid = new ItemStack[]{i, pp, i.clone(), pp.clone(), t, pp.clone(), i.clone(), pp.clone(), i.clone()};
        } else {
            usage(s, "/polarity recipe <Polarity Point | Revival Magnet>");
            return;
        }

        RecipeHolder holder = new RecipeHolder();
        Inventory inv = Bukkit.createInventory(holder, 27, Component.text(title));
        holder.inv = inv;

        ItemStack pane = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta pm = pane.getItemMeta();
        pm.displayName(Component.text(" "));
        pane.setItemMeta(pm);
        for (int i = 0; i < 27; i++) inv.setItem(i, pane);

        int[] slots = {1, 2, 3, 10, 11, 12, 19, 20, 21}; // 3x3 crafting grid
        for (int i = 0; i < 9; i++) inv.setItem(slots[i], grid[i]);

        ItemStack arrow = new ItemStack(Material.ARROW);
        ItemMeta am = arrow.getItemMeta();
        am.displayName(Component.text("Crafts into", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        arrow.setItemMeta(am);
        inv.setItem(13, arrow);
        inv.setItem(15, result);

        p.openInventory(inv);
    }

    @EventHandler
    public void onRecipeClick(InventoryClickEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof RecipeHolder) e.setCancelled(true);
    }

    @EventHandler
    public void onRecipeDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof RecipeHolder) e.setCancelled(true);
    }

    /** Adds items to the inventory; anything that doesn't fit drops at the player's feet. */
    private void giveItems(Player p, ItemStack item) {
        Map<Integer, ItemStack> over = p.getInventory().addItem(item);
        for (ItemStack rest : over.values()) p.getWorld().dropItemNaturally(p.getLocation(), rest);
    }

    private void revive(CommandSender s, String[] a) {
        if (!(s instanceof Player p)) {
            s.sendMessage("Players only.");
            return;
        }
        if (a.length < 2) {
            usage(s, "/polarity revive <player>");
            return;
        }
        ItemStack held = p.getInventory().getItemInMainHand();
        if (!isItem(held, "revival_magnet")) {
            p.sendMessage(Component.text("You must hold a Revival Magnet in your main hand.", NamedTextColor.RED));
            return;
        }

        ConfigurationSection sec = revivable;
        String foundKey = null;
        String foundName = null;
        for (String key : sec.getKeys(false)) {
            String name = sec.getString(key);
            if (name != null && name.equalsIgnoreCase(a[1])) {
                foundKey = key;
                foundName = name;
                break;
            }
        }
        if (foundKey == null) {
            p.sendMessage(Component.text(a[1] + " is not banished by polarity and can't be revived with this.", NamedTextColor.RED));
            return;
        }

        held.subtract(1);
        revivable.set(foundKey, null);
        saveRevivable();
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pardon " + foundName);
        Bukkit.broadcast(Component.text(foundName + " has been revived by " + p.getName() + "!", NamedTextColor.AQUA));
    }

    private void show(CommandSender to, Player p) {
        int lvl = getLevel(p);
        to.sendMessage(Component.text(p.getName() + "'s polarity: " + format(lvl)
                        + " (" + desiredEffects(lvl).size() + " effects)",
                lvl > 0 ? NamedTextColor.GREEN : lvl < 0 ? NamedTextColor.RED : NamedTextColor.YELLOW));
    }

    private boolean usage(CommandSender s, String u) {
        s.sendMessage(Component.text("Usage: " + u, NamedTextColor.RED));
        return true;
    }

    private boolean notFound(CommandSender s) {
        s.sendMessage(Component.text("Player not found (must be online).", NamedTextColor.RED));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String l, String[] a) {
        List<String> out = new ArrayList<>();
        boolean admin = s.hasPermission("polaritysteal.admin");
        if (a.length == 1) {
            out.addAll(List.of("withdraw", "revive", "recipe"));
            if (admin) out.addAll(List.of("set", "reset", "reload", "give"));
            getServer().getOnlinePlayers().forEach(p -> out.add(p.getName()));
        } else if (a.length == 2) {
            String sub = a[0].toLowerCase();
            if (sub.equals("recipe")) {
                out.addAll(List.of("Polarity", "Revival"));
            } else if (sub.equals("revive")) {
                for (String key : revivable.getKeys(false)) {
                    String n = revivable.getString(key);
                    if (n != null) out.add(n);
                }
            } else if (admin && sub.equals("give")) {
                out.addAll(List.of("point", "magnet"));
            } else if (admin && (sub.equals("set") || sub.equals("reset"))) {
                getServer().getOnlinePlayers().forEach(p -> out.add(p.getName()));
            }
        }
        if (a.length == 3 && a[0].equalsIgnoreCase("recipe")) {
            out.add(a[1].toLowerCase().startsWith("rev") ? "Magnet" : "Point");
        }
        String prefix = a[a.length - 1].toLowerCase();
        out.removeIf(x -> !x.toLowerCase().startsWith(prefix));
        return out;
    }
}
