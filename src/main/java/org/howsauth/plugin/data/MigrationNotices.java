package org.howsauth.plugin.data;

import org.howsauth.plugin.Debug;
import org.howsauth.plugin.HowSAuth;
import org.howsauth.plugin.I18n;

import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 原版玩家数据迁移失败的通知：UUID → 备份目录。
 * <p>
 * 通知必须跨重启保留——失败多发生在玩家离线或重连途中，玩家可能很久之后才再上线——故落库于
 * {@code migration_notices} 表。与玩家数据同一套约定：启动时全量载入内存，运行期只读内存，
 * 写入经串行写队列立即落库（不进脏数据的周期批量刷，失败一发生即持久化）。
 * <p>
 * 每条通知只投递一次：加入事件发送提示后即清除。
 */
final class MigrationNotices {

    private final HowSAuth plugin;
    private final PlayerDatabase database;
    private final PlayerPersistence persistence;
    private final Map<UUID, String> notices = new ConcurrentHashMap<>();

    MigrationNotices(HowSAuth plugin, PlayerDatabase database, PlayerPersistence persistence) {
        this.plugin = plugin;
        this.database = database;
        this.persistence = persistence;
    }

    /** 启动时全量载入；失败只告警（通知丢失不影响登录功能），内存保持为空 */
    void load() {
        notices.clear();
        try {
            notices.putAll(database.loadMigrationNotices());
            if (Debug.on()) {
                Debug.log("db", "load complete: %s migration notices loaded", notices.size());
            }
        } catch (SQLException e) {
            plugin.getLogger().severe(I18n.get("log.migration_notice_load_failed", e.getMessage()));
        }
    }

    /** 查询待投递的通知（备份目录）；无通知返回 null */
    String get(UUID uuid) {
        return notices.get(uuid);
    }

    /** 记录通知：内存先写入，再入串行写队列立即落库 */
    void record(UUID uuid, String backupPath) {
        notices.put(uuid, backupPath);
        write(uuid, () -> database.upsertMigrationNotice(uuid, backupPath));
    }

    /** 清除通知（已投递或账号已注销）：内存先移除，再入串行写队列删除 */
    void clear(UUID uuid) {
        notices.remove(uuid);
        write(uuid, () -> database.deleteMigrationNotice(uuid));
    }

    /** 串行写队列里的一个数据库动作 */
    @FunctionalInterface
    private interface SqlWrite {
        void run() throws SQLException;
    }

    /**
     * 入队执行一次落库。失败只告警：内存中的通知本次运行期内仍然有效（玩家本次仍会收到提示），
     * 但重启后会丢失，故必须留档供管理员排查。
     */
    private void write(UUID uuid, SqlWrite action) {
        persistence.submitWrite(() -> {
            try {
                action.run();
            } catch (SQLException e) {
                plugin.getLogger().severe(I18n.get("log.migration_notice_write_failed", uuid, e.getMessage()));
            }
        });
    }
}
