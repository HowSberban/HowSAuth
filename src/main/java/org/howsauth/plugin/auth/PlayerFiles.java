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
import java.util.concurrent.CompletableFuture;

/**
 * Minecraft 原版玩家数据文件（player.dat / advancements / stats）的删除与 UUID 迁移。
 * <p>
 * 一组互相依靠的文件系统职责，与账号业务逻辑（注册、注销标记、正版升降级）无关，
 * 故此从 {@link AccountLifecycle} 独立出来：账号逻辑的改动不牵连文件路径处理，
 * 世界目录结构（26.1+ 的 players/ 布局）也只在此处感知。
 * <p>
 * <b>线程契约</b>：删除与迁移的公开入口自行把文件 IO 与重试 sleep 调度到异步调度器，调用方不会被阻塞；
 * 供进服前结算使用的 {@code migrateOnce} / {@code backupOriginals} 则是阻塞式的同步方法，
 * 由 {@link PlayerDataMigration} 保证只在异步线程上调用。
 */
public final class PlayerFiles {

    // 删除重试时序：首次等服务器把 .dat 保存完，之后密集重试，总时长封顶
    /** 首次重试前的等待（毫秒）：等服务器完成 .dat 保存 */
    private static final long DELETE_FIRST_DELAY_MS = 1000L;
    /** 首次之后的重试间隔（毫秒） */
    private static final long DELETE_RETRY_DELAY_MS = 300L;
    /** 重试总时长上限（毫秒）：超过即放弃并告警 */
    private static final long DELETE_RETRY_WINDOW_MS = 5000L;
    // UUID 迁移重试窗口：与 real-unreg 的 5 秒等待一致，覆盖退出保存/文件锁释放
    private static final long MIGRATE_RETRY_WINDOW_MS = DELETE_RETRY_WINDOW_MS;
    private static final long MIGRATE_RETRY_MS = 200L;

    private final HowSAuth plugin;
    private final ConfigManager configManager;
    private final SessionStore sessions;
    // 缓存世界结构类型：26.1+ 采用新结构（players/data + dimensions/minecraft/overworld）
    private final boolean newWorldStructure;
    // 迁移失败后的重试窗口（毫秒）：生产恒为 MIGRATE_RETRY_WINDOW_MS；测试可缩短，让失败分支不必空等 5 秒。
    // volatile：测试在构造后注入，而读发生在异步调度线程上
    private volatile long migrateRetryWindowMs = MIGRATE_RETRY_WINDOW_MS;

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

    /**
     * 将原 UUID 下的原版玩家数据（player.dat、advancements、stats）迁移到新 UUID。
     * 升级/降级后 UUID 变化，若不迁移这些文件，玩家的背包/成就/统计会丢失。
     * 异步执行文件重命名（阻塞文件 IO 与重试 sleep，调用方无需关心线程）。
     *
     * @return 迁移任务完成信号：三个文件全部就位（含"目录不存在/文件不存在"这类无需迁移的跳过）时正常完成，
     *         任一文件在 {@link #migrateRetryWindowMs} 内仍无法就位时异常完成。调用方可等待它，确保玩家进服前文件已就位。
     */
    public CompletableFuture<Void> migrateAsync(UUID fromUuid, UUID toUuid) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        try {
            Bukkit.getAsyncScheduler().runNow(plugin, task -> {
                try {
                    if (migrateFiles(fromUuid, toUuid, migrateRetryWindowMs)) {
                        completion.complete(null);
                    } else {
                        completion.completeExceptionally(new IllegalStateException(
                                "player data file migration failed: " + fromUuid + " -> " + toUuid));
                    }
                } catch (RuntimeException e) {
                    // 逐文件失败已在内部告警；这里只把未预期异常交给等待方
                    completion.completeExceptionally(e);
                }
            });
        } catch (RuntimeException e) {
            // 调度器拒绝任务（插件正在禁用等）：不能让等待方永远等不到结果
            completion.completeExceptionally(e);
        }
        return completion;
    }

    /**
     * 同步补做一次迁移，失败不等待重试。
     * <p>
     * 供玩家进服前结算遗留迁移时调用：此时服务端尚未加载该玩家的数据，不存在"退出保存占用文件"的竞争，
     * 一次不成功基本是文件被外部程序锁住，等几秒也无济于事，直接交由调用方按失败处理。
     * <b>会阻塞调用线程（毫秒级）</b>，只允许从异步线程调用。
     *
     * @return true 表示三个文件全部就位（含无需迁移的跳过）；false 表示仍有文件留在原 UUID 下
     */
    public boolean migrateOnce(UUID fromUuid, UUID toUuid) {
        return migrateFiles(fromUuid, toUuid, 0L);
    }

    /** 迁移三件套（.dat / advancements / stats）；只在异步线程执行 */
    private boolean migrateFiles(UUID fromUuid, UUID toUuid, long retryWindowMs) {
        File worldRoot = requireWorldRoot();
        if (worldRoot == null) return false;
        List<PlayerDataFile> files = playerDataFiles();
        File dataDir = new File(worldRoot, files.getFirst().dir());
        // 期望的玩家数据目录不存在：多为版本判定与实际世界结构不符，迁移会静默跳过，显式告警
        if (!dataDir.isDirectory()) {
            plugin.getLogger().warning(I18n.get("log.player_data_dir_missing", dataDir.getAbsolutePath()));
        }
        boolean ok = true;
        // 不用短路：一个文件失败时仍尝试其余文件，最后统一报告失败
        for (PlayerDataFile file : files) {
            ok &= renamePlayerFile(new File(worldRoot, file.dir()), fromUuid, toUuid, file.ext(), retryWindowMs);
        }
        return ok;
    }

    /**
     * 备份仍留在原 UUID 下的原版玩家数据（迁移失败后调用）：复制到插件数据目录下
     * {@code failed-migrations/<目标UUID>_随机后缀/}，保持原相对目录结构（playerdata / advancements / stats），
     * 管理员可按目录原样拷回。只复制不移动，原文件留在原处。
     * 单个文件复制失败只告警并继续其余文件。
     * <b>会阻塞调用线程</b>，只允许从异步线程调用。
     *
     * @return 备份目录；世界根目录不存在或没有任何原文件可备份时返回 null
     */
    public File backupOriginals(UUID fromUuid, UUID toUuid) {
        File worldRoot = requireWorldRoot();
        if (worldRoot == null) return null;
        Path backupDir = null;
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
            } catch (IOException e) {
                plugin.getLogger().warning(I18n.get("log.migrate_backup_file_failed",
                        src.getAbsolutePath(), e.getMessage()));
            }
        }
        if (backupDir == null) return null;
        writeBackupInfo(backupDir, fromUuid, toUuid);
        return backupDir.toFile();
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

    /**
     * 将玩家文件 &lt;from&gt;.&lt;ext&gt; 重命名为 &lt;to&gt;.&lt;ext&gt;（目标已存在则先删除旧目标）。
     * 退出保存可能短暂占用目标文件，因此失败后在重试窗口内重试；窗口耗尽仍失败才告警。
     *
     * @param retryWindowMs 首次失败后的重试窗口（毫秒），每 {@link #MIGRATE_RETRY_MS} 重试一次；0 表示只尝试一次
     */
    private boolean renamePlayerFile(File dir, UUID from, UUID to, String ext, long retryWindowMs) {
        if (!dir.isDirectory()) return true;
        File src = new File(dir, from + ext);
        if (!src.exists()) return true;
        File dst = new File(dir, to + ext);
        long deadline = System.currentTimeMillis() + retryWindowMs;
        while (true) {
            if (!src.exists()) return true;
            // 目标占用（删不掉）或改名失败：窗口内重试
            if (!(dst.exists() && !dst.delete()) && src.renameTo(dst)) return true;
            if (System.currentTimeMillis() >= deadline) break;
            sleepQuietly();
        }
        if (src.exists()) {
            plugin.getLogger().warning(I18n.get("log.migrate_failed", src.getAbsolutePath()));
            return false;
        }
        return true;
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
