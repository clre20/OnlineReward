package clre20.onlineReward.update;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 檢查 GitHub 最新正式 Release（/releases/latest 不含草稿與預覽版）。
 * 結果快取 10 分鐘（失敗 1 分鐘），不定時輪詢；同時多個請求只會送出一次。
 * 所有網路工作都在傳入的單一執行緒上。
 */
public final class UpdateChecker {

    public enum Status { NEW, LATEST, DEV, NONE, FAILED }

    public record Result(Status status, String current, String latest, String url, String error) {
    }

    private static final String REPO = "clre20/OnlineReward";
    private static final String RELEASES_URL = "https://github.com/clre20/OnlineReward/releases/latest";
    private static final long CACHE_MS = 10 * 60_000L;
    private static final long FAIL_CACHE_MS = 60_000L;

    private final String current;
    private final ExecutorService executor;

    private Result cached;
    private long cachedUntil;
    private CompletableFuture<Result> inFlight;

    public UpdateChecker(String current, ExecutorService executor) {
        this.current = current;
        this.executor = executor;
    }

    /** 回傳結果（快取有效時直接用快取）。完成回呼在網路執行緒上，呼叫端要自己切回主執行緒。 */
    public synchronized CompletableFuture<Result> check() {
        long now = System.currentTimeMillis();
        if (cached != null && now < cachedUntil) {
            return CompletableFuture.completedFuture(cached);
        }
        if (inFlight != null) {
            return inFlight;
        }
        CompletableFuture<Result> f = fetchAsync();
        inFlight = f;
        f.whenComplete((r, t) -> {
            synchronized (UpdateChecker.this) {
                Result res = r != null ? r : new Result(Status.FAILED, current, null, RELEASES_URL,
                        t == null ? "unknown" : t.getClass().getSimpleName());
                cached = res;
                cachedUntil = System.currentTimeMillis()
                        + (res.status() == Status.FAILED ? FAIL_CACHE_MS : CACHE_MS);
                inFlight = null;
            }
        });
        return f;
    }

    /** 讀 github.com 的轉址取得最新版本（不走 api.github.com，不受每小時 60 次限制；用虛擬執行緒）。 */
    private CompletableFuture<Result> fetchAsync() {
        return UpdateLookup.latest(REPO, "OnlineReward/" + current).handle((latest, err) -> {
            if (err != null) {
                Throwable c = err.getCause() != null ? err.getCause() : err;
                return new Result(Status.FAILED, strip(current), null, RELEASES_URL, c.getClass().getSimpleName());
            }
            if (latest == null) {
                return new Result(Status.NONE, strip(current), null, RELEASES_URL, null);
            }
            int cmp = compare(strip(current), latest);
            Status st = cmp < 0 ? Status.NEW : cmp > 0 ? Status.DEV : Status.LATEST;
            return new Result(st, strip(current), latest, "https://github.com/" + REPO + "/releases/tag/v" + latest, null);
        });
    }

    static String strip(String v) {
        v = v.trim();
        return (v.startsWith("v") || v.startsWith("V")) ? v.substring(1) : v;
    }

    /** 版本比較（預發布版本比正式版舊）。 */
    static int compare(String a, String b) {
        return UpdateLookup.compare(a, b);
    }
}
