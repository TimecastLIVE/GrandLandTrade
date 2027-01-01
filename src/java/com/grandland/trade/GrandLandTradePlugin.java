package com.grandland.trade;

import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.ComponentBuilder;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class GrandLandTradePlugin extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private static final int[] LEFT_SLOTS = {
        0, 1, 2, 3,
        9, 10, 11, 12,
        18, 19, 20, 21,
        27, 28, 29, 30
    };
    private static final int[] RIGHT_SLOTS = {
        5, 6, 7, 8,
        14, 15, 16, 17,
        23, 24, 25, 26,
        32, 33, 34, 35
    };
    private static final int[] DIVIDER_SLOTS = { 4, 13, 22, 31 };
    private static final int[] PARTNER_CASH_SLOTS = { 41, 42, 43, 44 };
    private static final int[] YOUR_READY_SLOTS = { 46, 47, 48 };
    private static final int[] PARTNER_READY_SLOTS = { 50, 51, 52 };

    private static final Set<Integer> LEFT_SLOT_SET = toSet(LEFT_SLOTS);
    private static final DecimalFormat MONEY_FMT = new DecimalFormat("#,##0.##");

    private Economy economy;
    private double maxDistance = 20.0;
    private long requestTimeoutMs = 30_000L;
    private int countdownSeconds = 3;
    private boolean shiftRightClick = true;
    private String currency = "\u26C3";
    private Set<String> blockedWorlds = new HashSet<>();
    private File tradesLogFile;

    private final Map<UUID, TradeRequest> pendingByTarget = new ConcurrentHashMap<>();
    private final Map<UUID, TradeSession> activeSessions = new ConcurrentHashMap<>();
    private final Set<UUID> tradesDisabled = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> lastShiftClickAt = new ConcurrentHashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();
        this.tradesLogFile = new File(getDataFolder(), "trades.jsonl");

        if (!setupEconomy()) {
            getLogger().severe("Vault Economy provider not found! Disabling GrandLandTrade.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("trade") != null) {
            getCommand("trade").setExecutor(this);
            getCommand("trade").setTabCompleter(this);
        }

        getLogger().info("GrandLandTrade v" + getDescription().getVersion()
            + " enabled (range=" + maxDistance + "m, 0% tax, countdown=" + countdownSeconds + "s).");
    }

    @Override
    public void onDisable() {
        for (TradeSession session : new ArrayList<>(activeSessions.values())) {
            cancelTrade(session, "&eServer reloading/stopping — trade cancelled safely.");
        }
        activeSessions.clear();
        pendingByTarget.clear();
    }

    private void loadSettings() {
        reloadConfig();
        this.maxDistance = Math.max(2.0, getConfig().getDouble("max-distance", 20.0));
        this.requestTimeoutMs = Math.max(10L, getConfig().getLong("request-timeout-seconds", 30L)) * 1000L;
        this.countdownSeconds = Math.max(1, Math.min(10, getConfig().getInt("countdown-seconds", 3)));
        this.shiftRightClick = getConfig().getBoolean("shift-right-click", true);
        this.currency = getConfig().getString("currency-symbol", "\u26C3");
        Set<String> bw = new HashSet<>();
        for (String w : getConfig().getStringList("blocked-worlds")) {
            if (w != null && !w.isBlank()) bw.add(w.trim().toLowerCase(Locale.ROOT));
        }
        this.blockedWorlds = bw;
    }

    private boolean setupEconomy() {
        if (getServer().getPluginManager().getPlugin("Vault") == null) return false;
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) return false;
        this.economy = rsp.getProvider();
        return this.economy != null;
    }

    // ==================== Commands ====================

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("grandlandtrade.admin")) {
                sender.sendMessage(color("&cNo permission."));
                return true;
            }
            loadSettings();
            sender.sendMessage(color("&8[&aTrade&8] &aReloaded config (max-distance=" + maxDistance + "m)."));
            return true;
        }

        if (!(sender instanceof Player player)) {
            sender.sendMessage("Players only. Use /trade reload from console.");
            return true;
        }

        if (!player.hasPermission("grandlandtrade.use") && !player.hasPermission("grandlandtrade.admin")) {
            player.sendMessage(color("&cYou don't have permission to use Safe Trading."));
            return true;
        }

        if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
            player.sendMessage(color("&8&m-----------------------------------------------------"));
            player.sendMessage(color("&a&lGrand Land Safe Trade &7(0% tax \u2022 max " + (int) maxDistance + " blocks)"));
            player.sendMessage(color("&7\u2022 &e/trade <player> &7\u2014 Send a Safe Trade request (or Shift+Right-Click)"));
            player.sendMessage(color("&7\u2022 &e/trade accept [player] &7\u2014 Accept an incoming request"));
            player.sendMessage(color("&7\u2022 &e/trade decline [player] &7\u2014 Decline an incoming request"));
            player.sendMessage(color("&7\u2022 &e/trade toggle &7\u2014 Turn incoming trade requests ON/OFF"));
            player.sendMessage(color("&7\u2022 &e/tc <message> &7\u2014 Post in Trade Chat (synced with Discord)"));
            player.sendMessage(color("&8&m-----------------------------------------------------"));
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("toggle")) {
            if (tradesDisabled.remove(player.getUniqueId())) {
                player.sendMessage(color("&8[&aTrade&8] &aIncoming trade requests turned &aON&7."));
            } else {
                tradesDisabled.add(player.getUniqueId());
                player.sendMessage(color("&8[&aTrade&8] &eIncoming trade requests turned &cOFF&7."));
            }
            return true;
        }

        if (sub.equals("accept")) {
            handleAccept(player, args.length >= 2 ? args[1] : null);
            return true;
        }

        if (sub.equals("decline") || sub.equals("deny")) {
            handleDecline(player, args.length >= 2 ? args[1] : null);
            return true;
        }

        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            target = Bukkit.getPlayer(args[0]);
        }
        if (target == null || !target.isOnline()) {
            player.sendMessage(color("&8[&aTrade&8] &cPlayer &e" + args[0] + " &cis not online."));
            return true;
        }

        handleRequest(player, target);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            String pre = args[0].toLowerCase(Locale.ROOT);
            List<String> out = new ArrayList<>();
            for (String s : Arrays.asList("accept", "decline", "toggle", "help")) {
                if (s.startsWith(pre)) out.add(s);
            }
            if (sender.hasPermission("grandlandtrade.admin") && "reload".startsWith(pre)) {
                out.add("reload");
            }
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (sender instanceof Player sp && sp.getUniqueId().equals(p.getUniqueId())) continue;
                if (p.getName().toLowerCase(Locale.ROOT).startsWith(pre)) {
                    out.add(p.getName());
                }
            }
            return out;
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("accept") || args[0].equalsIgnoreCase("decline"))) {
            String pre = args[1].toLowerCase(Locale.ROOT);
            List<String> out = new ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase(Locale.ROOT).startsWith(pre)) out.add(p.getName());
            }
            return out;
        }
        return Collections.emptyList();
    }

    // ==================== Shift + Right-Click ====================

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onPlayerInteractEntity(PlayerInteractEntityEvent event) {
        if (!shiftRightClick) return;
        if (event.getHand() != EquipmentSlot.HAND) return;
        Player player = event.getPlayer();
        if (!player.isSneaking()) return;
        if (!(event.getRightClicked() instanceof Player target)) return;
        if (player.getUniqueId().equals(target.getUniqueId())) return;
        if (!player.hasPermission("grandlandtrade.use") && !player.hasPermission("grandlandtrade.admin")) return;

        long now = System.currentTimeMillis();
        long prev = lastShiftClickAt.getOrDefault(player.getUniqueId(), 0L);
        if (now - prev < 2000L) return;
        lastShiftClickAt.put(player.getUniqueId(), now);

        event.setCancelled(true);
        handleRequest(player, target);
    }

    // ==================== Request / Accept / Decline ====================

    private String validatePair(Player a, Player b) {
        if (a.getUniqueId().equals(b.getUniqueId())) return "&cYou cannot trade with yourself.";
        if (activeSessions.containsKey(a.getUniqueId())) return "&cYou are already in a trade.";
        if (activeSessions.containsKey(b.getUniqueId())) return "&c" + b.getName() + " is already in a trade.";
        if (isBlockedWorld(a.getWorld().getName()) || isBlockedWorld(b.getWorld().getName())) {
            return "&cSafe Trading is disabled inside Extraction Raid and State Quarry worlds.";
        }
        if (!a.getWorld().getUID().equals(b.getWorld().getUID())) {
            return "&cYou must be in the same world as &e" + b.getName() + "&c to trade.";
        }
        double dist = a.getLocation().distance(b.getLocation());
        if (dist > maxDistance) {
            return "&cYou must be within &e" + (int) maxDistance + " blocks &cof &e" + b.getName() + " &c(currently " + Math.round(dist) + "m).";
        }
        return null;
    }

    private boolean isBlockedWorld(String worldName) {
        if (worldName == null) return false;
        String low = worldName.toLowerCase(Locale.ROOT);
        return low.startsWith("mining_world") || low.startsWith("resource_world") || blockedWorlds.contains(low);
    }

    private void handleRequest(Player sender, Player target) {
        String err = validatePair(sender, target);
        if (err != null) {
            sender.sendMessage(color("&8[&aTrade&8] " + err));
            return;
        }
        if (tradesDisabled.contains(target.getUniqueId())) {
            sender.sendMessage(color("&8[&aTrade&8] &e" + target.getName() + " &chas trade requests turned off."));
            return;
        }

        // If target already sent us a pending request, accept & open immediately!
        TradeRequest incoming = pendingByTarget.get(sender.getUniqueId());
        if (incoming != null && incoming.senderId.equals(target.getUniqueId()) && !incoming.isExpired()) {
            pendingByTarget.remove(sender.getUniqueId());
            openTrade(target, sender);
            return;
        }

        TradeRequest req = new TradeRequest(sender.getUniqueId(), target.getUniqueId(), System.currentTimeMillis() + requestTimeoutMs);
        pendingByTarget.put(target.getUniqueId(), req);

        sender.sendMessage(color("&8[&aTrade&8] &7Sent Safe Trade request to &e" + target.getName() + " &7(expires in " + (requestTimeoutMs / 1000) + "s)."));

        if (target.getName().startsWith(".")) {
            target.sendMessage(color("&8[&aTrade&8] &e" + sender.getName() + " &7wants to trade! Type &a/trade accept " + sender.getName() + " &7or &c/trade decline " + sender.getName() + "&7."));
        } else {
            TextComponent msg = new TextComponent(color("&8[&aTrade&8] &e" + sender.getName() + " &7wants to trade! "));
            TextComponent acceptBtn = new TextComponent(color("&a&l[Accept]"));
            acceptBtn.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/trade accept " + sender.getName()));
            acceptBtn.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new ComponentBuilder(color("&aClick to open Safe Trade with " + sender.getName())).create()));
            TextComponent space = new TextComponent(" ");
            TextComponent declineBtn = new TextComponent(color("&c&l[Decline]"));
            declineBtn.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/trade decline " + sender.getName()));
            declineBtn.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new ComponentBuilder(color("&cClick to decline trade request")).create()));
            msg.addExtra(acceptBtn);
            msg.addExtra(space);
            msg.addExtra(declineBtn);
            target.spigot().sendMessage(msg);
        }
        target.playSound(target.getLocation(), Sound.BLOCK_NOTE_BLOCK_CHIME, 0.8f, 1.3f);
    }

    private void handleAccept(Player target, String senderNameArg) {
        TradeRequest req = pendingByTarget.get(target.getUniqueId());
        if (req == null || req.isExpired()) {
            pendingByTarget.remove(target.getUniqueId());
            target.sendMessage(color("&8[&aTrade&8] &cYou have no pending trade request."));
            return;
        }
        Player sender = Bukkit.getPlayer(req.senderId);
        if (sender == null || !sender.isOnline()) {
            pendingByTarget.remove(target.getUniqueId());
            target.sendMessage(color("&8[&aTrade&8] &cThat player is no longer online."));
            return;
        }
        if (senderNameArg != null && !sender.getName().equalsIgnoreCase(senderNameArg)) {
            target.sendMessage(color("&8[&aTrade&8] &cNo pending request from &e" + senderNameArg + "&c."));
            return;
        }
        String err = validatePair(sender, target);
        if (err != null) {
            pendingByTarget.remove(target.getUniqueId());
            target.sendMessage(color("&8[&aTrade&8] " + err));
            return;
        }
        pendingByTarget.remove(target.getUniqueId());
        openTrade(sender, target);
    }

    private void handleDecline(Player target, String senderNameArg) {
        TradeRequest req = pendingByTarget.get(target.getUniqueId());
        if (req == null || req.isExpired()) {
            pendingByTarget.remove(target.getUniqueId());
            target.sendMessage(color("&8[&aTrade&8] &cYou have no pending trade request."));
            return;
        }
        Player sender = Bukkit.getPlayer(req.senderId);
        if (sender != null && senderNameArg != null && !sender.getName().equalsIgnoreCase(senderNameArg)) {
            target.sendMessage(color("&8[&aTrade&8] &cNo pending request from &e" + senderNameArg + "&c."));
            return;
        }
        pendingByTarget.remove(target.getUniqueId());
        target.sendMessage(color("&8[&aTrade&8] &7Declined the trade request."));
        if (sender != null && sender.isOnline()) {
            sender.sendMessage(color("&8[&aTrade&8] &e" + target.getName() + " &cdeclined your trade request."));
        }
    }

    // ==================== Trade GUI Session ====================

    private void openTrade(Player pA, Player pB) {
        TradeSession session = new TradeSession(pA.getUniqueId(), pB.getUniqueId());
        TradeView viewA = new TradeView(session, true);
        TradeView viewB = new TradeView(session, false);
        session.invA = Bukkit.createInventory(viewA, 54, color("&8Trade: &e" + pA.getName() + " &8\u21C4 &e" + pB.getName()));
        session.invB = Bukkit.createInventory(viewB, 54, color("&8Trade: &e" + pB.getName() + " &8\u21C4 &e" + pA.getName()));

        activeSessions.put(pA.getUniqueId(), session);
        activeSessions.put(pB.getUniqueId(), session);

        refreshSession(session);
        pA.openInventory(session.invA);
        pB.openInventory(session.invB);
        pA.playSound(pA.getLocation(), Sound.BLOCK_CHEST_OPEN, 0.7f, 1.2f);
        pB.playSound(pB.getLocation(), Sound.BLOCK_CHEST_OPEN, 0.7f, 1.2f);
    }

    private void refreshSession(TradeSession s) {
        if (s.closed) return;
        Player pA = Bukkit.getPlayer(s.idA);
        Player pB = Bukkit.getPlayer(s.idB);
        if (pA == null || pB == null || !pA.isOnline() || !pB.isOnline()) {
            cancelTrade(s, "&ePartner disconnected — trade cancelled safely.");
            return;
        }
        renderSide(s, true, pA, pB, s.invA);
        renderSide(s, false, pB, pA, s.invB);
    }

    private void renderSide(TradeSession s, boolean isA, Player self, Player other, Inventory inv) {
        ItemStack[] selfItems = isA ? s.itemsA : s.itemsB;
        ItemStack[] otherItems = isA ? s.itemsB : s.itemsA;
        double selfCash = isA ? s.cashA : s.cashB;
        double otherCash = isA ? s.cashB : s.cashA;
        boolean selfReady = isA ? s.readyA : s.readyB;
        boolean otherReady = isA ? s.readyB : s.readyA;

        // Left: player's own offered items
        for (int i = 0; i < LEFT_SLOTS.length; i++) {
            inv.setItem(LEFT_SLOTS[i], cloneOrNull(selfItems[i]));
        }
        // Right: partner's offered items (read-only mirror)
        for (int i = 0; i < RIGHT_SLOTS.length; i++) {
            inv.setItem(RIGHT_SLOTS[i], cloneOrNull(otherItems[i]));
        }

        // Divider
        Material divMat = s.countdownLeft > 0
            ? Material.YELLOW_STAINED_GLASS_PANE
            : (selfReady && otherReady ? Material.LIME_STAINED_GLASS_PANE : Material.GRAY_STAINED_GLASS_PANE);
        ItemStack div = namedItem(divMat, " ", Collections.emptyList());
        for (int slot : DIVIDER_SLOTS) inv.setItem(slot, div);

        // Row 4: Cash Offer buttons (36-39)
        double selfBal = economy.getBalance(self);
        inv.setItem(36, cashButton(Material.GOLD_NUGGET, "&e+" + currency + "10 &7/ &c-" + currency + "10", 10, 50, selfCash, selfBal));
        inv.setItem(37, cashButton(Material.GOLD_INGOT, "&e+" + currency + "100 &7/ &c-" + currency + "100", 100, 500, selfCash, selfBal));
        inv.setItem(38, cashButton(Material.GOLD_BLOCK, "&e+" + currency + "1,000 &7/ &c-" + currency + "1,000", 1000, 5000, selfCash, selfBal));
        inv.setItem(39, cashButton(Material.EMERALD_BLOCK, "&a+" + currency + "10,000 &7/ &c-" + currency + "10,000", 10000, 50000, selfCash, selfBal));

        // Slot 40: Summary
        int selfCount = countNonEmpty(selfItems);
        int otherCount = countNonEmpty(otherItems);
        List<String> summaryLore = Arrays.asList(
            "&7Your Offer: &f" + selfCount + " stack(s) &8+ &6" + currency + MONEY_FMT.format(selfCash),
            "&7" + other.getName() + "'s Offer: &f" + otherCount + " stack(s) &8+ &6" + currency + MONEY_FMT.format(otherCash),
            "",
            "&aTax: &f0% &7(direct player trade)",
            "&7Any edit resets both players' Ready!"
        );
        inv.setItem(40, namedItem(Material.PAPER, "&6&lTrade Summary", summaryLore));

        // Partner Cash display (41-44)
        ItemStack partnerCashItem = namedItem(
            otherCash > 0 ? Material.EMERALD : Material.GRAY_STAINED_GLASS_PANE,
            otherCash > 0 ? "&a" + other.getName() + " offers &6" + currency + MONEY_FMT.format(otherCash) : "&7" + other.getName() + "'s Cash: &f" + currency + "0",
            Collections.singletonList("&7Live Vault balance offer (0% tax)")
        );
        for (int slot : PARTNER_CASH_SLOTS) inv.setItem(slot, partnerCashItem);

        // Row 5: Cancel (45), Your Ready (46-48), Countdown (49), Partner Ready (50-52), Partner Info (53)
        inv.setItem(45, namedItem(Material.RED_CONCRETE, "&c&lCancel Trade", Collections.singletonList("&7Safely returns all items & closes.")));

        ItemStack yourReadyBtn = selfReady
            ? namedItem(Material.LIME_CONCRETE, "&a&l\u2714 YOU ARE READY", Collections.singletonList("&7Click to un-ready & edit offer."))
            : namedItem(Material.GRAY_DYE, "&e&lClick to Accept Trade", Arrays.asList("&7Confirm you checked &e" + other.getName() + "'s", "&7items & cash before accepting."));
        for (int slot : YOUR_READY_SLOTS) inv.setItem(slot, yourReadyBtn);

        ItemStack lockItem;
        if (s.countdownLeft > 0) {
            lockItem = namedItem(Material.YELLOW_CONCRETE, "&e&lConfirming in " + s.countdownLeft + "...", Collections.singletonList("&7Edit or cancel anytime to stop."));
            lockItem.setAmount(Math.max(1, Math.min(64, s.countdownLeft)));
        } else if (selfReady && otherReady) {
            lockItem = namedItem(Material.LIME_CONCRETE, "&a&lFinalizing...", Collections.emptyList());
        } else {
            lockItem = namedItem(Material.IRON_BARS, "&7Waiting for both players", Collections.singletonList("&7Both sides must click Accept."));
        }
        inv.setItem(49, lockItem);

        ItemStack partnerReadyItem = otherReady
            ? namedItem(Material.LIME_CONCRETE, "&a&l\u2714 " + other.getName() + " IS READY", Collections.emptyList())
            : namedItem(Material.LIGHT_GRAY_DYE, "&7\u23F3 " + other.getName() + " is reviewing...", Collections.emptyList());
        for (int slot : PARTNER_READY_SLOTS) inv.setItem(slot, partnerReadyItem);

        inv.setItem(53, namedItem(Material.NAME_TAG, "&e" + other.getName(), Arrays.asList(
            "&7Review their items (top-right)",
            "&7and cash (middle-right) carefully."
        )));
    }

    private ItemStack cashButton(Material mat, String title, double step, double shiftStep, double currentOffer, double balance) {
        return namedItem(mat, title, Arrays.asList(
            "&7Your cash offer: &6" + currency + MONEY_FMT.format(currentOffer),
            "&7Your balance: &f" + currency + MONEY_FMT.format(balance),
            "",
            "&eLeft-Click: &a+" + currency + MONEY_FMT.format(step),
            "&eRight-Click: &c-" + currency + MONEY_FMT.format(step),
            "&eShift+Left: &a+" + currency + MONEY_FMT.format(shiftStep),
            "&eShift+Right: &cReset to " + currency + "0"
        ));
    }

    private void resetReadyAndCountdown(TradeSession s) {
        s.readyA = false;
        s.readyB = false;
        cancelCountdown(s);
    }

    private void cancelCountdown(TradeSession s) {
        if (s.countdownTask != null) {
            s.countdownTask.cancel();
            s.countdownTask = null;
        }
        s.countdownLeft = 0;
    }

    private void startCountdownIfBothReady(TradeSession s) {
        if (!s.readyA || !s.readyB || s.closed) return;
        cancelCountdown(s);
        s.countdownLeft = countdownSeconds;
        refreshSession(s);
        playBoth(s, Sound.BLOCK_NOTE_BLOCK_HAT, 0.8f, 1.0f);

        s.countdownTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (s.closed) {
                cancelCountdown(s);
                return;
            }
            if (!s.readyA || !s.readyB) {
                cancelCountdown(s);
                refreshSession(s);
                return;
            }
            s.countdownLeft--;
            if (s.countdownLeft <= 0) {
                cancelCountdown(s);
                completeTrade(s);
            } else {
                refreshSession(s);
                playBoth(s, Sound.BLOCK_NOTE_BLOCK_HAT, 0.8f, 1.0f + (countdownSeconds - s.countdownLeft) * 0.15f);
            }
        }, 20L, 20L);
    }

    // ==================== Inventory Protection & Handling ====================

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof TradeView)) return;
        for (int rawSlot : event.getRawSlots()) {
            if (rawSlot < 54) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof TradeView view)) return;
        if (!(event.getWhoClicked() instanceof Player player)) return;

        TradeSession s = view.session;
        if (s.closed) {
            event.setCancelled(true);
            return;
        }

        // Block dupe-prone click actions
        ClickType click = event.getClick();
        InventoryAction action = event.getAction();
        if (click == ClickType.DOUBLE_CLICK
            || click == ClickType.NUMBER_KEY
            || click == ClickType.SWAP_OFFHAND
            || click == ClickType.MIDDLE
            || action == InventoryAction.COLLECT_TO_CURSOR
            || action == InventoryAction.HOTBAR_SWAP
            || action == InventoryAction.HOTBAR_MOVE_AND_READD
            || action == InventoryAction.CLONE_STACK) {
            event.setCancelled(true);
            return;
        }

        int rawSlot = event.getRawSlot();
        boolean isA = view.isA;
        ItemStack[] ownItems = isA ? s.itemsA : s.itemsB;

        // Player's own bottom inventory
        if (rawSlot >= 54) {
            if (click.isShiftClick()) {
                event.setCancelled(true);
                ItemStack clicked = event.getCurrentItem();
                if (clicked == null || clicked.getType().isAir()) return;
                int emptyIdx = findFirstEmpty(ownItems);
                if (emptyIdx < 0) {
                    player.sendMessage(color("&8[&aTrade&8] &eYour trade offer grid is full (16 slots)."));
                    return;
                }
                ownItems[emptyIdx] = clicked.clone();
                event.setCurrentItem(null);
                resetReadyAndCountdown(s);
                refreshSession(s);
            }
            return;
        }

        // Everything inside the top 54-slot GUI is managed explicitly
        event.setCancelled(true);
        if (rawSlot < 0) return;

        // Left 16 offer slots
        if (LEFT_SLOT_SET.contains(rawSlot)) {
            int idx = indexOf(LEFT_SLOTS, rawSlot);
            if (idx < 0) return;
            ItemStack slotItem = cloneOrNull(ownItems[idx]);
            ItemStack cursor = cloneOrNull(event.getCursor());

            if (click.isShiftClick()) {
                if (slotItem == null) return;
                HashMap<Integer, ItemStack> leftover = player.getInventory().addItem(slotItem);
                if (leftover.isEmpty()) {
                    ownItems[idx] = null;
                } else {
                    ownItems[idx] = leftover.values().iterator().next();
                }
                resetReadyAndCountdown(s);
                refreshSession(s);
                return;
            }

            if (click == ClickType.LEFT) {
                if (slotItem == null && cursor != null) {
                    ownItems[idx] = cursor;
                    event.getView().setCursor(null);
                } else if (slotItem != null && cursor == null) {
                    event.getView().setCursor(slotItem);
                    ownItems[idx] = null;
                } else if (slotItem != null && cursor != null) {
                    if (slotItem.isSimilar(cursor) && slotItem.getAmount() < slotItem.getMaxStackSize()) {
                        int move = Math.min(cursor.getAmount(), slotItem.getMaxStackSize() - slotItem.getAmount());
                        slotItem.setAmount(slotItem.getAmount() + move);
                        ownItems[idx] = slotItem;
                        if (cursor.getAmount() - move <= 0) {
                            event.getView().setCursor(null);
                        } else {
                            cursor.setAmount(cursor.getAmount() - move);
                            event.getView().setCursor(cursor);
                        }
                    } else {
                        ownItems[idx] = cursor;
                        event.getView().setCursor(slotItem);
                    }
                } else {
                    return;
                }
                resetReadyAndCountdown(s);
                refreshSession(s);
            } else if (click == ClickType.RIGHT) {
                if (slotItem == null && cursor != null) {
                    ItemStack one = cursor.clone();
                    one.setAmount(1);
                    ownItems[idx] = one;
                    if (cursor.getAmount() <= 1) event.getView().setCursor(null);
                    else {
                        cursor.setAmount(cursor.getAmount() - 1);
                        event.getView().setCursor(cursor);
                    }
                } else if (slotItem != null && cursor == null) {
                    int take = (slotItem.getAmount() + 1) / 2;
                    ItemStack taken = slotItem.clone();
                    taken.setAmount(take);
                    event.getView().setCursor(taken);
                    if (slotItem.getAmount() - take <= 0) ownItems[idx] = null;
                    else {
                        slotItem.setAmount(slotItem.getAmount() - take);
                        ownItems[idx] = slotItem;
                    }
                } else if (slotItem != null && cursor != null && slotItem.isSimilar(cursor) && slotItem.getAmount() < slotItem.getMaxStackSize()) {
                    slotItem.setAmount(slotItem.getAmount() + 1);
                    ownItems[idx] = slotItem;
                    if (cursor.getAmount() <= 1) event.getView().setCursor(null);
                    else {
                        cursor.setAmount(cursor.getAmount() - 1);
                        event.getView().setCursor(cursor);
                    }
                } else {
                    return;
                }
                resetReadyAndCountdown(s);
                refreshSession(s);
            }
            return;
        }

        // Cash buttons (36..39)
        if (rawSlot >= 36 && rawSlot <= 39) {
            double step = switch (rawSlot) {
                case 36 -> 10.0;
                case 37 -> 100.0;
                case 38 -> 1000.0;
                default -> 10000.0;
            };
            double cur = isA ? s.cashA : s.cashB;
            double bal = Math.max(0.0, economy.getBalance(player));
            double next = cur;
            if (click == ClickType.SHIFT_RIGHT) {
                next = 0.0;
            } else if (click == ClickType.SHIFT_LEFT) {
                next = Math.min(bal, cur + step * 5.0);
            } else if (click == ClickType.LEFT) {
                next = Math.min(bal, cur + step);
            } else if (click == ClickType.RIGHT) {
                next = Math.max(0.0, cur - step);
            }
            next = Math.round(next * 100.0) / 100.0;
            if (next != cur) {
                if (isA) s.cashA = next;
                else s.cashB = next;
                resetReadyAndCountdown(s);
                refreshSession(s);
                player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.5f, 1.3f);
            } else if (click.isLeftClick() && cur >= bal) {
                player.sendMessage(color("&8[&aTrade&8] &cYou don't have enough balance (" + currency + MONEY_FMT.format(bal) + ")."));
            }
            return;
        }

        // Cancel (45)
        if (rawSlot == 45) {
            cancelTrade(s, "&e" + player.getName() + " cancelled the trade.");
            return;
        }

        // Your Ready / Accept toggle (46..48)
        if (rawSlot >= 46 && rawSlot <= 48) {
            if (isA) s.readyA = !s.readyA;
            else s.readyB = !s.readyB;
            if (s.readyA && s.readyB) {
                startCountdownIfBothReady(s);
            } else {
                cancelCountdown(s);
                refreshSession(s);
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, 1.1f);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getInventory().getHolder() instanceof TradeView view)) return;
        TradeSession s = view.session;
        if (!s.closed) {
            cancelTrade(s, "&e" + event.getPlayer().getName() + " closed the trade window.");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        pendingByTarget.remove(event.getPlayer().getUniqueId());
        TradeSession s = activeSessions.get(event.getPlayer().getUniqueId());
        if (s != null && !s.closed) {
            cancelTrade(s, "&e" + event.getPlayer().getName() + " disconnected.");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerDeath(PlayerDeathEvent event) {
        TradeSession s = activeSessions.get(event.getEntity().getUniqueId());
        if (s != null && !s.closed) {
            cancelTrade(s, "&e" + event.getEntity().getName() + " died — trade cancelled safely.");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        TradeSession s = activeSessions.get(event.getPlayer().getUniqueId());
        if (s != null && !s.closed) {
            cancelTrade(s, "&e" + event.getPlayer().getName() + " changed worlds — trade cancelled safely.");
        }
    }

    // ==================== Atomic Completion & Safe Cancel ====================

    private void completeTrade(TradeSession s) {
        if (s.closed) return;
        Player pA = Bukkit.getPlayer(s.idA);
        Player pB = Bukkit.getPlayer(s.idB);
        if (pA == null || pB == null || !pA.isOnline() || !pB.isOnline()) {
            cancelTrade(s, "&eA player disconnected before completion — trade cancelled.");
            return;
        }
        if (isBlockedWorld(pA.getWorld().getName()) || isBlockedWorld(pB.getWorld().getName())
            || !pA.getWorld().getUID().equals(pB.getWorld().getUID())
            || pA.getLocation().distance(pB.getLocation()) > maxDistance + 5.0) {
            cancelTrade(s, "&ePlayers moved too far apart — trade cancelled safely.");
            return;
        }

        // Re-verify Vault balances
        if (s.cashA > 0 && !economy.has(pA, s.cashA)) {
            cancelTrade(s, "&c" + pA.getName() + " no longer has " + currency + MONEY_FMT.format(s.cashA) + " — trade cancelled.");
            return;
        }
        if (s.cashB > 0 && !economy.has(pB, s.cashB)) {
            cancelTrade(s, "&c" + pB.getName() + " no longer has " + currency + MONEY_FMT.format(s.cashB) + " — trade cancelled.");
            return;
        }

        // Verify inventory space via simulation (never drop/lose items)
        if (!canFitAll(pA, s.itemsB)) {
            cancelTrade(s, "&c" + pA.getName() + " doesn't have enough inventory space — trade cancelled safely.");
            return;
        }
        if (!canFitAll(pB, s.itemsA)) {
            cancelTrade(s, "&c" + pB.getName() + " doesn't have enough inventory space — trade cancelled safely.");
            return;
        }

        // Withdraw both Vault legs atomically (with rollback on failure) before locking/swapping items
        if (s.cashA > 0) {
            EconomyResponse wrA = economy.withdrawPlayer(pA, s.cashA);
            if (!wrA.transactionSuccess()) {
                cancelTrade(s, "&cPayment failed for " + pA.getName() + " — trade cancelled safely.");
                return;
            }
        }
        if (s.cashB > 0) {
            EconomyResponse wrB = economy.withdrawPlayer(pB, s.cashB);
            if (!wrB.transactionSuccess()) {
                if (s.cashA > 0) economy.depositPlayer(pA, s.cashA);
                cancelTrade(s, "&cPayment failed for " + pB.getName() + " — trade cancelled safely.");
                return;
            }
        }

        // Lock session before depositing/swapping inventories
        s.closed = true;
        cancelCountdown(s);
        activeSessions.remove(s.idA);
        activeSessions.remove(s.idB);

        // Return cursor items safely first
        returnCursorIfHolding(pA);
        returnCursorIfHolding(pB);

        // Complete Vault deposits
        if (s.cashA > 0) {
            economy.depositPlayer(pB, s.cashA);
        }
        if (s.cashB > 0) {
            economy.depositPlayer(pA, s.cashB);
        }

        // Swap items
        int countA = giveItems(pA, s.itemsB);
        int countB = giveItems(pB, s.itemsA);

        pA.closeInventory();
        pB.closeInventory();

        pA.sendMessage(color("&8[&aTrade&8] &aTrade complete with &e" + pB.getName()
            + "&a! Received &f" + countA + " stack(s) &8+ &6" + currency + MONEY_FMT.format(s.cashB)
            + "&7 (gave " + countB + " stack(s) + " + currency + MONEY_FMT.format(s.cashA) + ")."));
        pB.sendMessage(color("&8[&aTrade&8] &aTrade complete with &e" + pA.getName()
            + "&a! Received &f" + countB + " stack(s) &8+ &6" + currency + MONEY_FMT.format(s.cashA)
            + "&7 (gave " + countA + " stack(s) + " + currency + MONEY_FMT.format(s.cashB) + ")."));
        pA.playSound(pA.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.7f, 1.3f);
        pB.playSound(pB.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.7f, 1.3f);

        logCompletedTrade(pA.getName(), pB.getName(), s);
    }

    private void cancelTrade(TradeSession s, String reason) {
        if (s.closed) return;
        s.closed = true;
        cancelCountdown(s);
        activeSessions.remove(s.idA);
        activeSessions.remove(s.idB);

        Player pA = Bukkit.getPlayer(s.idA);
        Player pB = Bukkit.getPlayer(s.idB);

        if (pA != null && pA.isOnline()) {
            returnCursorIfHolding(pA);
            giveItems(pA, s.itemsA);
            if (pA.getOpenInventory().getTopInventory().getHolder() instanceof TradeView) {
                pA.closeInventory();
            }
            pA.sendMessage(color("&8[&aTrade&8] " + reason));
            pA.playSound(pA.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 0.6f, 0.8f);
        }
        if (pB != null && pB.isOnline()) {
            returnCursorIfHolding(pB);
            giveItems(pB, s.itemsB);
            if (pB.getOpenInventory().getTopInventory().getHolder() instanceof TradeView) {
                pB.closeInventory();
            }
            pB.sendMessage(color("&8[&aTrade&8] " + reason));
            pB.playSound(pB.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 0.6f, 0.8f);
        }
    }

    private void returnCursorIfHolding(Player p) {
        ItemStack cursor = p.getItemOnCursor();
        if (cursor != null && !cursor.getType().isAir()) {
            HashMap<Integer, ItemStack> left = p.getInventory().addItem(cursor.clone());
            p.setItemOnCursor(null);
            for (ItemStack drop : left.values()) {
                p.getWorld().dropItemNaturally(p.getLocation(), drop);
            }
        }
    }

    private boolean canFitAll(Player player, ItemStack[] incoming) {
        ItemStack[] storage = player.getInventory().getStorageContents();
        ItemStack[] sim = new ItemStack[storage.length];
        for (int i = 0; i < storage.length; i++) {
            sim[i] = cloneOrNull(storage[i]);
        }
        for (ItemStack raw : incoming) {
            if (raw == null || raw.getType().isAir()) continue;
            int remaining = raw.getAmount();
            int maxStack = raw.getMaxStackSize();
            // Fill existing matching stacks first
            for (int i = 0; i < sim.length && remaining > 0; i++) {
                if (sim[i] != null && sim[i].isSimilar(raw) && sim[i].getAmount() < maxStack) {
                    int add = Math.min(remaining, maxStack - sim[i].getAmount());
                    sim[i].setAmount(sim[i].getAmount() + add);
                    remaining -= add;
                }
            }
            // Then empty slots
            for (int i = 0; i < sim.length && remaining > 0; i++) {
                if (sim[i] == null || sim[i].getType().isAir()) {
                    int put = Math.min(remaining, maxStack);
                    ItemStack copy = raw.clone();
                    copy.setAmount(put);
                    sim[i] = copy;
                    remaining -= put;
                }
            }
            if (remaining > 0) return false;
        }
        return true;
    }

    private int giveItems(Player player, ItemStack[] items) {
        int stacks = 0;
        for (int i = 0; i < items.length; i++) {
            ItemStack it = items[i];
            items[i] = null;
            if (it == null || it.getType().isAir()) continue;
            stacks++;
            HashMap<Integer, ItemStack> left = player.getInventory().addItem(it);
            for (ItemStack drop : left.values()) {
                player.getWorld().dropItemNaturally(player.getLocation(), drop);
            }
        }
        return stacks;
    }

    private void logCompletedTrade(String nameA, String nameB, TradeSession s) {
        int stacksA = countNonEmpty(s.itemsA);
        int stacksB = countNonEmpty(s.itemsB);
        String summary = nameA + " (" + stacksA + " stacks, " + currency + MONEY_FMT.format(s.cashA) + ") <-> "
            + nameB + " (" + stacksB + " stacks, " + currency + MONEY_FMT.format(s.cashB) + ")";
        getLogger().info("[TRADE] " + summary);
        String line = "{\"ts\":" + System.currentTimeMillis()
            + ",\"a\":\"" + nameA + "\",\"b\":\"" + nameB
            + "\",\"cashA\":" + s.cashA + ",\"cashB\":" + s.cashB
            + ",\"stacksA\":" + stacksA + ",\"stacksB\":" + stacksB + "}\n";
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                if (!getDataFolder().exists()) getDataFolder().mkdirs();
                try (FileWriter fw = new FileWriter(tradesLogFile, true)) {
                    fw.write(line);
                }
            } catch (IOException ignored) {
            }
        });
    }

    // ==================== Helpers ====================

    private static ItemStack namedItem(Material mat, String name, List<String> loreLines) {
        ItemStack is = new ItemStack(mat);
        ItemMeta meta = is.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(color(name));
            if (loreLines != null && !loreLines.isEmpty()) {
                List<String> colored = new ArrayList<>(loreLines.size());
                for (String l : loreLines) colored.add(color(l));
                meta.setLore(colored);
            }
            is.setItemMeta(meta);
        }
        return is;
    }

    private static ItemStack cloneOrNull(ItemStack is) {
        return (is == null || is.getType().isAir()) ? null : is.clone();
    }

    private static int countNonEmpty(ItemStack[] arr) {
        int c = 0;
        for (ItemStack it : arr) {
            if (it != null && !it.getType().isAir()) c++;
        }
        return c;
    }

    private static int findFirstEmpty(ItemStack[] arr) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] == null || arr[i].getType().isAir()) return i;
        }
        return -1;
    }

    private static int indexOf(int[] arr, int val) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] == val) return i;
        }
        return -1;
    }

    private static Set<Integer> toSet(int[] arr) {
        Set<Integer> s = new HashSet<>();
        for (int v : arr) s.add(v);
        return s;
    }

    private void playBoth(TradeSession s, Sound sound, float vol, float pitch) {
        Player pA = Bukkit.getPlayer(s.idA);
        Player pB = Bukkit.getPlayer(s.idB);
        if (pA != null && pA.isOnline()) pA.playSound(pA.getLocation(), sound, vol, pitch);
        if (pB != null && pB.isOnline()) pB.playSound(pB.getLocation(), sound, vol, pitch);
    }

    private static String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
    }

    // ==================== Models ====================

    private static final class TradeRequest {
        final UUID senderId;
        final UUID targetId;
        final long expiresAt;

        TradeRequest(UUID senderId, UUID targetId, long expiresAt) {
            this.senderId = senderId;
            this.targetId = targetId;
            this.expiresAt = expiresAt;
        }

        boolean isExpired() {
            return System.currentTimeMillis() > expiresAt;
        }
    }

    private static final class TradeSession {
        final UUID idA;
        final UUID idB;
        final ItemStack[] itemsA = new ItemStack[16];
        final ItemStack[] itemsB = new ItemStack[16];
        double cashA = 0.0;
        double cashB = 0.0;
        boolean readyA = false;
        boolean readyB = false;
        int countdownLeft = 0;
        BukkitTask countdownTask = null;
        boolean closed = false;
        Inventory invA;
        Inventory invB;

        TradeSession(UUID idA, UUID idB) {
            this.idA = idA;
            this.idB = idB;
        }
    }

    private static final class TradeView implements InventoryHolder {
        final TradeSession session;
        final boolean isA;

        TradeView(TradeSession session, boolean isA) {
            this.session = session;
            this.isA = isA;
        }

        @Override
        public Inventory getInventory() {
            return isA ? session.invA : session.invB;
        }
    }
}
