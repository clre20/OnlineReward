package clre20.onlineReward.command;

import clre20.onlineReward.OnlineReward;
import clre20.onlineReward.config.Messages;
import clre20.onlineReward.config.PluginConfig;
import clre20.onlineReward.reward.ItemRewards;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** /onlinereward（/orw）：help、status、item、version、reload。不帶參數＝help。 */
public final class OrwCommand implements TabExecutor {

    private static final String[] SUBS = {"help", "status", "item", "version", "reload"};
    private static final List<String> ITEM_ACTIONS = List.of("add", "remove", "list", "give");

    private final OnlineReward plugin;

    public OrwCommand(OnlineReward plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        Messages m = plugin.messages();
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        // label 來自玩家輸入，只允許英數字，避免把奇怪的字元放進訊息
        String safeLabel = label.matches("[A-Za-z0-9_:-]{1,32}") ? label : "orw";

        switch (sub) {
            case "help" -> {
                if (!check(sender, "help")) {
                    return true;
                }
                sender.sendMessage(m.get("command.help-header", "version", plugin.getDescription().getVersion()));
                for (String s : SUBS) {
                    if (sender.hasPermission(perm(s))) {
                        sender.sendMessage(m.get("command.help-" + s, "label", safeLabel));
                    }
                }
            }
            case "status" -> {
                if (!check(sender, "status")) {
                    return true;
                }
                if (args.length >= 2) {
                    statusPlayer(sender, args[1]);
                } else {
                    status(sender);
                }
            }
            case "item" -> {
                if (!check(sender, "item")) {
                    return true;
                }
                item(sender, args, safeLabel);
            }
            case "version" -> {
                if (!check(sender, "version")) {
                    return true;
                }
                plugin.updateNotifier().checkFor(sender);
            }
            case "reload" -> {
                if (!check(sender, "reload")) {
                    return true;
                }
                plugin.reload();
                sender.sendMessage(plugin.messages().get("command.reload"));
            }
            default -> sender.sendMessage(m.get("command.unknown", "label", safeLabel));
        }
        return true;
    }

    private void status(CommandSender sender) {
        Messages m = plugin.messages();
        PluginConfig cfg = plugin.config();
        String amount = plugin.rewards().money().format(cfg.amount);
        sender.sendMessage(m.get("command.status-next",
                "time", plugin.formatDuration(plugin.rewards().millisUntilNext()),
                "interval", plugin.formatDuration(cfg.intervalMillis),
                "amount", amount));
        if (sender instanceof Player p) {
            int today = plugin.rewards().today(p.getUniqueId());
            if (cfg.dailyMaxTimes > 0) {
                sender.sendMessage(m.get("command.status-times-limit", "count", today, "limit", cfg.dailyMaxTimes));
            } else {
                sender.sendMessage(m.get("command.status-times", "count", today));
            }
        }
    }

    private void statusPlayer(CommandSender sender, String targetName) {
        Messages m = plugin.messages();
        boolean isSelf = sender instanceof Player p && p.getName().equalsIgnoreCase(targetName);
        if (!isSelf && !sender.hasPermission("onlinereward.status.others")
                && !sender.hasPermission("onlinereward.admin") && (sender instanceof Player)) {
            sender.sendMessage(m.get("command.no-permission"));
            return;
        }

        Player target = Bukkit.getPlayerExact(targetName);
        if (target == null) {
            target = Bukkit.getPlayer(targetName);
        }

        UUID targetId = null;
        String resolvedName = targetName;
        boolean online = false;

        if (target != null) {
            targetId = target.getUniqueId();
            resolvedName = target.getName();
            online = true;
        } else {
            try {
                targetId = UUID.fromString(targetName);
                OfflinePlayer op = Bukkit.getOfflinePlayer(targetId);
                if (op.getName() != null) {
                    resolvedName = op.getName();
                }
                online = op.isOnline();
                if (online && op.getPlayer() != null) {
                    target = op.getPlayer();
                }
            } catch (IllegalArgumentException e) {
                // 只查本地快取：沒進過伺服器的名字直接回 null，不會在主執行緒向 Mojang 連線查詢
                OfflinePlayer op = Bukkit.getOfflinePlayerIfCached(targetName);
                if (op != null && (op.hasPlayedBefore() || op.isOnline())) {
                    targetId = op.getUniqueId();
                    if (op.getName() != null) {
                        resolvedName = op.getName();
                    }
                    online = op.isOnline();
                    if (online && op.getPlayer() != null) {
                        target = op.getPlayer();
                    }
                }
            }
        }

        if (targetId == null) {
            sender.sendMessage(m.get("command.player-not-found", "player", targetName));
            return;
        }

        PluginConfig cfg = plugin.config();
        long now = System.currentTimeMillis();
        int today = plugin.rewards().today(targetId);

        sender.sendMessage(m.get("command.status-player-header", "player", resolvedName));

        if (online && target != null) {
            sender.sendMessage(m.get("command.status-player-online",
                    "status", m.get("command.status-online")));
            sender.sendMessage(m.get("command.status-player-world",
                    "world", target.getWorld().getName()));

            long idle = plugin.afk().idleMillis(targetId, now);
            long window = plugin.afk().afkWindow(targetId, cfg.afkMillis);
            boolean patternAfk = plugin.afk().patternAfk(targetId, now, cfg.afkMillis);
            boolean isAfk = cfg.afkEnabled && (idle >= window || patternAfk);
            if (cfg.afkEnabled) {
                sender.sendMessage(m.get("command.status-player-afk",
                        "afk", m.get(isAfk ? "command.status-afk" : "command.status-active"),
                        "idle", plugin.formatDuration(idle),
                        "threshold", plugin.formatDuration(cfg.afkMillis)));
                boolean admin = !(sender instanceof Player) || sender.hasPermission("onlinereward.status.others")
                        || sender.hasPermission("onlinereward.admin");
                // 數值只給管理員看（避免掛機的人用來調整機關）
                if (cfg.patternEnabled && admin) {
                    clre20.onlineReward.afk.PatternDetector.Result r = plugin.afk().pattern(targetId, now, cfg.afkMillis);
                    if (!r.enough()) {
                        sender.sendMessage(m.get("command.status-player-pattern-collecting"));
                    } else {
                        String result = r.afk() ? m.get("command.status-pattern-afk")
                                : r.suspicious() ? m.get("command.status-pattern-suspicious")
                                : m.get("command.status-pattern-ok");
                        Player partner = r.syncWith() == null ? null : Bukkit.getPlayer(r.syncWith());
                        sender.sendMessage(m.get("command.status-player-score",
                                "score", r.score(), "threshold", r.threshold(),
                                "location", Math.round(r.location() * 100), "mechanical", Math.round(r.mechanical() * 100),
                                "result", result));
                        sender.sendMessage(m.get("command.status-player-pattern-detail",
                                "revisit", Math.round(r.revisit() * 100), "passive", Math.round(r.passive() * 100),
                                "teleports", r.teleports(), "kinds", r.kinds(), "actions", r.actions(),
                                "regularity", Double.isNaN(r.cv()) ? "-" : String.format(java.util.Locale.ROOT, "%.2f", r.cv()),
                                "sequence", Math.round(r.sequence() * 100), "sync", Math.round(r.sync() * 100),
                                "partner", partner == null ? "-" : partner.getName(), "interactions", r.interactions()));
                        sender.sendMessage(m.get("command.status-player-round",
                                "window", plugin.formatDuration(window),
                                "challenge", m.get(plugin.challenge().active(targetId) ? "command.status-on" : "command.status-off")));
                    }
                }
            } else {
                sender.sendMessage(m.get("command.status-player-afk-disabled"));
            }

            if (cfg.dailyMaxTimes > 0) {
                sender.sendMessage(m.get("command.status-player-times-limit",
                        "count", today, "limit", cfg.dailyMaxTimes));
            } else {
                sender.sendMessage(m.get("command.status-player-times", "count", today));
            }

            String eligibleText;
            if (!target.hasPermission("onlinereward.receive")) {
                eligibleText = m.get("command.status-ineligible-permission");
            } else if (cfg.worldDisabled(target.getWorld().getName())) {
                eligibleText = m.get("command.status-ineligible-world");
            } else if (isAfk) {
                eligibleText = m.get("command.status-ineligible-afk");
            } else if (cfg.dailyMaxTimes > 0 && today >= cfg.dailyMaxTimes) {
                eligibleText = m.get("command.status-ineligible-limit");
            } else {
                eligibleText = m.get("command.status-eligible");
            }
            sender.sendMessage(m.get("command.status-player-eligible", "eligible", eligibleText));
        } else {
            sender.sendMessage(m.get("command.status-player-online",
                    "status", m.get("command.status-offline")));
            if (cfg.dailyMaxTimes > 0) {
                sender.sendMessage(m.get("command.status-player-times-limit",
                        "count", today, "limit", cfg.dailyMaxTimes));
            } else {
                sender.sendMessage(m.get("command.status-player-times", "count", today));
            }
            sender.sendMessage(m.get("command.status-player-eligible",
                    "eligible", m.get("command.status-ineligible-offline")));
        }

        sender.sendMessage(m.get("command.status-player-next",
                "time", plugin.formatDuration(plugin.rewards().millisUntilNext()),
                "interval", plugin.formatDuration(cfg.intervalMillis)));
    }

    /** /orw item add &lt;名稱&gt; [數量] | remove &lt;名稱&gt; | list | give &lt;名稱&gt; [玩家]。 */
    private void item(CommandSender sender, String[] args, String label) {
        Messages m = plugin.messages();
        ItemRewards items = plugin.items();
        String action = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "list";
        switch (action) {
            case "list" -> {
                if (!items.any()) {
                    sender.sendMessage(m.get("command.item-list-empty"));
                    return;
                }
                sender.sendMessage(m.get("command.item-list-header", "count", items.size()));
                for (ItemRewards.Entry e : items.entries()) {
                    String type = e.item().getType().getKey().getKey();
                    sender.sendMessage(e.name() == null
                            ? m.get("command.item-list-config", "item", type, "amount", e.item().getAmount())
                            : m.get("command.item-list-entry", "name", e.name(), "item", type, "amount", e.item().getAmount()));
                }
            }
            case "add" -> {
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(m.get("command.item-player-only"));
                    return;
                }
                if (args.length < 3 || args.length > 4) {
                    sender.sendMessage(m.get("command.item-usage", "label", label));
                    return;
                }
                String name = args[2];
                if (!ItemRewards.validName(name)) {
                    sender.sendMessage(m.get("command.item-invalid-name"));
                    return;
                }
                ItemStack hand = player.getInventory().getItemInMainHand();
                if (hand.getType().isAir()) {
                    sender.sendMessage(m.get("command.item-hand-empty"));
                    return;
                }
                ItemStack copy = hand.clone();
                if (args.length == 4) {
                    try {
                        copy.setAmount(Math.max(1, Math.min(2304, Integer.parseInt(args[3]))));
                    } catch (NumberFormatException e) {
                        sender.sendMessage(m.get("command.item-usage", "label", label));
                        return;
                    }
                }
                // 序列化在主執行緒（讀物品資料），寫檔在 I/O 執行緒，完成後回主執行緒重載
                String yaml = items.serialize(copy);
                plugin.io().execute(() -> {
                    boolean ok;
                    try {
                        ok = items.write(name, yaml);
                    } catch (java.io.IOException e) {
                        plugin.getLogger().warning("items/" + name + ".yml: " + e.getMessage());
                        ok = false;
                    }
                    boolean saved = ok;
                    org.bukkit.Bukkit.getScheduler().runTask(plugin, () -> {
                        if (!saved) {
                            sender.sendMessage(m.get("command.item-save-failed"));
                            return;
                        }
                        plugin.reload();
                        sender.sendMessage(m.get("command.item-added", "name", name,
                                "item", copy.getType().getKey().getKey(), "amount", copy.getAmount()));
                    });
                });
            }
            case "remove" -> {
                if (args.length != 3) {
                    sender.sendMessage(m.get("command.item-usage", "label", label));
                    return;
                }
                ItemRewards.Entry e = items.find(args[2]);
                if (e == null) {
                    sender.sendMessage(m.get("command.item-not-found", "name", args[2]));
                    return;
                }
                plugin.io().execute(() -> {
                    boolean removed;
                    try {
                        removed = items.remove(e.name());
                    } catch (java.io.IOException ex) {
                        plugin.getLogger().warning("items/" + e.name() + ".yml: " + ex.getMessage());
                        removed = false;
                    }
                    boolean ok = removed;
                    org.bukkit.Bukkit.getScheduler().runTask(plugin, () -> {
                        if (!ok) {
                            sender.sendMessage(m.get("command.item-not-found", "name", e.name()));
                            return;
                        }
                        plugin.reload();
                        sender.sendMessage(m.get("command.item-removed", "name", e.name()));
                    });
                });
            }
            case "give" -> {
                if (args.length < 3 || args.length > 4) {
                    sender.sendMessage(m.get("command.item-usage", "label", label));
                    return;
                }
                ItemRewards.Entry e = items.find(args[2]);
                if (e == null) {
                    sender.sendMessage(m.get("command.item-not-found", "name", args[2]));
                    return;
                }
                Player target = args.length == 4 ? Bukkit.getPlayerExact(args[3])
                        : sender instanceof Player p ? p : null;
                if (target == null) {
                    sender.sendMessage(m.get("command.player-not-found", "player", args.length == 4 ? args[3] : "-"));
                    return;
                }
                ItemRewards.give(target, e.item());
                sender.sendMessage(m.get("command.item-given", "name", e.name(), "player", target.getName()));
            }
            default -> sender.sendMessage(m.get("command.item-usage", "label", label));
        }
    }

    private boolean check(CommandSender sender, String sub) {
        if (sender.hasPermission(perm(sub))) {
            return true;
        }
        sender.sendMessage(plugin.messages().get("command.no-permission"));
        return false;
    }

    private static String perm(String sub) {
        return "onlinereward." + sub;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            for (String s : SUBS) {
                if (s.startsWith(prefix) && sender.hasPermission(perm(s))) {
                    out.add(s);
                }
            }
            return out;
        }
        if ("item".equalsIgnoreCase(args[0]) && sender.hasPermission(perm("item"))) {
            if (args.length == 2) {
                String prefix = args[1].toLowerCase(Locale.ROOT);
                for (String a : ITEM_ACTIONS) {
                    if (a.startsWith(prefix)) {
                        out.add(a);
                    }
                }
            } else if (args.length == 3 && (args[1].equalsIgnoreCase("remove") || args[1].equalsIgnoreCase("give"))) {
                String prefix = args[2].toLowerCase(Locale.ROOT);
                for (String n : plugin.items().names()) {
                    if (n.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                        out.add(n);
                    }
                }
            } else if (args.length == 4 && args[1].equalsIgnoreCase("give")) {
                String prefix = args[3].toLowerCase(Locale.ROOT);
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (p.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                        out.add(p.getName());
                    }
                }
            }
            return out;
        }
        if (args.length == 2 && "status".equalsIgnoreCase(args[0])) {
            if (sender.hasPermission("onlinereward.status.others")
                    || sender.hasPermission("onlinereward.admin") || !(sender instanceof Player)) {
                String prefix = args[1].toLowerCase(Locale.ROOT);
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (p.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                        out.add(p.getName());
                    }
                }
            }
            return out;
        }
        return out;
    }
}
