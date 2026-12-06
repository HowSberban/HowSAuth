package org.howsauth.plugin.support;

import org.bukkit.Bukkit;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * 原版玩家数据文件夹具：在测试的世界目录与插件数据目录下准备
 * {@code playerdata}/{@code advancements}/{@code stats} 三件套、待迁移标记与失败备份目录。
 * <p>
 * 迁移相关用例都要造同样的目录结构、写同样三个文件、堵住目标路径，重复部分集中在这里，
 * 用例只保留与被测行为相关的准备与断言。
 * <p>
 * 目录判据与生产代码一致：26.1+ 的玩家数据在 {@code players/} 下、世界根目录在维度目录之上三层；
 * 旧版直接用世界文件夹。测试跑在 1.21.11（旧版结构），保留判据是为了升级服务端版本后夹具仍然有效。
 */
public final class VanillaFiles {

    private final Path playerData;
    private final Path advancements;
    private final Path stats;
    private final Path markerDir;
    private final Path backupRoot;

    public VanillaFiles(MockBukkitHarness env) throws IOException {
        File worldFolder = Bukkit.getWorlds().getFirst().getWorldFolder();
        Path worldRoot = newWorldStructure() ? threeLevelsUp(worldFolder) : worldFolder.toPath();
        String[] dirs = playerDataDirs();
        this.playerData = Files.createDirectories(worldRoot.resolve(dirs[0]));
        this.advancements = Files.createDirectories(worldRoot.resolve(dirs[1]));
        this.stats = Files.createDirectories(worldRoot.resolve(dirs[2]));
        this.markerDir = new File(env.plugin().getDataFolder(), "pending-migrations").toPath();
        this.backupRoot = new File(env.plugin().getDataFolder(), "failed-migrations").toPath();
    }

    /** 写入三个原版文件：.dat 内容 dat、advancements 与 stats 内容分别为 adv/stats */
    public void writeOriginals(UUID uuid) throws IOException {
        Files.writeString(dat(uuid), "dat");
        Files.writeString(advancements(uuid), "adv");
        Files.writeString(stats(uuid), "stats");
    }

    /** 模拟"账号记录已迁移、文件搬运尚未执行"：只写标记，内容为来源 UUID */
    public void writeMarker(UUID from, UUID to) throws IOException {
        writeMarker(to, from.toString());
    }

    /** 写入指定内容的标记（构造损坏内容等边界场景） */
    public void writeMarker(UUID to, String content) throws IOException {
        Files.createDirectories(markerDir);
        Files.writeString(marker(to), content);
    }

    /** 把目标 .dat 做成非空目录：删不掉也覆盖不了，三个平台行为一致 */
    public void blockTarget(UUID to) throws IOException {
        Path blocked = Files.createDirectories(dat(to));
        Files.writeString(blocked.resolve("held"), "locked");
    }

    /** 解除上面的阻塞，用于验证"结算后不再自动补做" */
    public void unblockTarget(UUID to) throws IOException {
        Path blocked = dat(to);
        Files.delete(blocked.resolve("held"));
        Files.delete(blocked);
    }

    public Path dat(UUID uuid) {
        return playerData.resolve(uuid + ".dat");
    }

    public Path advancements(UUID uuid) {
        return advancements.resolve(uuid + ".json");
    }

    public Path stats(UUID uuid) {
        return stats.resolve(uuid + ".json");
    }

    public Path marker(UUID to) {
        return markerDir.resolve(to.toString());
    }

    public boolean hasMarker(UUID to) {
        return Files.exists(marker(to));
    }

    public Path backupRoot() {
        return backupRoot;
    }

    /** 备份根目录下的全部备份目录（排序后返回，便于断言"恰好一个"） */
    public List<Path> backups() throws IOException {
        if (!Files.isDirectory(backupRoot)) return List.of();
        try (Stream<Path> children = Files.list(backupRoot)) {
            return children.filter(Files::isDirectory).sorted().toList();
        }
    }

    // ----- 目录判据（与 PlayerFiles 保持一致） -----

    private static boolean newWorldStructure() {
        String[] parts = Bukkit.getBukkitVersion().split("-", 2)[0].split("\\.");
        try {
            return Integer.parseInt(parts[0]) >= 26;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String[] playerDataDirs() {
        return newWorldStructure()
                ? new String[]{"players/data", "players/advancements", "players/stats"}
                : new String[]{"playerdata", "advancements", "stats"};
    }

    private static Path threeLevelsUp(File worldFolder) {
        File root = worldFolder.getParentFile();
        if (root != null) root = root.getParentFile();
        if (root != null) root = root.getParentFile();
        return root != null ? root.toPath() : worldFolder.toPath();
    }
}
