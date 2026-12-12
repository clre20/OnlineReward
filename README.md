# OnlineReward

定時給真的在玩的線上玩家發獎勵的輕量插件。每隔固定時間，全服同時發放一次，可以發錢、給物品、執行指令，或一起給；掛機的玩家領不到，還可以設定每日次數上限與不發放的世界。

> **版本檢查提示**：若伺服器有安裝 [HttpHub](https://github.com/clre20/HttpHub)，本插件自動由 HttpHub 集中處理版本檢查與管理員登入通知，避免各插件自開連線與背景執行緒。

## 功能特性

- **定時發放**
  - 全服同一時間發放，預設每 10 分鐘 5 元，間隔與金額都可在 config.yml 修改
  - 以實際時間計算，伺服器卡頓時不會延後
- **指令獎勵**
  - 每次發放時以後台身分執行你設定的指令，可用 `{player}`、`{uuid}`、`{world}`
  - 可以「5 元再加 1 鐵錠」，也可以把金額設 0「只給 1 鑽石」
  - 人多時分散到幾個 tick 執行，不會一次卡住伺服器
- **物品獎勵**（保留完整 NBT／元件）
  - 手拿物品輸入 `/orw item add <名稱>`，附魔、自訂名稱、Lore 等全部保留，存到 `items/` 資料夾（可用子資料夾分類，例如 `vip/劍`）
  - 也可以在 config.yml 的 `reward.items` 用 /give 格式寫，例如 `diamond_sword[enchantments={sharpness:5}] 1`
  - 數量超過一疊上限（例如 128 顆鑽石）會自動拆成多疊再發放
  - 背包放不下的掉在玩家腳下，只有他自己撿得起來
- **掛機判定**（只算真的在玩）
  - 一段時間（預設 5 分鐘）沒有真的在玩就不發，並簡短提示玩家
  - 算在玩：按鍵（走、跳、蹲、衝刺）、點背包或容器裡的物品、聊天（可關閉）
  - 不算：被水流沖、墜落、被推、騎乘、空中揮手、點方塊或實體；打指令預設不算（可在 `afk.count-commands` 開啟）；掛機池與墜落機關無效
  - 可選擇只轉視角也算；就算開啟，在水裡、墜落、騎乘、剛傳送後的轉動仍然不算
  - **傳送防護**：抓「巨集定時打 `/home`、`/warp`、`/tp` 或點選單傳送」來假裝在玩。傳送前幾秒內那一串打指令、點背包、聊天都不算，剛傳送到的位置也不算新地方
  - **行為偵測**：抓「機關＋連點器」掛機（水流轉圈、氣泡柱＋虛空送回的循環，再隔一段時間點一下）。位置一直重複或大多在被動移動，而且動作單調、規律時，這段時間的動作不算在玩；原地建築、游泳趕路的人不會被誤判。門檻可在 `afk.pattern-detection` 調整，管理員用 `/orw status <玩家>` 可以看到每位玩家的實際數值
  - **可疑分數**：多個訊號合成 0~100 分，也抓得到重複播放錄好的操作、同一個巨集同步控制多個分身；在很多不同方塊上挖、放、攻擊會降低分數
  - **門檻浮動**：每位玩家每次發放的掛機時間與分數門檻都會隨機浮動，巨集抓不到確切的門檻
  - **抽查**：分數可疑時先要求玩家做一個隨機動作（蹲兩下、跳兩下、抬頭、低頭），做到就補發這一次的獎勵
  - 判定算法與 [AntiAFK](https://github.com/clre20/AntiAFK) 相同
- **每日上限**（預設不限）
  - 以次數計算，達到上限時提示一次
  - 每天 00:00（伺服器時區）重置，重啟後保留當天紀錄
- **不發放的世界**：世界名稱不分大小寫
- **經濟**：透過 Vault，支援 TheosisEconomy 等任何 Vault 經濟插件；金額顯示格式由經濟插件決定。只用指令或物品獎勵時不需要 Vault
- **基岩版**：Geyser 玩家照常領取
- **自訂文字**：所有訊息都在 messages.yml，支援 `&` 顏色碼與 `&#RRGGBB`
- **自動補齊設定**：啟動與重載時補上缺少的項目，保留你的值與註解；格式壞掉時備份並暫用預設值
- **檢查更新**：啟動時背景檢查 GitHub Releases，管理員登入 3 秒後提醒；結果快取 10 分鐘，不輪詢

## 指令與權限

完整指令為 `/onlinereward`，別名 `/orw`。

| 指令 | 說明 | 執行端 | 權限節點 | 預設 |
|---|---|---|---|---|
| `/orw`、`/orw help` | 顯示有權限的指令 | 玩家／後台 | `onlinereward.help` | 所有人 |
| `/orw status [玩家]` | 下次發放時間、自己或指定玩家狀態（在線、世界、掛機、行為偵測、今日領取、領取資格） | 玩家／後台 | `onlinereward.status`（查他人需 `onlinereward.status.others`） | 所有人（查他人 OP） |
| `/orw item add <名稱> [數量]` | 把主手物品加入物品獎勵（完整 NBT） | 玩家 | `onlinereward.item` | OP |
| `/orw item remove <名稱>`、`/orw item list` | 移除、列出物品獎勵 | 玩家／後台 | `onlinereward.item` | OP |
| `/orw item give <名稱> [玩家]` | 直接給一份物品獎勵（測試用，不計入每日次數） | 玩家／後台 | `onlinereward.item` | OP |
| `/orw version` | 顯示版本並檢查更新 | 玩家／後台 | `onlinereward.version` | OP |
| `/orw reload` | 重新載入並補齊 config.yml、messages.yml | 玩家／後台 | `onlinereward.reload` | OP |
| — | 可以領取在線獎勵 | — | `onlinereward.receive` | 所有人 |
| — | 以上全部 | — | `onlinereward.admin` | OP |

> 有 `onlinereward.version` 的玩家在有新版本時，登入 3 秒後會收到提醒。

## 安裝

1. 要發錢時安裝 [Vault](https://www.spigotmc.org/resources/vault.34315/) 與一個 Vault 經濟插件（例如 TheosisEconomy）
2. 把 `OnlineReward-x.y.z.jar` 放進 `plugins/`
3. 重啟伺服器，視需要修改 `plugins/OnlineReward/config.yml` 後輸入 `/orw reload`

支援 Paper 1.21.x ～ 26.x（Java 21 以上，26.x 需要 Java 25）。

## 設定範例

### 1. 5 元再加 1 個鐵錠

```yaml
reward:
  amount: 5
  commands:
    - "minecraft:give {player} minecraft:iron_ingot 1"
```

### 2. 只給 1 個鑽石，不給錢

```yaml
reward:
  amount: 0
  commands:
    - "minecraft:give {player} minecraft:diamond 1"
```

只發指令時玩家看到的是 messages.yml 的 `reward.received-commands`，可以改成實際內容，例如 `"{prefix}&a在線獎勵 &b鑽石 x1"`。

### 3. 某些玩家不發

用權限插件拿掉該玩家或群組的 `onlinereward.receive`：

```bash
lp group default permission set onlinereward.receive true
lp group bot permission set onlinereward.receive false
```

## 設定檔

| 項目 | 說明 |
|---|---|
| `reward.interval-minutes` | 發放間隔（分鐘） |
| `reward.amount` | 每次用 Vault 發的金額；`0` 不發錢 |
| `reward.commands` | 每次發放時執行的指令 |
| `reward.items` | 每次發放時給的物品（/give 格式） |
| `reward.commands-per-tick` | 每 tick 最多執行幾條獎勵指令 |
| `reward.daily-max-times` | 每人每日最多領幾次（`0` 不限） |
| `reward.disabled-worlds` | 不發放的世界 |
| `reward.log-payout` | 每次發放時在後台記錄 |
| `afk.enabled`、`afk.minutes` | 掛機判定開關、幾分鐘沒在玩算掛機 |
| `afk.count-looking`、`afk.count-chat`、`afk.count-commands` | 轉視角、聊天、打指令算不算在玩 |
| `afk.look-threshold` | 轉視角要累積轉幾度才算一次（預設 30） |
| `afk.teleport-guard.enabled`、`afk.teleport-guard.window-seconds` | 傳送防護開關、傳送前幾秒內的動作不算（預設 5） |
| `afk.notify-player` | 掛機沒領到時是否提示玩家 |
| `afk.time-jitter` | 掛機時間每次隨機浮動 ±%（預設 20） |
| `afk.pattern-detection.*` | 行為偵測開關、可疑分數門檻（預設 60）與每次浮動（預設 10） |
| `afk.challenge.enabled`、`afk.challenge.timeout-seconds` | 抽查開關、時限（預設 30 秒） |
| `update-checker.check-on-startup`、`update-checker.notify-on-join` | 版本檢查 |

更新紀錄請見 [GitHub Releases](https://github.com/clre20/OnlineReward/releases)。

---

# OnlineReward

A lightweight plugin that rewards players who are actually playing, on a fixed schedule. Everyone online is paid at the same time: money, items, commands, or any mix; AFK players are skipped, and you can set a daily cap and worlds without rewards.

> **Update Checker**: When [HttpHub](https://github.com/clre20/HttpHub) is installed, update checks and admin join notices are handled centrally by HttpHub, so each plugin doesn't open its own connections and background threads.

## Features

- **Scheduled payout**
  - Everyone is paid at the same time, 5 money every 10 minutes by default; interval and amount are set in config.yml
  - Based on real time, so lag doesn't delay payouts
- **Command rewards**
  - Console commands run on every payout, with `{player}`, `{uuid}` and `{world}`
  - "5 money plus 1 iron ingot", or set the amount to 0 to "only give 1 diamond"
  - Spread over several ticks when many players are online, so the server never stalls at once
- **Item rewards** (full NBT / components kept)
  - Hold an item and run `/orw item add <name>`; enchantments, custom names, lore and everything else are kept, saved to the `items/` folder (sub-folders work, e.g. `vip/sword`)
  - Or write them in /give format under `reward.items` in config.yml, e.g. `diamond_sword[enchantments={sharpness:5}] 1`
  - Amounts larger than one stack (for example 128 diamonds) are split into several stacks before giving
  - Items that don't fit drop at the player's feet, and only that player can pick them up
- **AFK detection** (real play only)
  - No payout (with a short notice) after a while without real play (5 minutes by default)
  - Counts as playing: key presses (move, jump, sneak, sprint), clicking items in inventories or containers, chat (can be turned off)
  - Doesn't count: being carried by water, falling, being pushed, riding, swinging at air, clicking blocks or entities; commands don't count by default (`afk.count-commands`); AFK pools and fall machines don't work
  - Camera movement alone can be made to count; even then, turning in water, while falling, riding or right after a teleport doesn't count
  - **Teleport guard**: catches macros that run `/home`, `/warp`, `/tp` or click teleport menus on a timer. The commands, clicks and chat right before a teleport don't count, and the place you land doesn't count as a new location
  - **Pattern detection**: catches "machine + auto-clicker" AFK setups (water loops, bubble column + void return cycles, with a click every so often). When the position keeps repeating or is mostly passive movement, and the actions are monotonous and regular, those actions don't count; people building in place or swimming somewhere aren't flagged. Thresholds are under `afk.pattern-detection`, and admins can see each player's actual values with `/orw status <player>`
  - **Suspicion score**: several signals combine into a 0–100 score that also catches replayed recorded inputs and one macro driving several alts in sync; interacting with many different blocks lowers it
  - **Randomized thresholds**: each player's AFK time and score threshold vary randomly at every payout, so macros can't time around them
  - **Spot checks**: when the score is suspicious, the player is asked to do a random action (sneak twice, jump twice, look up, look down); passing pays out that round
  - Same detection algorithm as [AntiAFK](https://github.com/clre20/AntiAFK)
- **Daily cap** (no limit by default)
  - Counted in payouts; players are told once when they hit it
  - Resets at 00:00 (server time zone) and survives restarts
- **Worlds without rewards**: world names are case-insensitive
- **Economy**: through Vault, any Vault economy such as TheosisEconomy; the economy plugin formats the amount. Vault isn't needed for command- or item-only rewards
- **Bedrock**: Geyser players are paid as usual
- **Editable text**: every message is in messages.yml, with `&` colors and `&#RRGGBB`
- **Auto-filled config**: missing keys are added on start and reload, keeping your values and comments; broken files are backed up and defaults are used for now
- **Update check**: GitHub Releases is checked in the background on start and admins are reminded 3 seconds after joining; cached 10 minutes, no polling

## Commands & Permissions

Full command `/onlinereward`, alias `/orw`.

| Command | Description | Executor | Permission Node | Default |
|---|---|---|---|---|
| `/orw`, `/orw help` | List the commands you can use | Player / Console | `onlinereward.help` | Everyone |
| `/orw status [player]` | Next payout and your or a player's status (online, world, AFK, pattern detection, today's count, eligibility) | Player / Console | `onlinereward.status` (others need `onlinereward.status.others`) | Everyone (others: OP) |
| `/orw item add <name> [amount]` | Add the item in your main hand as an item reward (full NBT) | Player | `onlinereward.item` | OP |
| `/orw item remove <name>`, `/orw item list` | Remove / list item rewards | Player / Console | `onlinereward.item` | OP |
| `/orw item give <name> [player]` | Give one item reward directly (for testing, not counted toward the daily cap) | Player / Console | `onlinereward.item` | OP |
| `/orw version` | Show the version and check for updates | Player / Console | `onlinereward.version` | OP |
| `/orw reload` | Reload and fill in config.yml and messages.yml | Player / Console | `onlinereward.reload` | OP |
| — | Can receive the reward | — | `onlinereward.receive` | Everyone |
| — | All of the above | — | `onlinereward.admin` | OP |

> Players with `onlinereward.version` get a notice 3 seconds after joining when a new version is out.

## Installation

1. To pay money, install [Vault](https://www.spigotmc.org/resources/vault.34315/) and a Vault economy plugin (e.g. TheosisEconomy)
2. Put `OnlineReward-x.y.z.jar` into `plugins/`
3. Restart the server, edit `plugins/OnlineReward/config.yml` if needed, then run `/orw reload`

Supports Paper 1.21.x – 26.x (Java 21+; 26.x needs Java 25).

## Config Examples

### 1. 5 money plus 1 iron ingot

```yaml
reward:
  amount: 5
  commands:
    - "minecraft:give {player} minecraft:iron_ingot 1"
```

### 2. Only 1 diamond, no money

```yaml
reward:
  amount: 0
  commands:
    - "minecraft:give {player} minecraft:diamond 1"
```

With command-only rewards players see `reward.received-commands` from messages.yml; change it to the actual reward, e.g. `"{prefix}&aOnline reward &bDiamond x1"`.

### 3. Exclude some players

Remove `onlinereward.receive` from those players or groups with your permission plugin:

```bash
lp group default permission set onlinereward.receive true
lp group bot permission set onlinereward.receive false
```

## Configuration

| Option | Description |
|---|---|
| `reward.interval-minutes` | Payout interval (minutes) |
| `reward.amount` | Vault money per payout; `0` pays no money |
| `reward.commands` | Commands run on every payout |
| `reward.items` | Items given on every payout (/give format) |
| `reward.commands-per-tick` | Max reward commands per tick |
| `reward.daily-max-times` | Max payouts per player per day (`0` = no limit) |
| `reward.disabled-worlds` | Worlds without rewards |
| `reward.log-payout` | Log every payout in the console |
| `afk.enabled`, `afk.minutes` | AFK detection on/off, minutes without play that count as AFK |
| `afk.count-looking`, `afk.count-chat`, `afk.count-commands` | Whether camera movement, chat and commands count as playing |
| `afk.look-threshold` | Degrees of camera movement per count (default 30) |
| `afk.teleport-guard.enabled`, `afk.teleport-guard.window-seconds` | Teleport guard on/off, seconds before a teleport that don't count (default 5) |
| `afk.notify-player` | Tell players when AFK costs them a payout |
| `afk.time-jitter` | Random ±% applied to the AFK time at each payout (default 20) |
| `afk.pattern-detection.*` | Pattern detection on/off, suspicion score threshold (default 60) and random offset (default 10) |
| `afk.challenge.enabled`, `afk.challenge.timeout-seconds` | Spot checks on/off, time limit (default 30 seconds) |
| `update-checker.check-on-startup`, `update-checker.notify-on-join` | Update checks |

See [GitHub Releases](https://github.com/clre20/OnlineReward/releases) for the changelog.
