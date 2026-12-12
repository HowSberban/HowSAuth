package org.howsauth.plugin.auth;

import org.howsauth.plugin.Debug;
import org.howsauth.plugin.HowSAuth;
import org.howsauth.plugin.I18n;
import org.howsauth.plugin.config.ConfigManager;
import org.bukkit.Bukkit;
import org.bukkit.World;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Minecraft 原版玩家数据文件（player.dat / advancements / stats）的删除与 UUID 迁移。
 * <p>
 * 一组互相依靠的文件系统职责，与账号业务逻辑（注册、注销标记、正版升降级）无关，
 * 故此从 {@link AccountLifecycle} 独立出来：账号逻辑的改动不牵连文件路径处理，
 * 世界目录结构（26.1+ 的 players/ 布局）也只在此处感知。
 * <p>
 * <b>线程契约</b>：删除入口自行把文件 IO 与重试 sleep 调度到异步调度器，调用方不会被阻塞；
 * 迁移入口 {@link #movePlayerData} 与 {@link #backupOriginals} 是阻塞式的同步方法，
 * 由 {@link PlayerDataHandoff} 保证只在连接阶段（异步）线程上调用。
 */
public final class PlayerFiles {

    // 删除重试时序：首次等服务器把 .dat 保存完，之后密集重试，总时长封顶
    /** 首次重试前的等待（毫秒）：等服务器完成 .dat 保存 */
    private static final long DELETE_FIRST_DELAY_MS = 1000L;
    /** 首次之后的重试间隔（毫秒） */
    private static final long DELETE_RETRY_DELAY_MS = 300L;
    /** 重试总时长上限（毫秒）：超过即放弃并告警 */
    private static final long DELETE_RETRY_WINDOW_MS = 5000L;
    // UUID 迁移的重试间隔：等待文件锁释放（重试总预算由调用方给出）
    private static final long MIGRATE_RETRY_MS = 200L;
    // 迁移临时文件后缀：复制完成后原子替换目标，崩溃残留可被下次覆盖
    private static final String TEMP_SUFFIX = ".migrating";

    private final HowSAuth plugin;
    private final ConfigManager configManager;
    private final SessionStore sessions;
    // 缓存世界结构类型：26.1+ 采用新结构（players/data + dimensions/minecraft/overworld）
    private final boolean newWorldStructure;

    PlayerFiles(HowSAuth plugin, ConfigManager configManager, SessionStore sessions) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.sessions = sessions;
        this.newWorldStructure = detectNewWorldStructure();
    }

    /**
     * 检测服务端是否使用 26.1+ 的新世界文件结构。
     * Bukkit.getBukkitVersion() 返回如 "1.21.11-R0.1-SNAPSHOT" 或 "26.1.2-R0.1-SNAPSHOT"。
     * 26.1+ 主版本号 >= 26，旧版 1.x 主版本号始终为 1。
     */
    private static boolean detectNewWorldStructure() {
        String nums = Bukkit.getBukkitVersion().split("-", 2)[0];
        String[] parts = nums.split("\\.");
        try {
            return Integer.parseInt(parts[0]) >= 26;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * 在 PlayerQuitEvent 中调用：异步重试删除玩家 .dat 文件。
     * 玩家被踢出后服务器仍会将其数据保存到 .dat，早于保存完成的删除会被覆盖回写。
     * 采用重试机制：首次延迟 {@link #DELETE_FIRST_DELAY_MS}（等保存完成）后尝试，
     * 文件仍存在则每 {@link #DELETE_RETRY_DELAY_MS} 重试，
     * {@link #DELETE_RETRY_WINDOW_MS} 内持续尝试，确保服务器完成保存后能可靠删除。
     */
    public void deleteOnQuit(UUID uuid) {
        if (!sessions.consumePendingDatDelete(uuid)) return;
        if (Debug.on()) {
            Debug.log("db", "delete vanilla data on quit: %s queued", Debug.shortId(uuid));
        }
        Bukkit.getAsyncScheduler().runNow(plugin, task -> retryDelete(uuid));
    }

    /**
     * 异步删除玩家原版数据（player.dat、advancements、stats），复用 unregister 的重试删除逻辑。
     * 账号合并作废场景使用：离线号记录删除后，遗留文件会被同名新注册玩家继承，必须一并清理。
     * 遵循 account.real-delete 配置；可在网络线程调用（内部异步调度，不阻塞调用线程）。
     */
    public void deleteAsync(UUID uuid) {
        if (!configManager.settings().realUnreg()) return;
        Bukkit.getAsyncScheduler().runNow(plugin, task -> retryDelete(uuid));
    }

    /**
     * 重试删除玩家原版数据，{@link #DELETE_RETRY_WINDOW_MS} 内持续尝试。
     * <p>
     * <b>会阻塞调用线程（最坏 {@link #DELETE_RETRY_WINDOW_MS}）</b>，因此只允许从异步线程调用。
     * 本类的公开入口 {@link #deleteOnQuit}/{@link #deleteAsync} 已自行调度到异步线程，
     * 调用方无需也不得直接调用本方法。
     */
    @SuppressWarnings("BusyWait")
    private void retryDelete(UUID uuid) {
        long elapsed = 0;
        while (true) {
            long delay = elapsed == 0 ? DELETE_FIRST_DELAY_MS : DELETE_RETRY_DELAY_MS;
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            elapsed += delay;
            if (delete(uuid)) return;
            if (elapsed >= DELETE_RETRY_WINDOW_MS) {
                plugin.getLogger().warning(I18n.get("log.delete_player_data_failed", uuid));
                if (Debug.on()) {
                    Debug.log("db", "delete vanilla data for %s: failed after retries", Debug.shortId(uuid));
                }
                return;
            }
        }
    }

    /**
     * 删除 Minecraft 原版玩家数据（player.dat、advancements、stats）。
     * 目录结构兼容（通过服务端版本判断，构造时缓存）：
     *   - 旧版（&lt; 26.1）：world/playerdata、world/advancements、world/stats
     *   - 26.1+：world/players/data、world/players/advancements、world/players/stats
     *     （worldDir 是维度目录 world/dimensions/minecraft/overworld，玩家数据在其上级 3 层的世界根目录下）
     * 由 deleteOnQuit 异步重试调用（服务器保存 .dat 后再删除）。
     * @return true 表示文件已删除或不存在（成功）；false 表示文件仍存在（需重试）
     */
    private boolean delete(UUID uuid) {
        File worldRoot = requireWorldRoot();
        if (worldRoot == null) return true; // 目录不存在视为无需删除，停止重试

        List<PlayerDataFile> files = playerDataFiles();
        File dataDir = new File(worldRoot, files.getFirst().dir());
        // 期望的玩家数据目录不存在：多为版本判定与实际世界结构不符，删除会静默跳过，显式告警
        if (!dataDir.isDirectory()) {
            plugin.getLogger().warning(I18n.get("log.player_data_dir_missing", dataDir.getAbsolutePath()));
        }
        // 删除 .dat_old（备份文件，失败仅告警，不影响重试）
        File datOldFile = new File(dataDir, uuid + ".dat_old");
        if (datOldFile.exists() && !datOldFile.delete()) {
            plugin.getLogger().warning(I18n.get("log.delete_player_data_backup_failed", datOldFile.getAbsolutePath()));
        }

        // 三件套任一失败则重试
        boolean ok = true;
        for (PlayerDataFile file : files) {
            ok &= deletePlayerFile(new File(worldRoot, file.dir()), uuid, file.ext());
        }
        return ok;
    }

    /** 一次搬移的结论 */
    public enum MoveStatus {
        /** 三个文件全部就位（含无需搬移的跳过） */
        DONE,
        /** 有文件在重试窗口内仍无法就位（多为被占用）：应备份并转终态 */
        FAILED,
        /** 基础设施问题（世界根目录解析不到）：可重试，不备份也不通知玩家 */
        BLOCKED
    }

    /** 搬移结论与原因（原因用于日志/管理排查） */
    public record MoveResult(MoveStatus status, String detail) {
        static MoveResult done() {
            return new MoveResult(MoveStatus.DONE, "");
        }

        static MoveResult failed(String detail) {
            return new MoveResult(MoveStatus.FAILED, detail);
        }

        static MoveResult blocked(String detail) {
            return new MoveResult(MoveStatus.BLOCKED, detail);
        }
    }

    /** 备份结果：目录与实际成功复制的文件数（0 表示没有可备份的文件） */
    public record BackupResult(java.nio.file.Path directory, int copied) {
    }

    /**
     * 将原 UUID 下的原版玩家数据（.dat / advancements / stats）幂等搬移到新 UUID。
     * <p>
     * 逐个文件执行"复制到临时文件 → 原子替换目标 → 删除源"：源文件在目标就位之前始终保留，
     * 任意时刻中断都不会丢数据；重复执行结果一致。整体重试预算由调用方给出（进服结算通常很短）。
     * <b>会阻塞调用线程</b>（文件 IO 与重试 sleep），只允许在异步线程调用。
     *
     * @param retryWindowMs 三个文件共享的重试总预算（毫秒）；0 表示每个文件只尝试一次
     */
    public MoveResult movePlayerData(UUID fromUuid, UUID toUuid, long retryWindowMs) {
        File worldRoot = requireWorldRoot();
        if (worldRoot == null) {
            return MoveResult.blocked("world root unresolved");
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, retryWindowMs));
        // 一个文件失败时仍尝试其余文件：失败后要备份的是"还没搬走的部分"，少搬一个就多留一份数据在原地
        String failure = null;
        for (PlayerDataFile file : playerDataFiles()) {
            File dir = new File(worldRoot, file.dir());
            if (!dir.isDirectory()) continue; // 目录不存在：该文件无需搬移
            File src = new File(dir, fromUuid + file.ext());
            File dst = new File(dir, toUuid + file.ext());
            File tmp = new File(dir, toUuid + file.ext() + TEMP_SUFFIX);
            if (!src.isFile()) {
                // 已搬完或本来就没有：顺手清掉上次中断留下的临时副本
                deleteQuietly(tmp);
                continue;
            }
            while (true) {
                try {
                    if (!dst.isFile()) {
                        // 目标不存在（升级到新正版 UUID 的常见路径）：直接原子移动，无需复制
                        java.nio.file.Files.move(src.toPath(), dst.toPath());
                        deleteQuietly(tmp);
                    } else {
                        // 目标已有数据：先写临时副本再替换，源文件在替换成功前始终保留
                        java.nio.file.Files.copy(src.toPath(), tmp.toPath(),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        java.nio.file.Files.move(tmp.toPath(), dst.toPath(),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        if (!src.delete() && src.exists()) {
                            // 目标已就位；源删不掉只留下重复副本，不影响玩家数据
                            plugin.getLogger().warning(I18n.get("log.migrate_source_delete_failed", src.getAbsolutePath()));
                        }
                    }
                    break;
                } catch (IOException e) {
                    if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted()) {
                        deleteQuietly(tmp);
                        plugin.getLogger().warning(I18n.get("log.migrate_failed", src.getAbsolutePath()));
                        if (failure == null) {
                            failure = file.dir() + "/" + src.getName() + ": " + e.getMessage();
                        }
                        break;
                    }
                    sleepQuietly();
                }
            }
        }
        return failure == null ? MoveResult.done() : MoveResult.failed(failure);
    }

    /**
     * 备份仍留在原 UUID 下的原版玩家数据（迁移失败后调用）：复制到插件数据目录下
     * {@code failed-migrations/<目标UUID>_随机后缀/}，保持原相对目录结构（playerdata / advancements / stats），
     * 管理员可按目录原样拷回。只复制不移动，原文件留在原处。
     * 单个文件复制失败只告警并继续其余文件。
     * <b>会阻塞调用线程</b>，只允许从异步线程调用。
     *
     * @return 备份结果；世界根目录不存在、或一个文件都没能复制成功时返回 null（不产生空备份目录）
     */
    public BackupResult backupOriginals(UUID fromUuid, UUID toUuid) {
        File worldRoot = requireWorldRoot();
        if (worldRoot == null) return null;
        Path backupDir = null;
        int copied = 0;
        for (PlayerDataFile file : playerDataFiles()) {
            File src = new File(new File(worldRoot, file.dir()), fromUuid + file.ext());
            if (!src.isFile()) continue;
            try {
                if (backupDir == null) {
                    Path parent = new File(plugin.getDataFolder(), "failed-migrations").toPath();
                    Files.createDirectories(parent);
                    backupDir = Files.createTempDirectory(parent, toUuid + "_");
                }
                Path target = backupDir.resolve(file.dir()).resolve(src.getName());
                Files.createDirectories(target.getParent());
                Files.copy(src.toPath(), target);
                copied++;
            } catch (IOException e) {
                plugin.getLogger().warning(I18n.get("log.migrate_backup_file_failed",
                        src.getAbsolutePath(), e.getMessage()));
            }
        }
        if (backupDir == null) return null;
        if (copied == 0) {
            // 一个文件都没复制成功：不留空目录，也不谎报"已备份"
            deleteDirectoryQuietly(backupDir);
            return null;
        }
        writeBackupInfo(backupDir, fromUuid, toUuid);
        return new BackupResult(backupDir, copied);
    }

    /** 写入备份说明（来源/目标 UUID 与时间），便于管理员日后对照恢复 */
    private void writeBackupInfo(Path backupDir, UUID fromUuid, UUID toUuid) {
        Path info = backupDir.resolve("info.txt");
        try {
            Files.writeString(info, "from=" + fromUuid + "\nto=" + toUuid + "\ncreated=" + OffsetDateTime.now() + "\n",
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            plugin.getLogger().warning(I18n.get("log.migrate_backup_file_failed", info.toString(), e.getMessage()));
        }
    }

    /** 删除残留的临时文件（失败路径清理；删不掉也不影响结论） */
    private static void deleteQuietly(File file) {
        try {
            java.nio.file.Files.deleteIfExists(file.toPath());
        } catch (IOException ignored) {
            // 残留临时文件下次会被覆盖
        }
    }

    /** 删除一个（可能含部分文件的）备份目录 */
    private static void deleteDirectoryQuietly(Path dir) {
        try (var walk = java.nio.file.Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    java.nio.file.Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 尽力而为
                }
            });
        } catch (IOException ignored) {
            // 尽力而为
        }
    }

    private static void sleepQuietly() {
        try {
            Thread.sleep(MIGRATE_RETRY_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 主世界的根目录；解析不到时告警并返回 null（删除/迁移/备份三处共用同一条告警） */
    private File requireWorldRoot() {
        World world = Bukkit.getWorlds().getFirst();
        File root = worldRoot(world);
        if (root == null) {
            plugin.getLogger().warning(I18n.get("log.player_data_dir_not_found", world.getWorldFolder().getAbsolutePath()));
        }
        return root;
    }

    /**
     * 计算世界根目录（玩家数据所在目录）。
     * 26.1+：世界文件夹是维度目录 world/dimensions/minecraft/overworld，
     *   玩家数据在其上级 3 层的世界根目录下；旧版：世界文件夹即根目录。
     */
    private File worldRoot(World world) {
        // Paper 的 getWorldFolder() @NotNull，无需判空；26.1+ 向上 3 层到世界根目录
        File worldDir = world.getWorldFolder();
        if (!newWorldStructure) return worldDir;
        // 26.1+：向上 3 层到世界根目录
        File root = worldDir.getParentFile(); // minecraft
        if (root != null) root = root.getParentFile(); // dimensions
        if (root != null) root = root.getParentFile(); // world 根
        return root;
    }

    /**
     * 玩家数据三个子目录（data/advancements/stats），兼容新旧世界结构。
     * 26.1+ 在 players/ 下，旧版在根目录下（playerdata 名称也不同）。
     */
    private String[] playerDataDirs() {
        if (newWorldStructure) {
            return new String[]{"players/data", "players/advancements", "players/stats"};
        }
        return new String[]{"playerdata", "advancements", "stats"};
    }

    /** 一个原版玩家数据文件：所在子目录名 + 扩展名 */
    private record PlayerDataFile(String dir, String ext) {
    }

    /**
     * 三件套清单（player.dat / advancements.json / stats.json）：删除、迁移、备份三者共用，
     * "哪三个文件"只在这里写一次；子目录名随世界结构变化。
     */
    private List<PlayerDataFile> playerDataFiles() {
        String[] dirs = playerDataDirs();
        return List.of(
                new PlayerDataFile(dirs[0], ".dat"),
                new PlayerDataFile(dirs[1], ".json"),
                new PlayerDataFile(dirs[2], ".json"));
    }

    /**
     * 删除指定目录下的玩家文件（&lt;uuid&gt;.&lt;ext&gt;）。
     * @return true 表示文件已删除或目录/文件不存在；false 表示文件仍存在（需重试）
     */
    private boolean deletePlayerFile(File dir, UUID uuid, String ext) {
        if (!dir.isDirectory()) return true;
        File file = new File(dir, uuid + ext);
        if (!file.exists()) return true;
        return file.delete();
    }
}
