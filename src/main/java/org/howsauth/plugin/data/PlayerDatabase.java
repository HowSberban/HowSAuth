package org.howsauth.plugin.data;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.howsauth.plugin.Debug;
import org.howsauth.plugin.HowSAuth;
import org.howsauth.plugin.I18n;

import java.io.File;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 数据库连接与表结构层：连接池的建立、{@code players} 与 {@code player_data_moves} 两张表的创建与列迁移，
 * 以及全部针对这两张表的 SQL 语句。
 * <p>
 * 本类只负责"怎么读写数据库"，不持有任何内存缓存、脏标记或账号语义——那些属于 {@link PlayerDataManager}
 * 与 {@link AccountMigration}。这样 SQL 语句集中在一处，改表结构时不必在业务代码里翻找。
 * <p>
 * 建表策略：{@code CREATE TABLE IF NOT EXISTS}（当前未发布正式版本，不做历史库补列）。
 */
final class PlayerDatabase implements AutoCloseable {

    /** 表名：运行时由 {@link #initTable()} 创建，静态 SQL 检查解析不到该表 */
    private static final String TABLE = "players";
    /** 表名：原版玩家数据迁移作业（目标 UUID → 来源/状态/备份/通知） */
    private static final String MOVES_TABLE = "player_data_moves";

    @SuppressWarnings("SqlResolve")
    private static final String SQL_DELETE = "DELETE FROM players WHERE uuid = ?";
    @SuppressWarnings("SqlResolve")
    private static final String SQL_SELECT_ALL =
            "SELECT uuid, name, password_hash, ip, last_login, logout_location, premium, properties, game_mode, totp_secret, last_active FROM players";
    @SuppressWarnings("SqlResolve")
    private static final String SQL_MOVES_SELECT =
            "SELECT target_uuid, source_uuid, state, attempts, last_error, backup_path, notified FROM player_data_moves";
    @SuppressWarnings("SqlResolve")
    private static final String SQL_MOVES_DELETE = "DELETE FROM player_data_moves WHERE target_uuid = ?";

    /** upsert 语句的列清单与取值占位符（两种方言共用） */
    private static final String UPSERT_COLUMNS =
            "(uuid, name, password_hash, ip, last_login, logout_location, premium, properties, game_mode, totp_secret, last_active)";
    private static final String UPSERT_VALUES = "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    /**
     * 显式 upsert：主键冲突时只更新列，不做删除重建。
     * <p>
     * 刻意不用 {@code REPLACE INTO}——其语义是"冲突则先 DELETE 再 INSERT"，
     * 一旦语句漏列（新增字段未同步加入），该列会被静默重置为默认值而不报错。
     * SQLite 用 {@code ON CONFLICT ... DO UPDATE}（excluded 伪表），
     * MySQL 用 {@code ON DUPLICATE KEY UPDATE}（VALUES(col)），故按方言在构造时定稿。
     */
    @SuppressWarnings("SqlResolve")
    private static String upsertSqlSqlite() {
        return "INSERT INTO " + TABLE + " " + UPSERT_COLUMNS + " " + UPSERT_VALUES
                + " ON CONFLICT(uuid) DO UPDATE SET "
                + "name = excluded.name, password_hash = excluded.password_hash, ip = excluded.ip, "
                + "last_login = excluded.last_login, logout_location = excluded.logout_location, "
                + "premium = excluded.premium, properties = excluded.properties, "
                + "game_mode = excluded.game_mode, totp_secret = excluded.totp_secret, "
                + "last_active = excluded.last_active";
    }

    /** MySQL 方言的 upsert（MySQL 无 excluded 伪表，用 VALUES(col)） */
    @SuppressWarnings("SqlResolve")
    private static String upsertSqlMySql() {
        return "INSERT INTO " + TABLE + " " + UPSERT_COLUMNS + " " + UPSERT_VALUES
                + " ON DUPLICATE KEY UPDATE "
                + "name = VALUES(name), password_hash = VALUES(password_hash), ip = VALUES(ip), "
                + "last_login = VALUES(last_login), logout_location = VALUES(logout_location), "
                + "premium = VALUES(premium), properties = VALUES(properties), "
                + "game_mode = VALUES(game_mode), totp_secret = VALUES(totp_secret), "
                + "last_active = VALUES(last_active)";
    }

    /** 迁移作业 upsert：同一目标 UUID 只有一条记录，按方言区分 */
    @SuppressWarnings("SqlResolve")
    private static String moveUpsertSql(boolean mySql) {
        String base = "INSERT INTO " + MOVES_TABLE +
                " (target_uuid, source_uuid, state, attempts, last_error, backup_path, notified, created_at, updated_at)" +
                " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ";
        if (mySql) {
            // MySQL 的未入列值用 VALUES(col)，不是 VALUES.col
            return base + "ON DUPLICATE KEY UPDATE "
                    + "source_uuid = VALUES(source_uuid), state = VALUES(state), attempts = VALUES(attempts), "
                    + "last_error = VALUES(last_error), backup_path = VALUES(backup_path), "
                    + "notified = VALUES(notified), updated_at = VALUES(updated_at)";
        }
        return base + "ON CONFLICT(target_uuid) DO UPDATE SET "
                + "source_uuid = excluded.source_uuid, state = excluded.state, attempts = excluded.attempts, "
                + "last_error = excluded.last_error, backup_path = excluded.backup_path, "
                + "notified = excluded.notified, updated_at = excluded.updated_at";
    }

    private final HowSAuth plugin;
    private final HikariDataSource dataSource;
    // upsert 语句按方言在构造时定稿，之后只读
    private final String sqlUpsert;
    private final String sqlMoveUpsert;

    PlayerDatabase(HowSAuth plugin) {
        this.plugin = plugin;
        boolean mySql = "mysql".equals(plugin.config().database().type());
        this.sqlUpsert = mySql ? upsertSqlMySql() : upsertSqlSqlite();
        this.sqlMoveUpsert = moveUpsertSql(mySql);
        this.dataSource = openDataSource(plugin);
        initTable();
    }

    /*
      建立连接池。MySQL 由配置拼接 JDBC URL 与连接参数；SQLite 固定单连接（写入依赖文件锁，多连接会阻塞）。
     */
    /** JDBC URL 中的 IPv6 字面量必须加方括号；主机名/已有方括号保持不变。 */
    static String jdbcHost(String host) {
        if (host == null || host.isEmpty()) return host;
        if (host.startsWith("[") || host.indexOf(':') < 0) return host;
        return "[" + host + "]";
    }

    private HikariDataSource openDataSource(HowSAuth plugin) {
        var cm = plugin.config();
        HikariConfig config = new HikariConfig();
        config.setPoolName("HowSAuth-DB");

        if ("mysql".equals(cm.database().type())) {
            // 拼接 MySQL JDBC URL 与连接参数
            StringBuilder url = new StringBuilder()
                    .append("jdbc:mysql://")
                    .append(jdbcHost(cm.database().host()))
                    .append(":")
                    .append(cm.database().port())
                    .append("/")
                    .append(cm.database().database());
            if (!cm.database().params().isEmpty()) {
                String query = cm.database().params().entrySet().stream()
                        .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                        .collect(Collectors.joining("&"));
                url.append("?").append(query);
            }
            config.setJdbcUrl(url.toString());
            config.setUsername(cm.database().username());
            config.setPassword(cm.database().password());
            config.setMaximumPoolSize(Math.max(1, cm.database().poolSize()));
        } else {
            // SQLite：单连接即可，避免文件锁竞争
            File dbFile = new File(plugin.getDataFolder(), "players.db");
            if (!dbFile.getParentFile().exists() && !dbFile.getParentFile().mkdirs()) {
                plugin.getLogger().warning(I18n.get("log.create_data_dir_failed", dbFile.getParentFile().getAbsolutePath()));
            }
            config.setJdbcUrl("jdbc:sqlite:" + dbFile.getAbsolutePath());
            // SQLite 写入依赖文件锁，多连接会阻塞，强制单连接
            config.setMaximumPoolSize(1);
        }

        HikariDataSource ds = new HikariDataSource(config);
        if (Debug.on()) {
            Debug.log("db", "datasource init: type=%s poolSize=%s", cm.database().type(), config.getMaximumPoolSize());
        }
        return ds;
    }

    /** 建表（如果不存在）+ 迁移新列 */
    private void initTable() {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS " + TABLE + " (" +
                    "  uuid VARCHAR(36) PRIMARY KEY," +
                    "  name VARCHAR(16)," +
                    "  password_hash VARCHAR(255) NOT NULL," +
                    "  ip VARCHAR(45) NOT NULL DEFAULT ''," +
                    "  last_login BIGINT NOT NULL DEFAULT 0," +
                    "  logout_location TEXT," +
                    "  premium BOOLEAN NOT NULL DEFAULT 0," +
                    "  properties TEXT," +
                    "  game_mode VARCHAR(16)," +
                    "  totp_secret VARCHAR(64)," +
                    "  last_active BIGINT NOT NULL DEFAULT 0" +
                    ")"
            );
            // 迁移作业表：一次"账号已迁移、原版文件未搬完"的迁移一行；成功即删除
            stmt.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS " + MOVES_TABLE + " (" +
                    "  target_uuid VARCHAR(36) PRIMARY KEY," +
                    "  source_uuid VARCHAR(36) NOT NULL," +
                    "  state VARCHAR(16) NOT NULL," +
                    "  attempts INT NOT NULL DEFAULT 0," +
                    "  last_error TEXT," +
                    "  backup_path TEXT," +
                    "  notified BOOLEAN NOT NULL DEFAULT 0," +
                    "  created_at BIGINT NOT NULL DEFAULT 0," +
                    "  updated_at BIGINT NOT NULL DEFAULT 0" +
                    ")"
            );
        } catch (SQLException e) {
            plugin.getLogger().severe(I18n.get("log.init_table_failed", e.getMessage()));
        }
    }

    /** 全量读取所有玩家行。调用方负责把结果装入内存缓存（含名字索引的建立）。 */
    List<PlayerData> loadAllRows() throws SQLException {
        List<PlayerData> loaded = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(SQL_SELECT_ALL)) {
            while (rs.next()) {
                loaded.add(new PlayerData(
                        UUID.fromString(rs.getString("uuid")),
                        rs.getString("name"),
                        rs.getString("password_hash"),
                        rs.getString("ip"),
                        rs.getLong("last_login"),
                        rs.getString("logout_location"),
                        rs.getBoolean("premium"),
                        rs.getString("properties"),
                        rs.getString("game_mode"),
                        rs.getString("totp_secret"),
                        rs.getLong("last_active")
                ));
            }
        }
        return loaded;
    }

    /**
     * 整批 upsert，同一事务。
     * 用批量 addBatch 减少往返，失败整体回滚并抛出，避免只写一半（故无布尔返回值）。
     */
    void upsertRows(List<PlayerData> list) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(sqlUpsert)) {
                for (PlayerData data : list) {
                    bindPlayerData(ps, data);
                    ps.addBatch();
                }
                ps.executeBatch();
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }
        }
    }

    /** 删除一行（自动提交）。 */
    void deleteRow(UUID uuid) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(SQL_DELETE)) {
            ps.setString(1, uuid.toString());
            ps.executeUpdate();
        }
    }

    /** 一条迁移作业的持久化行 */
    record MoveRow(String targetUuid, String sourceUuid, String state, int attempts,
                   String lastError, String backupPath, boolean notified) {
    }

    /** 全量读取迁移作业（启动/数据库恢复后载入内存） */
    List<MoveRow> loadMoves() throws SQLException {
        List<MoveRow> loaded = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(SQL_MOVES_SELECT)) {
            while (rs.next()) {
                loaded.add(new MoveRow(
                        rs.getString("target_uuid"),
                        rs.getString("source_uuid"),
                        rs.getString("state"),
                        rs.getInt("attempts"),
                        rs.getString("last_error"),
                        rs.getString("backup_path"),
                        rs.getBoolean("notified")));
            }
        }
        return loaded;
    }

    /** 写入或覆盖一条迁移作业（自动提交） */
    void writeMove(MoveRow row) throws SQLException {
        long now = PlayerDataManager.nowEpochSeconds();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sqlMoveUpsert)) {
            ps.setString(1, row.targetUuid());
            ps.setString(2, row.sourceUuid());
            ps.setString(3, row.state());
            ps.setInt(4, row.attempts());
            ps.setString(5, row.lastError());
            ps.setString(6, row.backupPath());
            ps.setBoolean(7, row.notified());
            ps.setLong(8, now);
            ps.setLong(9, now);
            ps.executeUpdate();
        }
    }

    /** 删除一条迁移作业（迁移成功或账号注销） */
    void deleteMove(UUID target) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(SQL_MOVES_DELETE)) {
            ps.setString(1, target.toString());
            ps.executeUpdate();
        }
    }

    /**
     * 单事务内：删除 {@code deleteUuid} 行，再执行一次写入（upsert）。
     * <p>
     * 账号迁移必须走本方法：删除与写入若不在同一事务，中途崩溃会两条记录皆失（账号丢失）。
     * 两条迁移路径（离线→正版、正版→离线）共用此实现。
     *
     * @param deleteUuid 要删除的旧记录
     * @param write      在同一事务内执行的写入语句构造（使用传入的同一连接）
     */
    void transactionalDeleteThenWrite(UUID deleteUuid, TransactionalWrite write) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement del = conn.prepareStatement(SQL_DELETE)) {
                    del.setString(1, deleteUuid.toString());
                    del.executeUpdate();
                }
                write.apply(conn);
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }
        }
    }

    /** 在同一事务连接内写入一条完整玩家记录（显式 upsert，按方言） */
    void upsertRow(Connection conn, PlayerData data) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sqlUpsert)) {
            bindPlayerData(ps, data);
            ps.executeUpdate();
        }
    }

    private static void bindPlayerData(PreparedStatement ps, PlayerData data) throws SQLException {
        ps.setString(1, data.uuid().toString());
        ps.setString(2, data.name());
        ps.setString(3, data.passwordHash());
        ps.setString(4, data.ip());
        ps.setLong(5, data.lastLogin());
        ps.setString(6, data.logoutLocation());
        ps.setBoolean(7, data.premium());
        ps.setString(8, data.properties());
        ps.setString(9, data.gameMode());
        ps.setString(10, data.totpSecret());
        ps.setLong(11, data.lastActive());
    }

    @Override
    public void close() {
        if (!dataSource.isClosed()) {
            dataSource.close();
        }
    }

    /** 事务内的写入动作：使用传入的同一连接，抛出的异常会触发整体回滚 */
    @FunctionalInterface
    interface TransactionalWrite {
        void apply(Connection conn) throws SQLException;
    }
}
