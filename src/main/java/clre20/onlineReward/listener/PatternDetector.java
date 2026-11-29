package clre20.onlineReward.listener;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 行為偵測：抓「機關＋連點器」這類掛機（例如水流轉圈、氣泡柱＋虛空送回的循環，再每隔一段時間點一下）。
 *
 * <p>兩個條件同時成立才算掛機：
 * <ol>
 *   <li>位置可疑：一直經過已經到過的格子（重複經過比例高），或大部分時間在被動移動（水、氣泡柱、騎乘、墜落、剛傳送）
 *       而且也有一定程度在繞同樣的地方（直線游泳、坐船趕路不算）。</li>
 *   <li>動作機械式：算在玩的動作種類太少，或間隔太規律（2 秒內的連續動作算同一下，連點器的「按下、放開」不會拉開間隔）。</li>
 * </ol>
 * 只有其中一個成立時照常算在玩（例如原地建築的人動作很雜，游泳趕路的人不會一直經過同樣的格子）。
 *
 * <p>每人固定大小的環形緩衝區，不會越存越多；位置每秒記一筆（只存格子編號與是否被動），
 * 判斷只在發放與查詢狀態時進行。
 */
public final class PatternDetector {

    /** 位置最多保留幾秒（掛機門檻更長時只看最近這段）。 */
    public static final int MAX_SAMPLES = 1800;
    private static final int MAX_ACTIONS = 64;
    /** 位置資料至少要涵蓋判斷區間的這個比例才判斷（剛上線的人不判斷）。 */
    private static final double MIN_COVERAGE = 0.6;
    /** 只靠「被動移動比例」判定可疑時，重複經過比例至少要這麼高（排除直線游泳、坐船趕路）。 */
    private static final double PASSIVE_MIN_REVISIT = 0.5;
    /** 間隔小於這個值的連續動作算同一下。 */
    private static final long BURST_MS = 2000L;

    /** 判斷結果（給發放與 /orw status 使用）。 */
    public record Result(boolean enough, double revisit, double passive, int kinds, int actions, double cv,
                         boolean allPassive, boolean suspicious, boolean mechanical) {

        public boolean afk() {
            return suspicious && mechanical;
        }
    }

    /** 判斷門檻（config.yml 的 afk.pattern-detection）。 */
    public record Settings(double revisitRatio, double passiveRatio, int minKinds, double regularity) {
    }

    private static final class Track {
        final long[] cells = new long[MAX_SAMPLES];
        final boolean[] passive = new boolean[MAX_SAMPLES];
        int head;
        int count;
        final long[] aTime = new long[MAX_ACTIONS];
        final int[] aKind = new int[MAX_ACTIONS];
        final boolean[] aPassive = new boolean[MAX_ACTIONS];
        int aHead;
        int aCount;
    }

    private final Map<UUID, Track> tracks = new ConcurrentHashMap<>();

    public void reset(UUID id) {
        tracks.put(id, new Track());
    }

    public void remove(UUID id) {
        tracks.remove(id);
    }

    public void clear() {
        tracks.clear();
    }

    /** 主執行緒，每秒一次：記下所在格子與是否被動。 */
    public void sample(UUID id, long cell, boolean passive) {
        Track t = tracks.get(id);
        if (t == null) {
            return;
        }
        t.cells[t.head] = cell;
        t.passive[t.head] = passive;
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
     * @param kind    動作種類（同一種按鍵組合、同一格背包、同一句聊天是同一種）
     * @param passive 發生時是否在被動移動
     */
    public void action(UUID id, int kind, boolean passive, long now) {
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
            t.aPassive[t.aHead] = passive;
            t.aHead = (t.aHead + 1) % MAX_ACTIONS;
            if (t.aCount < MAX_ACTIONS) {
                t.aCount++;
            }
        }
    }

    /** 主執行緒：判斷最近 windowMillis 內的行為。 */
    public Result evaluate(UUID id, long now, long windowMillis, Settings s) {
        Track t = tracks.get(id);
        if (t == null) {
            return new Result(false, 0, 0, 0, 0, Double.NaN, false, false, false);
        }
        int window = (int) Math.min(MAX_SAMPLES, Math.max(1, windowMillis / 1000L));
        int n = Math.min(t.count, window);
        boolean enough = n >= window * MIN_COVERAGE;

        double revisit = 0;
        double passive = 0;
        if (n > 0) {
            Set<Long> seen = new HashSet<>(n * 2);
            int revisits = 0;
            int passives = 0;
            int start = (t.head - n + MAX_SAMPLES) % MAX_SAMPLES;
            for (int i = 0; i < n; i++) {
                int idx = (start + i) % MAX_SAMPLES;
                if (!seen.add(t.cells[idx])) {
                    revisits++;
                }
                if (t.passive[idx]) {
                    passives++;
                }
            }
            revisit = (double) revisits / n;
            passive = (double) passives / n;
        }

        int actions = 0;
        int kinds;
        boolean allPassive = true;
        double cv = Double.NaN;
        synchronized (t) {
            Set<Integer> kindSet = new HashSet<>();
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
                actions++;
                kindSet.add(t.aKind[idx]);
                allPassive &= t.aPassive[idx];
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
            kinds = kindSet.size();
            if (intervals >= 3 && sum > 0) {
                double mean = sum / intervals;
                double variance = Math.max(0, sumSq / intervals - mean * mean);
                cv = Math.sqrt(variance) / mean;
            }
        }
        if (actions == 0) {
            allPassive = false;
        }

        boolean suspicious = enough && (revisit >= s.revisitRatio()
                || (passive >= s.passiveRatio() && revisit >= PASSIVE_MIN_REVISIT));
        boolean mechanical = actions > 0
                && (kinds <= s.minKinds() || (!Double.isNaN(cv) && cv <= s.regularity()));
        return new Result(enough, revisit, passive, kinds, actions, cv, allPassive, suspicious, mechanical);
    }
}
