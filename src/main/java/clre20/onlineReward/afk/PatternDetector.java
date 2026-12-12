package clre20.onlineReward.afk;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 行為偵測：把多個訊號合成一個 0~100 的可疑分數，達到門檻（每位玩家每一輪會隨機浮動）就算掛機。
 *
 * <p>分數 = 位置可疑度 × 動作機械度 × 100，兩者都高才會高分（原地建築的人動作很雜、趕路的人位置不重複）。
 * <ul>
 *   <li>位置可疑度：取最高者 —— 重複經過已到過格子的比例、在水/氣泡柱/騎乘/墜落的被動移動比例
 *       （且也有在繞同樣的地方）、用指令或選單傳送的次數。剛傳送後的位置一律算重複。</li>
 *   <li>動作機械度：取最高者 —— 動作種類太少、間隔太規律（變異係數低）、按鍵順序一直循環
 *       （錄好一段操作重複播放）、和另一位玩家的動作時間點幾乎同步（同一個巨集控制多個帳號）。
 *       在很多不同的方塊上挖、放、攻擊會降低機械度（種田、蓋房子的人不會被誤判；刷石機只算同一格）。</li>
 * </ul>
 *
 * <p>每人固定大小的環形緩衝區，不會越存越多；判斷時使用重複利用的原始型別集合與緩衝區，不建立新物件。
 *
 * <p>這個類別在 AntiAFK 與 OnlineReward 內容相同（只有 package 不同），修改時兩邊一起改。
 */
public final class PatternDetector {

    /** 位置最多保留幾秒（掛機門檻更長時只看最近這段）。 */
    public static final int MAX_SAMPLES = 1800;
    private static final int MAX_ACTIONS = 64;
    private static final int MAX_INTERACTS = 64;
    private static final int MAX_TELEPORTS = 16;
    /** 位置資料至少要涵蓋判斷區間的這個比例才判斷（剛上線的人不判斷）。 */
    private static final double MIN_COVERAGE = 0.6;
    /** 間隔小於這個值的連續動作算同一下。 */
    private static final long BURST_MS = 2000L;
    /** 兩位玩家的動作相差這麼多毫秒以內算同時。 */
    private static final long SYNC_MS = 150L;
    /** 同步、循環比對至少要這麼多個動作。 */
    private static final int MIN_SEQ_ACTIONS = 8;
    /** 在這麼多個不同方塊上互動，機械度降為 0。 */
    private static final int INTERACT_FULL = 20;

    /**
     * 判斷結果。
     *
     * @param location   位置可疑度 0~1
     * @param mechanical 動作機械度 0~1（已扣掉互動）
     * @param score      可疑分數 0~100
     * @param threshold  這一輪的門檻（已含浮動）
     */
    public record Result(boolean enough, double revisit, double passive, int teleports,
                         int kinds, int actions, double cv, double sequence, double sync, UUID syncWith,
                         int interactions, double location, double mechanical, int score, int threshold) {

        public boolean afk() {
            return enough && score >= threshold;
        }

        public boolean suspicious() {
            return enough && location >= 0.5;
        }
    }

    private static final class Track {
        final long[] cells = new long[MAX_SAMPLES];
        final boolean[] passive = new boolean[MAX_SAMPLES];
        final boolean[] teleported = new boolean[MAX_SAMPLES];
        int head;
        int count;
        final long[] aTime = new long[MAX_ACTIONS];
        final int[] aKind = new int[MAX_ACTIONS];
        final boolean[] aSoft = new boolean[MAX_ACTIONS];
        int aHead;
        int aCount;
        final long[] iTime = new long[MAX_INTERACTS];
        final long[] iKey = new long[MAX_INTERACTS];
        int iHead;
        int iCount;
        final long[] tTime = new long[MAX_TELEPORTS];
        int tHead;
        int tCount;
    }

    private final Map<UUID, Track> tracks = new ConcurrentHashMap<>();
    /** evaluate 用的暫存（只在主執行緒使用，重複利用）。 */
    private final LongSet seen = new LongSet(MAX_SAMPLES);
    private final int[] kindBuf = new int[MAX_ACTIONS];
    private final int[] seqBuf = new int[MAX_ACTIONS];
    private final long[] timeBuf = new long[MAX_ACTIONS];
    private final long[] otherBuf = new long[MAX_ACTIONS];
    private final long[] interactBuf = new long[MAX_INTERACTS];

    public void reset(UUID id) {
        tracks.put(id, new Track());
    }

    public void remove(UUID id) {
        tracks.remove(id);
    }

    public void clear() {
        tracks.clear();
    }

    /** 主執行緒，每秒一次：記下所在格子、是否被動、是否剛傳送。 */
    public void sample(UUID id, long cell, boolean passive, boolean teleported) {
        Track t = tracks.get(id);
        if (t == null) {
            return;
        }
        t.cells[t.head] = cell;
        t.passive[t.head] = passive;
        t.teleported[t.head] = teleported;
        t.head = (t.head + 1) % MAX_SAMPLES;
        if (t.count < MAX_SAMPLES) {
            t.count++;
        }
    }

    /** 格子編號：座標除以 cellSize 後打包，再混入世界。 */
    public static long cell(double x, double y, double z, int cellSize, int worldHash) {
        long cx = Math.floorDiv((long) Math.floor(x), cellSize);
        long cy = Math.floorDiv((long) Math.floor(y), cellSize);
        long cz = Math.floorDiv((long) Math.floor(z), cellSize);
        long key = ((cx & 0x3FFFFFFL) << 38) | ((cz & 0x3FFFFFFL) << 12) | (cy & 0xFFFL);
        return key ^ (worldHash * 0x9E3779B97F4A7C15L);
    }

    /**
     * 記下一個「算在玩」的動作（任何執行緒）。同種動作一秒內只記一次。
     *
     * @param kind 動作種類（同一種按鍵組合、同一格背包、同一句聊天是同一種）
     * @param soft 是不是可能用來觸發傳送的動作（打指令、點背包、聊天）
     */
    public void action(UUID id, int kind, boolean soft, long now) {
        Track t = tracks.get(id);
        if (t == null) {
            return;
        }
        synchronized (t) {
            if (t.aCount > 0) {
                int last = (t.aHead - 1 + MAX_ACTIONS) % MAX_ACTIONS;
                if (t.aKind[last] == kind && now - t.aTime[last] < 1000L) {
                    return;
                }
            }
            t.aTime[t.aHead] = now;
            t.aKind[t.aHead] = kind;
            t.aSoft[t.aHead] = soft;
            t.aHead = (t.aHead + 1) % MAX_ACTIONS;
            if (t.aCount < MAX_ACTIONS) {
                t.aCount++;
            }
        }
    }

    /** 撤銷 since 之後記下的「打指令、點背包、聊天」動作（它們造成了傳送）。 */
    public void dropSoftSince(UUID id, long since) {
        Track t = tracks.get(id);
        if (t == null) {
            return;
        }
        synchronized (t) {
            while (t.aCount > 0) {
                int last = (t.aHead - 1 + MAX_ACTIONS) % MAX_ACTIONS;
                if (t.aTime[last] < since || !t.aSoft[last]) {
                    return;
                }
                t.aHead = last;
                t.aCount--;
            }
        }
    }

    /** 主執行緒：在某個方塊上挖、放或攻擊（key 為方塊座標）。 */
    public void interact(UUID id, long key, long now) {
        Track t = tracks.get(id);
        if (t == null) {
            return;
        }
        int last = (t.iHead - 1 + MAX_INTERACTS) % MAX_INTERACTS;
        if (t.iCount > 0 && t.iKey[last] == key) {
            t.iTime[last] = now;
            return;
        }
        t.iTime[t.iHead] = now;
        t.iKey[t.iHead] = key;
        t.iHead = (t.iHead + 1) % MAX_INTERACTS;
        if (t.iCount < MAX_INTERACTS) {
            t.iCount++;
        }
    }

    /** 主執行緒：用指令、選單或插件傳送了一次。 */
    public void teleported(UUID id, long now) {
        Track t = tracks.get(id);
        if (t == null) {
            return;
        }
        t.tTime[t.tHead] = now;
        t.tHead = (t.tHead + 1) % MAX_TELEPORTS;
        if (t.tCount < MAX_TELEPORTS) {
            t.tCount++;
        }
    }

    /** 最近 windowMillis 內按過的按鍵位元（OR 起來），給抽查避開玩家本來就在按的動作。 */
    public int recentInputBits(UUID id, long now, long windowMillis) {
        Track t = tracks.get(id);
        if (t == null) {
            return 0;
        }
        int bits = 0;
        synchronized (t) {
            for (int i = 0; i < t.aCount; i++) {
                int idx = (t.aHead - 1 - i + MAX_ACTIONS) % MAX_ACTIONS;
                if (now - t.aTime[idx] > windowMillis) {
                    break;
                }
                if ((t.aKind[idx] & 0xF000) == 0x1000) {
                    bits |= t.aKind[idx] & 0x7F;
                }
            }
        }
        return bits;
    }

    /**
     * 主執行緒：判斷最近 windowMillis 內的行為。
     *
     * @param threshold 這一輪的分數門檻（已含浮動）
     */
    public Result evaluate(UUID id, long now, long windowMillis, int threshold) {
        Track t = tracks.get(id);
        if (t == null) {
            return new Result(false, 0, 0, 0, 0, 0, Double.NaN, 0, 0, null, 0, 0, 0, 0, threshold);
        }
        int window = (int) Math.min(MAX_SAMPLES, Math.max(1, windowMillis / 1000L));
        int n = Math.min(t.count, window);
        boolean enough = n >= window * MIN_COVERAGE;

        // ---- 位置
        double revisit = 0;
        double passive = 0;
        if (n > 0) {
            seen.clear();
            int revisits = 0;
            int passives = 0;
            int start = (t.head - n + MAX_SAMPLES) % MAX_SAMPLES;
            for (int i = 0; i < n; i++) {
                int idx = (start + i) % MAX_SAMPLES;
                // 剛傳送到的位置不算新地方，但仍記下來，之後再回來也算重複
                if (!seen.add(t.cells[idx]) || t.teleported[idx]) {
                    revisits++;
                }
                if (t.passive[idx]) {
                    passives++;
                }
            }
            revisit = (double) revisits / n;
            passive = (double) passives / n;
        }
        int teleports = 0;
        for (int i = 0; i < t.tCount; i++) {
            if (now - t.tTime[i] <= windowMillis) {
                teleports++;
            }
        }
        int interactions = 0;
        for (int i = 0; i < t.iCount; i++) {
            int idx = (t.iHead - 1 - i + MAX_INTERACTS) % MAX_INTERACTS;
            if (now - t.iTime[idx] > windowMillis) {
                continue;
            }
            long key = t.iKey[idx];
            boolean known = false;
            for (int k = 0; k < interactions; k++) {
                if (interactBuf[k] == key) {
                    known = true;
                    break;
                }
            }
            if (!known) {
                interactBuf[interactions++] = key;
            }
        }

        // ---- 動作
        int actions = 0;
        int kinds = 0;
        double cv = Double.NaN;
        synchronized (t) {
            long prev = -1;
            double sum = 0;
            double sumSq = 0;
            int intervals = 0;
            int start = (t.aHead - t.aCount + MAX_ACTIONS) % MAX_ACTIONS;
            for (int i = 0; i < t.aCount; i++) {
                int idx = (start + i) % MAX_ACTIONS;
                if (now - t.aTime[idx] > windowMillis) {
                    continue;
                }
                int kind = t.aKind[idx];
                seqBuf[actions] = kind;
                timeBuf[actions] = t.aTime[idx];
                actions++;
                boolean known = false;
                for (int k = 0; k < kinds; k++) {
                    if (kindBuf[k] == kind) {
                        known = true;
                        break;
                    }
                }
                if (!known) {
                    kindBuf[kinds++] = kind;
                }
                if (prev >= 0) {
                    double d = t.aTime[idx] - prev;
                    if (d >= BURST_MS) {
                        sum += d;
                        sumSq += d * d;
                        intervals++;
                    }
                }
                prev = t.aTime[idx];
            }
            if (intervals >= 3 && sum > 0) {
                double mean = sum / intervals;
                double variance = Math.max(0, sumSq / intervals - mean * mean);
                cv = Math.sqrt(variance) / mean;
            }
        }
        double sequence = sequenceRepeat(actions);
        UUID syncWith = null;
        double sync = 0;
        if (actions >= MIN_SEQ_ACTIONS) {
            for (Map.Entry<UUID, Track> e : tracks.entrySet()) {
                if (e.getKey().equals(id)) {
                    continue;
                }
                double r = syncRatio(e.getValue(), actions, now, windowMillis);
                if (r > sync) {
                    sync = r;
                    syncWith = e.getKey();
                }
            }
        }

        // ---- 分數
        double sRevisit = ramp(revisit, 0.5, 0.8);
        double sPassive = revisit >= 0.5 ? ramp(passive, 0.5, 0.8) : 0;
        double sTeleport = ramp(teleports, 2, 6);
        double location = Math.max(sRevisit, Math.max(sPassive, sTeleport));

        double sKinds = actions == 0 ? 0 : kinds <= 2 ? 1 : kinds == 3 ? 0.6 : kinds == 4 ? 0.3 : 0;
        double sRegular = Double.isNaN(cv) ? 0 : 1 - ramp(cv, 0.15, 0.45);
        double sSequence = ramp(sequence, 0.6, 0.9);
        double sSync = ramp(sync, 0.5, 0.8);
        double mechanical = Math.max(Math.max(sKinds, sRegular), Math.max(sSequence, sSync));
        mechanical *= 1 - Math.min(1.0, (double) interactions / INTERACT_FULL);

        int score = (int) Math.round(100 * location * mechanical);
        return new Result(enough, revisit, passive, teleports, kinds, actions, cv, sequence, sync, syncWith,
                interactions, location, mechanical, score, threshold);
    }

    /**
     * 按鍵順序循環的程度：找一個週期 p，讓第 i 個動作和第 i-p 個一樣的比例最高。
     * 循環單位至少要有 3 種不同動作（「走、停、走、停」這種正常操作不算）。
     */
    private double sequenceRepeat(int n) {
        if (n < MIN_SEQ_ACTIONS) {
            return 0;
        }
        double best = 0;
        int maxPeriod = Math.min(16, n / 3);
        for (int p = 3; p <= maxPeriod; p++) {
            int distinct = 0;
            for (int i = n - p; i < n; i++) {
                boolean dup = false;
                for (int j = n - p; j < i; j++) {
                    if (seqBuf[j] == seqBuf[i]) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    distinct++;
                }
            }
            if (distinct < 3) {
                continue;
            }
            int match = 0;
            for (int i = p; i < n; i++) {
                if (seqBuf[i] == seqBuf[i - p]) {
                    match++;
                }
            }
            best = Math.max(best, (double) match / (n - p));
        }
        return best;
    }

    /** 本玩家的動作（timeBuf 前 n 筆）有多少比例和 other 的某個動作幾乎同時。 */
    private double syncRatio(Track other, int n, long now, long windowMillis) {
        // 動作太少、或最近都沒動作的玩家直接跳過（不用鎖、不用複製）
        if (other.aCount < MIN_SEQ_ACTIONS
                || now - other.aTime[(other.aHead - 1 + MAX_ACTIONS) % MAX_ACTIONS] > windowMillis) {
            return 0;
        }
        int m = 0;
        synchronized (other) {
            int start = (other.aHead - other.aCount + MAX_ACTIONS) % MAX_ACTIONS;
            for (int i = 0; i < other.aCount; i++) {
                int idx = (start + i) % MAX_ACTIONS;
                if (now - other.aTime[idx] <= windowMillis) {
                    otherBuf[m++] = other.aTime[idx];
                }
            }
        }
        if (m < MIN_SEQ_ACTIONS) {
            return 0;
        }
        int matched = 0;
        int j = 0;
        for (int i = 0; i < n; i++) {
            long ti = timeBuf[i];
            while (j < m && otherBuf[j] < ti - SYNC_MS) {
                j++;
            }
            if (j < m && otherBuf[j] <= ti + SYNC_MS) {
                matched++;
            }
        }
        return (double) matched / n;
    }

    /** 把 v 從 [lo, hi] 線性對應到 [0, 1]。 */
    private static double ramp(double v, double lo, double hi) {
        if (v <= lo) {
            return 0;
        }
        if (v >= hi) {
            return 1;
        }
        return (v - lo) / (hi - lo);
    }

    /** 開放定址的 long 集合，清空只重設已用過的格子，不配置新物件。 */
    private static final class LongSet {
        private final long[] keys;
        private final boolean[] used;
        private final int[] touched;
        private final int mask;
        private int size;

        LongSet(int capacity) {
            int cap = Integer.highestOneBit(Math.max(2, capacity) * 2 - 1) << 1;
            keys = new long[cap];
            used = new boolean[cap];
            touched = new int[capacity];
            mask = cap - 1;
        }

        void clear() {
            for (int i = 0; i < size; i++) {
                used[touched[i]] = false;
            }
            size = 0;
        }

        /** @return 是否為新加入的值 */
        boolean add(long key) {
            int i = (int) (key ^ (key >>> 32)) * 0x9E3779B9 & mask;
            while (used[i]) {
                if (keys[i] == key) {
                    return false;
                }
                i = (i + 1) & mask;
            }
            if (size >= touched.length) {
                return true;
            }
            used[i] = true;
            keys[i] = key;
            touched[size++] = i;
            return true;
        }
    }
}
