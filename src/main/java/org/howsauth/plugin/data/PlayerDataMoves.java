package org.howsauth.plugin.data;

import org.howsauth.plugin.Debug;
import org.howsauth.plugin.HowSAuth;
import org.howsauth.plugin.I18n;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 原版玩家数据迁移作业的状态仓库（跨重启保留）。
 * <p>
 * 一次"账号记录已迁移、原版数据文件还没搬完"的迁移就是一条作业记录：
 * <ul>
 *   <li>{@link State#PENDING}：待搬移；玩家进服前由结算执行；</li>
 *   <li>{@link State#FAILED}：终态——已备份原数据、待投递一次通知，此后永不自动重试；</li>
 *   <li>{@link State#BLOCKED}：基础设施问题（世界目录解析不到等），不备份也不通知玩家；
 *       同样是终态——玩家已经进过世界，日后重试会覆盖其新进度，只能由管理员人工处理。</li>
 * </ul>
 * 成功时直接删除记录（{@code DONE} 不占行）。内存是运行期唯一读源，写入经串行写队列立即落库，
 * 保证"账号已迁移但文件未搬"这类状态不会随重启丢失。
 * <p>
 * 状态迁移是幂等的：重复入队保留原记录，重复结算对终态无副作用。
 */
public final class PlayerDataMoves {

    /** 作业状态 */
    public enum State {
        /** 待搬移文件 */
        PENDING,
        /** 终态：搬移失败，已备份，待通知玩家一次 */
        FAILED,
        /** 终态：基础设施失败（世界目录/权限等），不备份、不通知玩家，等待人工处理 */
        BLOCKED
    }

    /** 一条迁移作业 */
    public record Move(UUID target, UUID source, State state, int attempts,
                       String lastError, String backupPath, boolean notified) {

        Move next(State newState, int newAttempts, String newError, String newBackup, boolean newNotified) {
            return new Move(target, source, newState, newAttempts, newError, newBackup, newNotified);
        }
    }

    private final HowSAuth plugin;
    private final PlayerDatabase database;
    private final PlayerPersistence persistence;
    // 运行期唯一读源：target UUID → 作业
    private final Map<UUID, Move> moves = new ConcurrentHashMap<>();

    PlayerDataMoves(HowSAuth plugin, PlayerDatabase database, PlayerPersistence persistence) {
        this.plugin = plugin;
        this.database = database;
        this.persistence = persistence;
    }

    /** 启动/数据库恢复后载入全部作业 */
    void load() {
        moves.clear();
        try {
            List<PlayerDatabase.MoveRow> rows = database.loadMoves();
            for (PlayerDatabase.MoveRow row : rows) {
                Move move = toMove(row);
                if (move != null) moves.put(move.target(), move);
            }
        } catch (SQLException e) {
            plugin.getLogger().severe(I18n.get("log.migrate_state_load_failed", e.getMessage()));
        }
        if (Debug.on()) {
            Debug.log("db", "load complete: %s data moves (%s pending, %s failed)",
                    moves.size(), pendingCount(), failedCount());
        }
    }

    private Move toMove(PlayerDatabase.MoveRow row) {
        try {
            UUID target = UUID.fromString(row.targetUuid());
            UUID source = UUID.fromString(row.sourceUuid());
            State state = State.valueOf(row.state());
            return new Move(target, source, state, row.attempts(),
                    row.lastError(), row.backupPath(), row.notified());
        } catch (IllegalArgumentException e) {
            // 单行损坏不应拖垮启动：跳过并告警
            plugin.getLogger().warning(I18n.get("log.migrate_state_row_corrupt", row.toString()));
            return null;
        }
    }

    /**
     * 入队（账号记录迁移提交后调用）：已存在同来源的 PENDING 时保持幂等；
     * 其他情况（含上一条 FAILED 之后重新升级）以新作业覆盖。
     */
    public void enqueue(UUID source, UUID target) {
        Move previous = moves.get(target);
        if (previous != null && previous.state() == State.PENDING
                && source.equals(previous.source())) {
            return;
        }
        Move move = new Move(target, source, State.PENDING,
                previous == null ? 0 : previous.attempts(), null, null, false);
        moves.put(target, move);
        persist(move);
    }

    /** 查询作业；无记录返回 null */
    public Move get(UUID target) {
        return moves.get(target);
    }

    /** 是否存在待结算作业（仅 PENDING）：进服结算的 O(1) 快路径 */
    public boolean hasWork(UUID target) {
        Move move = moves.get(target);
        return move != null && move.state() == State.PENDING;
    }

    /** 待通知的失败备份目录；无待通知时返回 null（空串表示没有备份路径） */
    public String noticeBackupPath(UUID target) {
        Move move = moves.get(target);
        if (move == null || move.state() != State.FAILED || move.notified()) return null;
        return move.backupPath() == null ? "" : move.backupPath();
    }

    /** 抢占通知：同一玩家并发进服时只有一方能投递（内存 CAS + 落库） */
    public boolean claimNotice(UUID target) {
        while (true) {
            Move move = moves.get(target);
            if (move == null || move.state() != State.FAILED || move.notified()) return false;
            Move updated = move.next(move.state(), move.attempts(), move.lastError(), move.backupPath(), true);
            if (moves.replace(target, move, updated)) {
                persist(updated);
                return true;
            }
        }
    }

    /** 迁移成功：记录删除 */
    public void markDone(UUID target) {
        if (moves.remove(target) != null) {
            write(target, () -> database.deleteMove(target));
        }
    }

    /** 迁移失败终态：保留记录供通知与排查，此后不再自动重试 */
    public void markFailed(UUID target, String error, String backupPath) {
        Move move = moves.get(target);
        if (move == null) return;
        Move updated = move.next(State.FAILED, move.attempts() + 1, error, backupPath, false);
        moves.put(target, updated);
        persist(updated);
    }

    /** 基础设施失败：终态（不备份、不通知玩家，管理员可见） */
    public void markBlocked(UUID target, String error) {
        Move move = moves.get(target);
        if (move == null) return;
        Move updated = move.next(State.BLOCKED, move.attempts() + 1, error, move.backupPath(), false);
        moves.put(target, updated);
        persist(updated);
    }

    /** 注销：丢弃该 UUID 的作业（同名重新注册不应继承旧数据或旧通知） */
    public void cancel(UUID target) {
        if (moves.remove(target) != null) {
            write(target, () -> database.deleteMove(target));
        }
    }

    public int pendingCount() {
        int count = 0;
        for (Move move : moves.values()) {
            if (move.state() == State.PENDING) count++;
        }
        return count;
    }

    public int failedCount() {
        int count = 0;
        for (Move move : moves.values()) {
            if (move.state() == State.FAILED) count++;
        }
        return count;
    }

    private void persist(Move move) {
        PlayerDatabase.MoveRow row = new PlayerDatabase.MoveRow(
                move.target().toString(), move.source().toString(),
                move.state().name(), move.attempts(), move.lastError(), move.backupPath(), move.notified());
        write(move.target(), () -> database.writeMove(row));
    }

    private void write(UUID target, PlayerMovesWrite action) {
        persistence.submitWrite(() -> {
            try {
                action.run();
            } catch (SQLException | RuntimeException e) {
                plugin.getLogger().severe(I18n.get("log.migrate_state_write_failed", target, e.getMessage()));
            }
        });
    }

    @FunctionalInterface
    private interface PlayerMovesWrite {
        void run() throws SQLException;
    }
}
