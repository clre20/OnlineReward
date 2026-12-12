package clre20.onlineReward.afk;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * 記錄每位線上玩家最後一次「真的在玩」的時間，並收集行為偵測的資料。
 *
 * <p>算在玩：
 * <ul>
 *   <li>按鍵改變（前後左右、跳、蹲、衝刺；Paper 1.21.3 起的 PlayerInputEvent）。按住不放只算一次。</li>
 *   <li>點擊背包或容器裡的物品。</li>
 *   <li>聊天（count-chat）、打指令（count-commands）。</li>
 *   <li>轉視角（count-looking，預設關閉）。開啟時，在水或岩漿裡、氣泡柱裡、騎乘、墜落中、
 *       剛傳送或重生後 2 秒內的轉動都不算，而且要累積轉動 look-threshold 度以上才算一次。</li>
 * </ul>
 * 被水流沖、墜落、被推動、空中揮手、點方塊或實體都不算，這些都能用機關或連點器做出來。
 *
 * <p>傳送防護（teleport-guard）：用指令、選單或插件傳送前 window 秒內的「打指令、點背包、聊天」撤銷，
 * 不算在玩；按鍵不撤銷。剛傳送後的位置在行為偵測裡也不算新地方。
 *
 * <p>另外由 {@link PatternDetector} 算可疑分數（機關＋連點器、重複播放的巨集、同步控制的分身），
 * 由 {@link Challenge} 抽查可疑的玩家。
 *
 * <p>門檻浮動：每位玩家每一輪的掛機時間在 ±time-jitter 之間、分數門檻在 ±score-jitter 之間隨機，
 * 由插件在每一輪結束時呼叫 {@link #reroll(UUID)} 重抽，巨集抓不到確切的門檻。
 *
 * <p>舊版伺服器（沒有 PlayerInputEvent）時，改用「站在地上、沒在水裡、沒騎乘時自己移動」判定。
 * 每人一個可變物件，更新不配置新物件；同一秒內重複的更新直接略過。
 *
 * <p>這個類別在 AntiAFK 與 OnlineReward 內容相同（只有 package 不同），修改時兩邊一起改。
 */
public final class AfkTracker implements Listener {

    private static final long THROTTLE_MS = 1000L;
    private static final long TELEPORT_IGNORE_MS = 2000L;
    private static final float FALL_THRESHOLD = 1.0f;
    private static final String INPUT_EVENT = "org.bukkit.event.player.PlayerInputEvent";

    /**
     * 判定設定；由插件從自己的 config.yml 建立，重載時換一份新的。
     *
     * @param countLooking     轉視角算不算在玩
     * @param lookThreshold    累積轉動幾度算一次
     * @param countChat        聊天算不算在玩
     * @param countCommands    打指令算不算在玩
     * @param teleportGuard    是否開啟傳送防護
     * @param teleportWindowMs 傳送前多久內的指令／點背包／聊天要撤銷
     * @param timeJitter       掛機時間浮動比例（0~0.5）
     * @param patternEnabled   是否開啟行為偵測
     * @param cellSize         行為偵測的格子大小
     * @param scoreThreshold   可疑分數門檻（1~100）
     * @param scoreJitter      分數門檻浮動（0~50）
     * @param challengeEnabled 可疑時是否先抽查
     * @param challengeTimeoutMs 抽查時限
     */
    public record Settings(boolean countLooking, float lookThreshold, boolean countChat, boolean countCommands,
                           boolean teleportGuard, long teleportWindowMs, double timeJitter,
                           boolean patternEnabled, int cellSize, int scoreThreshold, int scoreJitter,
                           boolean challengeEnabled, long challengeTimeoutMs) {
    }

    private static final class Activity {
        volatile long last;
        /** 這一串連續「打指令、點背包、聊天」開始前的 last（傳送防護撤銷用）。 */
        volatile long chainPrev;
        /** 最近一次更新 last 的若是「打指令、點背包、聊天」，記下時間；否則 0。 */
        volatile long softAt;
        long ignoreLookUntil;
        float lookAccum;
        /** 這一輪的掛機時間倍數與分數門檻偏移 */
        volatile double timeFactor = 1.0;
        volatile int scoreOffset;

        Activity(long now) {
            this.last = now;
            this.chainPrev = now;
        }
    }

    private final Plugin plugin;
    private final Supplier<Settings> settings;
    private final Map<UUID, Activity> activity = new ConcurrentHashMap<>();
    private final PatternDetector pattern = new PatternDetector();
    /** 取樣用的位置物件（只在主執行緒使用，避免每秒為每位玩家建立新物件）。 */
    private final Location reuse = new Location(null, 0, 0, 0);
    private boolean inputSupported;
    /** PlayerInputEvent#getInput 與 Input 的各個按鍵（反射取得，第一次用到時快取）。 */
    private java.lang.reflect.Method getInput;
    private java.lang.reflect.Method[] inputKeys;

    public AfkTracker(Plugin plugin, Supplier<Settings> settings) {
        this.plugin = plugin;
        this.settings = settings;
    }

    /** 註冊監聽與每秒取樣；有 PlayerInputEvent 時另外用名稱註冊（編譯時不需要該類別）。 */
    @SuppressWarnings("unchecked")
    public void register() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        try {
            Class<?> c = Class.forName(INPUT_EVENT);
            if (PlayerEvent.class.isAssignableFrom(c)) {
                plugin.getServer().getPluginManager().registerEvent((Class<? extends Event>) c, this,
                        EventPriority.MONITOR, (listener, event) -> {
                            if (event instanceof PlayerEvent pe) {
                                long now = System.currentTimeMillis();
                                touch(pe.getPlayer().getUniqueId(), now, false);
                                record(pe.getPlayer(), inputKind(event), false, now);
                            }
                        }, plugin, false);
                inputSupported = true;
            }
        } catch (ClassNotFoundException ignored) {
            inputSupported = false;
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            track(p);
        }
        Bukkit.getScheduler().runTaskTimer(plugin, this::sampleAll, 20L, 20L);
    }

    /** 按鍵組合當作動作種類（前後左右、跳、蹲、衝刺各一個位元）。 */
    private int inputKind(Object event) {
        try {
            if (getInput == null) {
                getInput = event.getClass().getMethod("getInput");
                Class<?> input = Class.forName("org.bukkit.Input");
                String[] names = {"isForward", "isBackward", "isLeft", "isRight", "isJump", "isSneak", "isSprint"};
                java.lang.reflect.Method[] m = new java.lang.reflect.Method[names.length];
                for (int i = 0; i < names.length; i++) {
                    m[i] = input.getMethod(names[i]);
                }
                inputKeys = m;
            }
            Object input = getInput.invoke(event);
            int bits = 0;
            for (int i = 0; i < inputKeys.length; i++) {
                if (Boolean.TRUE.equals(inputKeys[i].invoke(input))) {
                    bits |= 1 << i;
                }
            }
            return 0x1000 | bits;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return 0x1000;
        }
    }

    /** 主執行緒：記下一個算在玩的動作。 */
    private void record(Player p, int kind, boolean soft, long now) {
        if (settings.get().patternEnabled()) {
            pattern.action(p.getUniqueId(), kind, soft, now);
        }
    }

    /** 每秒：記下每位玩家所在的格子、是否在被動移動、是否剛傳送。 */
    private void sampleAll() {
        Settings s = settings.get();
        if (!s.patternEnabled()) {
            return;
        }
        int size = s.cellSize();
        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) {
            UUID id = p.getUniqueId();
            Activity a = activity.get(id);
            boolean teleported = a != null && now < a.ignoreLookUntil;
            p.getLocation(reuse);
            int world = reuse.getWorld() == null ? 0 : reuse.getWorld().getUID().hashCode();
            pattern.sample(id, PatternDetector.cell(reuse.getX(), reuse.getY(), reuse.getZ(), size, world),
                    teleported || passive(p), teleported);
        }
        reuse.setWorld(null);
    }

    /** 行為偵測結果（主執行緒），看最近 windowMillis 內的行為；門檻已含這一輪的浮動。 */
    public PatternDetector.Result pattern(UUID id, long now, long windowMillis) {
        Settings s = settings.get();
        Activity a = activity.get(id);
        int offset = a == null ? 0 : Math.max(-s.scoreJitter(), Math.min(s.scoreJitter(), a.scoreOffset));
        int threshold = Math.max(1, Math.min(100, s.scoreThreshold() + offset));
        return pattern.evaluate(id, now, windowMillis, threshold);
    }

    /** 這一輪的掛機時間（基本時間 × 隨機浮動）。 */
    public long afkWindow(UUID id, long baseMillis) {
        Activity a = activity.get(id);
        double jitter = settings.get().timeJitter();
        double factor = a == null ? 1.0 : Math.max(1 - jitter, Math.min(1 + jitter, a.timeFactor));
        return Math.max(1000L, Math.round(baseMillis * factor));
    }

    /** 重抽這位玩家下一輪的浮動值。 */
    public void reroll(UUID id) {
        Activity a = activity.get(id);
        if (a == null) {
            return;
        }
        Settings s = settings.get();
        ThreadLocalRandom r = ThreadLocalRandom.current();
        a.timeFactor = s.timeJitter() <= 0 ? 1.0 : 1 + r.nextDouble(-s.timeJitter(), s.timeJitter());
        a.scoreOffset = s.scoreJitter() <= 0 ? 0 : r.nextInt(-s.scoreJitter(), s.scoreJitter() + 1);
    }

    /** 清掉這位玩家的行為資料（抽查通過後重新收集）。 */
    public void resetPattern(UUID id) {
        if (activity.containsKey(id)) {
            pattern.reset(id);
        }
    }

    /** 最近按過的按鍵位元（給抽查用）。 */
    public int recentInputBits(UUID id, long now, long windowMillis) {
        return pattern.recentInputBits(id, now, windowMillis);
    }

    /** 行為偵測判定為掛機（機關＋連點器）。 */
    public boolean patternAfk(UUID id, long now, long windowMillis) {
        return settings.get().patternEnabled() && pattern(id, now, windowMillis).afk();
    }

    public boolean inputSupported() {
        return inputSupported;
    }

    public void track(Player player) {
        long now = System.currentTimeMillis();
        Activity a = new Activity(now);
        a.ignoreLookUntil = now + TELEPORT_IGNORE_MS;
        activity.put(player.getUniqueId(), a);
        pattern.reset(player.getUniqueId());
        reroll(player.getUniqueId());
    }

    public void clear() {
        activity.clear();
        pattern.clear();
    }

    /** 最後活動距今幾毫秒；沒有紀錄時視為剛活動。 */
    public long idleMillis(UUID id, long now) {
        Activity a = activity.get(id);
        return a == null ? 0 : now - a.last;
    }

    private void touch(UUID id, long now, boolean soft) {
        Activity a = activity.get(id);
        if (a != null && now - a.last >= THROTTLE_MS) {
            if (!soft) {
                a.softAt = 0L;
            } else {
                if (a.softAt == 0L) {
                    a.chainPrev = a.last;
                }
                a.softAt = now;
            }
            a.last = now;
        }
    }

    /** 被環境帶著走的狀態：這時的轉動或移動不代表玩家在操作。 */
    private static boolean passive(Player p) {
        if (p.isInsideVehicle() || p.isInWater() || p.isInLava() || p.isInBubbleColumn()) {
            return true;
        }
        return p.getFallDistance() > FALL_THRESHOLD && !p.isGliding() && !p.isFlying();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        track(e.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        activity.remove(e.getPlayer().getUniqueId());
        pattern.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        Location from = e.getFrom();
        Location to = e.getTo();
        float dYaw = Math.abs(wrap(to.getYaw() - from.getYaw()));
        float dPitch = Math.abs(to.getPitch() - from.getPitch());
        boolean looked = dYaw > 0f || dPitch > 0f;
        // 有按鍵事件時，純移動一律不看；最常見的情況在這裡直接返回
        if (!looked && inputSupported) {
            return;
        }
        Settings s = settings.get();
        boolean checkWalk = !inputSupported;
        boolean checkLook = looked && s.countLooking();
        if (!checkWalk && !checkLook) {
            return;
        }
        Activity a = activity.get(e.getPlayer().getUniqueId());
        if (a == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - a.last < THROTTLE_MS) {
            return;
        }
        Player p = e.getPlayer();
        if (now < a.ignoreLookUntil || passive(p)) {
            a.lookAccum = 0f;
            return;
        }
        if (checkWalk && p.isOnGround()) {
            double dx = to.getX() - from.getX();
            double dz = to.getZ() - from.getZ();
            if (dx * dx + dz * dz > 0.0004) {
                touch(p.getUniqueId(), now, false);
                a.lookAccum = 0f;
                // 舊版伺服器：以移動方向（8 個方位）當作動作種類
                int dir = (int) Math.floor((Math.atan2(dz, dx) + Math.PI) / (Math.PI / 4)) & 7;
                record(p, 0x2000 | dir, false, now);
                return;
            }
        }
        if (checkLook) {
            a.lookAccum += dYaw + dPitch;
            if (a.lookAccum >= s.lookThreshold()) {
                a.lookAccum = 0f;
                touch(p.getUniqueId(), now, false);
                // 以面向（8 個方位 × 上中下）當作動作種類
                int yaw = ((int) Math.floor((to.getYaw() % 360 + 360) % 360 / 45)) & 7;
                int pitch = to.getPitch() < -30 ? 0 : to.getPitch() > 30 ? 2 : 1;
                record(p, 0x3000 | (pitch << 3) | yaw, false, now);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        ignoreLook(id);
        Settings s = settings.get();
        String cause = e.getCause().name();
        if (!cause.equals("COMMAND") && !cause.equals("PLUGIN") && !cause.equals("UNKNOWN")) {
            return;
        }
        long now = System.currentTimeMillis();
        if (s.patternEnabled()) {
            pattern.teleported(id, now);
        }
        Activity a = activity.get(id);
        if (a == null) {
            return;
        }
        if (!s.teleportGuard()) {
            return;
        }
        long since = now - s.teleportWindowMs();
        // 造成這次傳送的「打指令、點背包、聊天」不算在玩：退回這一串開始前的時間
        // （例如先打 /warps 開選單再點選單傳送，兩下都撤銷）
        long softAt = a.softAt;
        if (softAt > 0 && softAt >= since) {
            a.last = a.chainPrev;
            a.softAt = 0L;
        }
        pattern.dropSoftSince(id, since);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent e) {
        ignoreLook(e.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent e) {
        ignoreLook(e.getPlayer().getUniqueId());
    }

    private void ignoreLook(UUID id) {
        Activity a = activity.get(id);
        if (a != null) {
            a.ignoreLookUntil = System.currentTimeMillis() + TELEPORT_IGNORE_MS;
            a.lookAccum = 0f;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChat(AsyncChatEvent e) {
        if (settings.get().countChat()) {
            long now = System.currentTimeMillis();
            UUID id = e.getPlayer().getUniqueId();
            touch(id, now, true);
            // 非同步事件：不讀玩家狀態；同一句話重複說算同一種
            if (settings.get().patternEnabled()) {
                pattern.action(id, ("chat:" + net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
                        .plainText().serialize(e.message())).hashCode(), true, now);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent e) {
        if (settings.get().countCommands()) {
            long now = System.currentTimeMillis();
            touch(e.getPlayer().getUniqueId(), now, true);
            record(e.getPlayer(), ("cmd:" + e.getMessage().toLowerCase(java.util.Locale.ROOT)).hashCode(), true, now);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClick(InventoryClickEvent e) {
        HumanEntity who = e.getWhoClicked();
        // 點到背包外（空白處）不算
        if (who instanceof Player p && e.getClickedInventory() != null) {
            long now = System.currentTimeMillis();
            touch(p.getUniqueId(), now, true);
            // 同一格、同一種點法算同一種動作
            record(p, 0x4000 | (Math.max(0, e.getRawSlot()) & 0xFF) << 4 | (e.getClick().ordinal() & 0xF), true, now);
        }
    }

    // ---- 在世界裡挖、放、攻擊（行為偵測用：在很多不同方塊上互動的人不像機器）

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        interact(e.getPlayer(), e.getBlock().getWorld().getUID().hashCode(),
                e.getBlock().getX(), e.getBlock().getY(), e.getBlock().getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        interact(e.getPlayer(), e.getBlock().getWorld().getUID().hashCode(),
                e.getBlock().getX(), e.getBlock().getY(), e.getBlock().getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof Player p) {
            Location loc = e.getEntity().getLocation(reuse);
            interact(p, loc.getWorld() == null ? 0 : loc.getWorld().getUID().hashCode(),
                    loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
            reuse.setWorld(null);
        }
    }

    private void interact(Player p, int worldHash, int x, int y, int z) {
        if (settings.get().patternEnabled()) {
            pattern.interact(p.getUniqueId(), PatternDetector.cell(x, y, z, 1, worldHash), System.currentTimeMillis());
        }
    }

    private static float wrap(float deg) {
        deg %= 360f;
        if (deg >= 180f) {
            deg -= 360f;
        } else if (deg < -180f) {
            deg += 360f;
        }
        return deg;
    }
}
