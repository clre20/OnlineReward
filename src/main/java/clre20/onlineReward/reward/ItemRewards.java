package clre20.onlineReward.reward;

import clre20.onlineReward.OnlineReward;
import clre20.onlineReward.config.YamlFiles;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 物品獎勵（保留完整 NBT／元件）。來源有兩個：
 * <ul>
 *   <li>config.yml 的 reward.items：/give 格式，例如 {@code diamond_sword[enchantments={sharpness:5}] 1}</li>
 *   <li>items/ 資料夾（可用子資料夾分類）：每個 .yml 一個物品，用 /orw item add 從手上的物品建立</li>
 * </ul>
 * 只在主執行緒使用；載入只在啟動與重載時進行，發放時不讀檔。
 */
public final class ItemRewards {

    /** 名稱：文字、數字、_、-，可用 / 分子資料夾（最多 5 層），不允許 .. 或絕對路徑。 */
    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}_\\-]{1,32}(/[\\p{L}\\p{N}_\\-]{1,32}){0,4}");
    private static final Pattern GIVE_FORMAT = Pattern.compile("^(.+?)(?:\\s+(\\d{1,4}))?$");
    private static final int MAX_ITEMS = 100;
    private static final int MAX_AMOUNT = 2304;
    private static final int MAX_DEPTH = 6;

    /** 一個物品獎勵；name 是 items/ 裡的名稱，config 來的為 null。 */
    public record Entry(String name, ItemStack item) {
    }

    private final OnlineReward plugin;
    private List<Entry> entries = List.of();

    public ItemRewards(OnlineReward plugin) {
        this.plugin = plugin;
    }

    private Path dir() {
        return new File(plugin.getDataFolder(), "items").toPath().toAbsolutePath().normalize();
    }

    /**
     * 重新載入。
     *
     * @return 無法讀取的項目（給後台警告）
     */
    public List<String> load(List<String> configItems) {
        List<Entry> out = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        for (String raw : configItems) {
            ItemStack item = parseGiveFormat(raw);
            if (item == null) {
                invalid.add(raw);
            } else if (out.size() < MAX_ITEMS) {
                out.add(new Entry(null, item));
            }
        }
        Path dir = dir();
        try {
            Files.createDirectories(dir);
            List<Path> files;
            try (Stream<Path> s = Files.walk(dir, MAX_DEPTH)) {
                files = s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".yml"))
                        .sorted().toList();
            }
            for (Path p : files) {
                if (out.size() >= MAX_ITEMS) {
                    break;
                }
                String name = nameOf(dir, p);
                ItemStack item = readFile(p);
                if (item == null) {
                    invalid.add("items/" + dir.relativize(p).toString().replace('\\', '/'));
                } else {
                    out.add(new Entry(name, item));
                }
            }
        } catch (IOException e) {
            invalid.add("items/ (" + e.getMessage() + ")");
        }
        entries = List.copyOf(out);
        return invalid;
    }

    private static String nameOf(Path dir, Path file) {
        String rel = dir.relativize(file).toString().replace('\\', '/');
        return rel.substring(0, rel.length() - ".yml".length());
    }

    private static ItemStack readFile(Path p) {
        try {
            YamlConfiguration y = new YamlConfiguration();
            y.load(p.toFile());
            ItemStack item = y.getItemStack("item");
            if (item == null || item.getType().isAir()) {
                return null;
            }
            int amount = y.getInt("amount", item.getAmount());
            item = item.clone();
            item.setAmount(Math.max(1, Math.min(MAX_AMOUNT, amount)));
            return item;
        } catch (Exception e) {
            return null;
        }
    }

    /** /give 格式：物品 ID［元件］［數量］。 */
    static ItemStack parseGiveFormat(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 4096) {
            return null;
        }
        Matcher m = GIVE_FORMAT.matcher(raw.strip());
        if (!m.matches()) {
            return null;
        }
        try {
            ItemStack item = Bukkit.getItemFactory().createItemStack(m.group(1).strip());
            if (item.getType().isAir()) {
                return null;
            }
            int amount = m.group(2) == null ? 1 : Integer.parseInt(m.group(2));
            item.setAmount(Math.max(1, Math.min(MAX_AMOUNT, amount)));
            return item;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public boolean any() {
        return !entries.isEmpty();
    }

    public int size() {
        return entries.size();
    }

    public List<Entry> entries() {
        return entries;
    }

    /** items/ 裡的名稱（補全與列表用）。 */
    public List<String> names() {
        List<String> out = new ArrayList<>();
        for (Entry e : entries) {
            if (e.name() != null) {
                out.add(e.name());
            }
        }
        return out;
    }

    /** 發給玩家全部物品；背包放不下的掉在腳下（只有他自己撿得起來）。 */
    public void giveAll(Player player) {
        for (Entry e : entries) {
            give(player, e.item());
        }
    }

    /** 數量超過一疊上限時（例如 diamond 128）先拆成多疊，再放進背包或掉在腳下。 */
    public static void give(Player player, ItemStack item) {
        int max = Math.max(1, item.getMaxStackSize());
        int left = item.getAmount();
        while (left > 0) {
            ItemStack part = item.clone();
            part.setAmount(Math.min(max, left));
            left -= part.getAmount();
            for (ItemStack rest : player.getInventory().addItem(part).values()) {
                Item drop = player.getWorld().dropItem(player.getLocation(), rest);
                drop.setOwner(player.getUniqueId());
            }
        }
    }

    public Entry find(String name) {
        for (Entry e : entries) {
            if (name.equalsIgnoreCase(e.name())) {
                return e;
            }
        }
        return null;
    }

    /** Windows 的裝置名稱不能當檔名。 */
    private static final Pattern RESERVED = Pattern.compile("(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])");

    public static boolean validName(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            return false;
        }
        for (String part : name.split("/")) {
            if (RESERVED.matcher(part).matches()) {
                return false;
            }
        }
        return true;
    }

    /** 名稱對應的檔案；名稱不合法或跑出 items/ 資料夾時回傳 null。 */
    private Path fileOf(String name) {
        if (!validName(name)) {
            return null;
        }
        Path dir = dir();
        Path p = dir.resolve(name + ".yml").normalize();
        return p.startsWith(dir) ? p : null;
    }

    /** 物品轉成檔案內容（主執行緒）。 */
    public String serialize(ItemStack item) {
        YamlConfiguration y = new YamlConfiguration();
        y.options().setHeader(List.of("OnlineReward 物品獎勵：每次發放都會給這個物品。",
                "amount 可改數量；刪掉這個檔案或用 /orw item remove 移除。"));
        y.set("item", item.asQuantity(Math.min(item.getAmount(), item.getMaxStackSize())));
        y.set("amount", item.getAmount());
        return y.saveToString();
    }

    /** 寫成 items/&lt;名稱&gt;.yml（已存在時覆蓋；可在 I/O 執行緒呼叫）。 */
    public boolean write(String name, String content) throws IOException {
        Path p = fileOf(name);
        if (p == null) {
            return false;
        }
        Files.createDirectories(p.getParent());
        YamlFiles.writeAtomic(p.toFile(), content);
        return true;
    }

    /** 刪除 items/&lt;名稱&gt;.yml；檔案不存在回傳 false。 */
    public boolean remove(String name) throws IOException {
        Path p = fileOf(name);
        return p != null && Files.deleteIfExists(p);
    }
}
