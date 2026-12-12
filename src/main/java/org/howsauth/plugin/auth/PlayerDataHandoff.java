package org.howsauth.plugin.auth;

import org.howsauth.plugin.Debug;
import org.howsauth.plugin.HowSAuth;
import org.howsauth.plugin.I18n;
import org.howsauth.plugin.data.PlayerDataManager;
import org.howsauth.plugin.data.PlayerDataMoves;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 原版玩家数据交接：账号记录迁移已提交后，把该账号的原版数据文件（.dat / advancements / stats）
 * 搬到新的 UUID，并保证"进服前一定已结算"。
 * <p>
 * 设计要点：
 * <ul>
 *   <li><b>状态持久化</b>：一次未完成的交接是一条 {@link PlayerDataMoves} 作业（跨重启保留），
 *       不再使用标记文件；</li>
 *   <li><b>唯一同步屏障</b>：{@link #settleBeforeWorldLoad} 在服务端加载玩家数据之前执行，
 *       这是唯一会搬文件的地方。所有入队点都必须早于该玩家本连接的连接阶段事件
 *       （正版验证后由插件手动触发 pre-login），否则只能走 {@link #migrateNow} 显式结算；</li>
 *   <li><b>无后台线程</b>：不同玩家的结算在各自连接线程上并行执行，互不排队；
 *       单个玩家的文件锁冲突只影响他自己，不会拖住其他人；</li>
 *   <li><b>终态明确</b>：成功删除作业；文件搬不动则备份原数据并登记一次通知（FAILED）；
 *       世界目录解析不到等基础设施问题标记为 BLOCKED（不备份、不通知玩家）。
 *       两种失败都不再自动重试——玩家已经进过世界，日后重试会覆盖其新进度。</li>
 * </ul>
 */
public final class PlayerDataHandoff {

    /** 进服结算的重试总预算：文件一次复制+原子替换通常是瞬时，余量只用于等待文件锁释放 */
    private static final long DEFAULT_SETTLE_WINDOW_MS = 1500L;
    /** 基础失败告警限流：连续失败时每 10 次补一条，避免刷屏 */
    private static final int INFRA_WARN_EVERY = 10;

    private final HowSAuth plugin;
    private final PlayerFiles files;
    private final PlayerDataManager data;
    // 测试可调短；生产默认 DEFAULT_SETTLE_WINDOW_MS
    private volatile long settleWindowMs = DEFAULT_SETTLE_WINDOW_MS;
    // 连续基础设施失败计数（用于告警限流；成功一次即清零）
    private final AtomicInteger infraFailures = new AtomicInteger();
    // 同一目标的结算互斥：重复连接/重复事件并发结算时只执行一次，其他线程等结论
    private final Map<UUID, CompletableFuture<Boolean>> claims = new ConcurrentHashMap<>();

    PlayerDataHandoff(HowSAuth plugin, PlayerFiles files, PlayerDataManager data) {
        this.plugin = plugin;
        this.files = files;
        this.data = data;
    }

    // ===== 入队与结算 =====

    /** 账号记录迁移提交后调用：登记一次交接，不阻塞、不做文件 IO */
    public void enqueue(UUID fromUuid, UUID toUuid) {
        data.moves().enqueue(fromUuid, toUuid);
        if (Debug.on()) {
            Debug.log("db", "data handoff enqueued: %s -> %s",
                    Debug.shortId(fromUuid), Debug.shortId(toUuid));
        }
    }

    /**
     * 入队并立即结算（用于"入队发生在玩家 pre-login 之后"的场景，如配置阶段 Dialog 覆盖选择）。
     * @return true 表示文件已全部就位
     */
    public boolean migrateNow(UUID fromUuid, UUID toUuid) {
        enqueue(fromUuid, toUuid);
        return settle(toUuid);
    }

    /**
     * 玩家进服前结算其交接（连接阶段事件调用，服务端尚未加载玩家数据）。
     * 只在存在作业时工作；没有作业时是一次哈希查表，不碰磁盘和数据库。
     */
    public void settleBeforeWorldLoad(UUID target) {
        settle(target);
    }

    /** 注销：丢弃该 UUID 的作业，避免同名重新注册继承旧数据 */
    public void cancel(UUID target) {
        data.moves().cancel(target);
    }

    /**
     * 加入事件投递一次迁移失败通知（含备份目录已由管理员日志记录）；只读内存 + 一次原子抢占。
     */
    public void deliverNotice(Player player) {
        UUID uuid = player.getUniqueId();
        if (data.moves().noticeBackupPath(uuid) == null) return;
        if (Debug.on()) {
            Debug.log("flow", "deliver migration failure notice to %s", Debug.shortId(uuid));
        }
        try {
            player.sendMessage(I18n.msg("migration.failed_notice", player));
        } finally {
            // 玩家恰在此刻断开也要置位：通知只投递一次，否则每次进服都会重复提示
            data.moves().claimNotice(uuid);
        }
    }

    /** 诊断：待交接/失败作业数 */
    public int pendingCount() {
        return data.moves().pendingCount();
    }

    public int failedCount() {
        return data.moves().failedCount();
    }

    /** 测试注入结算预算（生产默认见 {@link #DEFAULT_SETTLE_WINDOW_MS}） */
    void settleWindowMs(long millis) {
        this.settleWindowMs = Math.max(0L, millis);
    }

    // ===== 内部 =====

    private boolean settle(UUID target) {
        CompletableFuture<Boolean> mine = new CompletableFuture<>();
        CompletableFuture<Boolean> running = claims.putIfAbsent(target, mine);
        if (running != null) {
            // 同一目标的另一次结算正在进行：等它的结论，不重复搬文件/备份
            try {
                return running.get(settleWindowMs + 5_000L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException | TimeoutException e) {
                return false;
            }
        }
        boolean result = false;
        try {
            result = doSettle(target);
        } catch (RuntimeException e) {
            // 未预期异常也不能把玩家挡在门外；作业转终态，避免下次进服重试时覆盖新进度
            plugin.getLogger().severe(I18n.get("log.migrate_settle_failed", target, e.getMessage()));
            PlayerDataMoves.Move move = data.moves().get(target);
            if (move != null) {
                fail(move, "unexpected: " + e);
            }
        } finally {
            mine.complete(result);
            claims.remove(target, mine);
        }
        return result;
    }

    private boolean doSettle(UUID target) {
        PlayerDataMoves.Move move = data.moves().get(target);
        if (move == null || move.state() != PlayerDataMoves.State.PENDING) return false;
        PlayerFiles.MoveResult result = files.movePlayerData(move.source(), target, settleWindowMs);
        return switch (result.status()) {
            case DONE -> {
                data.moves().markDone(target);
                infraFailures.set(0);
                if (Debug.on()) {
                    Debug.log("db", "data handoff settled: %s -> %s",
                            Debug.shortId(move.source()), Debug.shortId(target));
                }
                yield true;
            }
            case FAILED -> {
                fail(move, result.detail());
                yield false;
            }
            case BLOCKED -> {
                data.moves().markBlocked(target, result.detail());
                warnInfrastructure(target, result.detail());
                yield false;
            }
        };
    }

    /** 文件搬不动：备份仍留在原 UUID 下的数据，转终态并登记一次通知 */
    private void fail(PlayerDataMoves.Move move, String detail) {
        PlayerFiles.BackupResult backup = null;
        try {
            backup = files.backupOriginals(move.source(), move.target());
        } catch (RuntimeException e) {
            plugin.getLogger().warning(I18n.get("log.migrate_backup_failed",
                    move.source(), e.getMessage()));
        }
        String backupPath = backup == null ? null : backup.directory().toString();
        data.moves().markFailed(move.target(), detail, backupPath);
        if (backupPath != null) {
            plugin.getLogger().warning(I18n.get("log.migrate_backed_up", backupPath,
                    move.source(), move.target()));
        } else {
            plugin.getLogger().warning(I18n.get("log.migrate_nothing_to_back_up",
                    move.source(), move.target()));
        }
    }

    /** 基础设施问题（目录/权限）不打扰玩家，但对管理员限流告警 */
    private void warnInfrastructure(UUID target, String detail) {
        int failures = infraFailures.incrementAndGet();
        if (failures == 1 || failures % INFRA_WARN_EVERY == 0) {
            plugin.getLogger().warning(I18n.get("log.migrate_blocked", Debug.shortId(target),
                    failures, detail));
        }
    }

}
