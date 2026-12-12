package clre20.onlineReward.afk;

import com.destroystokyo.paper.event.player.PlayerJumpEvent;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 抽查：行為偵測判定可疑時，先要求玩家在時限內做一個隨機指定的動作（蹲兩下、跳兩下、抬頭、低頭），
 * 做到就算真人，做不到才算掛機。會避開玩家最近本來就在按的按鍵，巨集剛好碰對的機會很低。
 *
 * <p>只在主執行緒使用；每秒檢查一次逾時，沒有進行中的抽查時幾乎沒有成本。
 *
 * <p>這個類別在 AntiAFK 與 OnlineReward 內容相同（只有 package 不同），修改時兩邊一起改。
 */
public final class Challenge implements Listener {

    /** 要求的動作。 */
    public enum Type {
        SNEAK, JUMP, LOOK_UP, LOOK_DOWN
    }

    /** 顯示文字由各插件自己的 messages.yml 提供。 */
    public interface Texts {
        void prompt(Player player, Type type, int seconds);

        void passed(Player player);

        void failed(Player player);
    }

    private static final int REPEAT = 2;
    private static final float LOOK_PITCH = 60f;
    /** 開始後這麼久內的動作不算（避免剛好在按） */
    private static final long ARM_MS = 300L;
    /** 按鍵位元：蹲、跳（與 AfkTracker 的按鍵種類相同） */
    private static final int BIT_JUMP = 1 << 4;
    private static final int BIT_SNEAK = 1 << 5;

    private static final class Pending {
        Type type;
        long start;
        long deadline;
        int progress;
        Runnable onPass;
        Runnable onFail;
    }

    private final Plugin plugin;
    private final AfkTracker tracker;
    private final Texts texts;
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    private BukkitTask task;

    public Challenge(Plugin plugin, AfkTracker tracker, Texts texts) {
        this.plugin = plugin;
        this.tracker = tracker;
        this.texts = texts;
    }

    public void register() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::checkTimeouts, 20L, 20L);
    }

    public void clear() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        pending.clear();
    }

    public boolean active(UUID id) {
        return pending.containsKey(id);
    }

    /**
     * 開始抽查；已在抽查中就不重複開始。
     *
     * @param onPass 通過時（主執行緒）
     * @param onFail 逾時時（主執行緒）；玩家離線不會呼叫
     */
    public void start(Player player, long timeoutMs, Runnable onPass, Runnable onFail) {
        UUID id = player.getUniqueId();
        if (pending.containsKey(id)) {
            return;
        }
        long now = System.currentTimeMillis();
        int bits = tracker.recentInputBits(id, now, Math.max(60_000L, timeoutMs * 4));
        float pitch = player.getLocation().getPitch();
        List<Type> choices = new ArrayList<>(4);
        if ((bits & BIT_SNEAK) == 0) {
            choices.add(Type.SNEAK);
        }
        if ((bits & BIT_JUMP) == 0) {
            choices.add(Type.JUMP);
        }
        if (pitch > -LOOK_PITCH) {
            choices.add(Type.LOOK_UP);
        }
        if (pitch < LOOK_PITCH) {
            choices.add(Type.LOOK_DOWN);
        }
        Pending p = new Pending();
        p.type = choices.get(ThreadLocalRandom.current().nextInt(choices.size()));
        p.start = now;
        p.deadline = now + timeoutMs;
        p.onPass = onPass;
        p.onFail = onFail;
        pending.put(id, p);
        texts.prompt(player, p.type, (int) ((timeoutMs + 999L) / 1000L));
    }

    private void checkTimeouts() {
        if (pending.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        List<Runnable> fails = null;
        Iterator<Map.Entry<UUID, Pending>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Pending> e = it.next();
            if (now < e.getValue().deadline) {
                continue;
            }
            it.remove();
            Player player = Bukkit.getPlayer(e.getKey());
            if (player != null) {
                texts.failed(player);
                if (fails == null) {
                    fails = new ArrayList<>();
                }
                fails.add(e.getValue().onFail);
            }
        }
        if (fails != null) {
            for (Runnable r : fails) {
                r.run();
            }
        }
    }

    private void progress(Player player, Type type) {
        Pending p = pending.get(player.getUniqueId());
        if (p == null || p.type != type || System.currentTimeMillis() - p.start < ARM_MS) {
            return;
        }
        if (type == Type.SNEAK || type == Type.JUMP) {
            if (++p.progress < REPEAT) {
                return;
            }
        }
        pending.remove(player.getUniqueId());
        texts.passed(player);
        p.onPass.run();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSneak(PlayerToggleSneakEvent e) {
        if (e.isSneaking() && !pending.isEmpty()) {
            progress(e.getPlayer(), Type.SNEAK);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onJump(PlayerJumpEvent e) {
        if (!pending.isEmpty()) {
            progress(e.getPlayer(), Type.JUMP);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (pending.isEmpty() || !e.hasChangedOrientation()) {
            return;
        }
        float pitch = e.getTo().getPitch();
        if (pitch <= -LOOK_PITCH) {
            progress(e.getPlayer(), Type.LOOK_UP);
        } else if (pitch >= LOOK_PITCH) {
            progress(e.getPlayer(), Type.LOOK_DOWN);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        pending.remove(e.getPlayer().getUniqueId());
    }
}
