package org.howsauth.plugin.auth;

import org.howsauth.plugin.Debug;
import org.howsauth.plugin.HowSAuth;
import org.howsauth.plugin.I18n;
import org.howsauth.plugin.data.PlayerDataManager;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 原版玩家数据迁移的结算：保证账号记录迁移（已落库）之后，原版数据文件最终被迁移，
 * 或者失败后被明确处理（备份原数据 + 记录通知），绝不以"未迁移的数据静默进服"收场。
 * <p>
 * 搬文件本身在 {@link PlayerFiles}；本类只管"哪次迁移还没完成、何时补做、失败怎么收尾"：
 * <ul>
 *   <li>{@link #migrate}：先写下待迁移标记再搬文件，全部成功才清除标记；</li>
 *   <li>{@link #settle}：玩家进服前调用——在途的迁移等它结束，遗留的标记补做一次，
 *       仍失败则备份原数据、清除标记、记录通知后放行（此后不再自动补做，避免覆盖玩家的新进度）；</li>
 *   <li>{@link #deliverNotice}：玩家进入世界时投递通知并清除，每条通知只投递一次。</li>
 * </ul>
 * <b>线程契约</b>：{@code migrate} 可在任意线程调用；{@code settle} 含阻塞文件 IO，
 * 只在异步线程（配置阶段事件线程、连接阶段事件线程）上调用；投递在加入事件的玩家区域线程上执行（只读内存）。
 */
public final class PlayerDataMigration {

    /** 等待在途迁移的上限：三个文件各自最多重试 5 秒，另留余量 */
    private static final long AWAIT_MILLIS = 20_000L;

    private final HowSAuth plugin;
    private final PlayerFiles files;
    private final PlayerDataManager data;
    // 待迁移标记目录：每个目标 UUID 一个文件，内容为来源 UUID；存在即表示该玩家的原版数据尚未迁移完成
    private final File markerDir;
    // 在途迁移（目标 UUID → 迁移记录）；完成即移除
    private final Map<UUID, InFlight> inFlight = new ConcurrentHashMap<>();
    // 结算互斥锁：同一 UUID 的结算串行执行，避免两个连接同时补做/同时备份。
    // 按 UUID 哈希分固定数量的桶，内存有界；等待在途迁移的长耗时留在锁外，桶内只做文件操作
    private final Object[] settleLocks = new Object[16];

    PlayerDataMigration(HowSAuth plugin, PlayerFiles files, PlayerDataManager data) {
        this.plugin = plugin;
        this.files = files;
        this.data = data;
        this.markerDir = new File(plugin.getDataFolder(), "pending-migrations");
        for (int i = 0; i < settleLocks.length; i++) {
            settleLocks[i] = new Object();
        }
    }

    /** 一次在途迁移：来源 UUID、完成信号，以及标记是否真的写成功（写失败时只能靠本次运行期兜底） */
    private static final class InFlight {
        private final UUID from;
        private final CompletableFuture<Void> completion;
        private volatile boolean markerWritten;
        // 已按失败结算过：多个连接同时结算同一 UUID 时，保证只备份一次、只登记一条通知
        private volatile boolean settled;

        private InFlight(UUID from, CompletableFuture<Void> completion) {
            this.from = from;
            this.completion = completion;
        }
    }

    /**
     * 迁移原版玩家数据并跟踪其完成：先写下标记，再异步搬文件，全部成功才清除标记。
     * 同一目标 UUID 不会并发迁移；万一出现，排在已有迁移之后串行执行。
     *
     * @return 完成信号：文件全部就位时正常完成；任一文件在重试窗口内仍无法就位时异常完成（标记保留，等待结算）
     */
    public synchronized CompletableFuture<Void> migrate(UUID fromUuid, UUID toUuid) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        InFlight self = new InFlight(fromUuid, completion);
        InFlight previous = inFlight.put(toUuid, self);
        if (previous == null) {
            launch(toUuid, self);
        } else {
            previous.completion.whenComplete((ignored, failure) -> launch(toUuid, self));
        }
        return completion;
    }

    private void launch(UUID toUuid, InFlight self) {
        try {
            writeMarker(self.from, toUuid);
            self.markerWritten = true;
        } catch (IOException e) {
            // 标记没写成：本次迁移仍会执行，失败时只能靠本次运行期的在途记录兜底（重启后无从补做）
            plugin.getLogger().warning(I18n.get("log.migrate_marker_failed", markerPath(toUuid), e.getMessage()));
        }
        files.migrateAsync(self.from, toUuid).whenComplete((ignored, failure) -> {
            if (failure == null) {
                clearMarker(toUuid);
                self.completion.complete(null);
            } else {
                // 标记没写成（磁盘异常）：没有可跨重启的依据，就地按终态结算，否则这次失败无人处理。
                // 结算先于完成信号：等待方被唤醒时失败已经落地（备份与通知都已就绪）
                if (!self.markerWritten) {
                    failOnce(self, toUuid);
                }
                self.completion.completeExceptionally(failure);
            }
            inFlight.remove(toUuid, self);
        });
    }

    /**
     * 玩家进服前结算其迁移（服务端尚未加载该玩家的数据）：
     * 在途迁移就等它结束；遗留标记（上次没搬完、服务端中途关闭）补做一次；
     * 仍失败按终态处理——备份原数据、清除标记、记录通知——之后放行。
     * 同一 UUID 的结算互斥，重复的连接不会产生两份备份或两条通知。
     * 只允许在异步线程上调用。
     */
    public void settle(UUID toUuid) {
        InFlight flying = inFlight.get(toUuid);
        if (flying != null) {
            try {
                // 成功时标记已由 launch 清除
                flying.completion.get(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (TimeoutException | ExecutionException e) {
                // 迁移失败，或等待超时（重试窗口最长 15 秒，超时只可能是调度线程被饿死）：都按失败结算。
                // 超时也不能把标记留到下次进服——玩家这次已经进服，日后再补做会覆盖他此后的新进度
            }
        }
        synchronized (settleLocks[Math.floorMod(toUuid.hashCode(), settleLocks.length)]) {
            Path marker = markerPath(toUuid);
            if (!Files.exists(marker)) {
                // 有在途记录却没有标记：标记当初没写成（磁盘异常）；本次运行期仍要按失败结算
                if (flying != null) {
                    failOnce(flying, toUuid);
                }
                return; // 其余情况表示已由并发的结算处理完毕
            }
            UUID fromUuid = readSource(marker);
            if (fromUuid == null) {
                if (!Files.exists(marker)) return; // 读取间隙里标记已被清除（并发的结算刚好完成）
                // 标记内容损坏或读不出来：无从得知来源，只能清除并告警
                clearMarker(toUuid);
                plugin.getLogger().warning(I18n.get("log.migrate_marker_corrupt", marker));
                return;
            }
            if (files.migrateOnce(fromUuid, toUuid)) {
                clearMarker(toUuid);
                return;
            }
            // 有在途记录时走上同一条"只结算一次"的路径：并发的第二个结算不会重复备份
            if (flying != null) {
                failOnce(flying, toUuid);
            } else {
                fail(fromUuid, toUuid);
            }
        }
    }

    /** 账号注销时调用：丢弃该 UUID 的遗留标记，避免同名重新注册后被旧数据覆盖 */
    public void abandon(UUID toUuid) {
        clearMarker(toUuid);
    }

    /** 加入事件调用：有待投递的迁移失败通知则发送并清除（每条通知只投递一次；只读内存，不触碰数据库） */
    public void deliverNotice(Player player) {
        UUID uuid = player.getUniqueId();
        if (data.migrationNotice(uuid) == null) return;
        if (Debug.on()) {
            Debug.log("flow", "deliver migration failure notice to %s", Debug.shortId(uuid));
        }
        try {
            player.sendMessage(I18n.msg("migration.failed_notice", player));
        } finally {
            // 即使发送抛异常（玩家恰在此刻断开）也要清除：通知只投递一次，否则每次进服都会重复提示
            data.clearMigrationNotice(uuid);
        }
    }

    /** 按失败结算一次，且只结算一次：在途失败与进服前结算可能同时到达 */
    private void failOnce(InFlight self, UUID toUuid) {
        synchronized (self) {
            if (self.settled) return;
            self.settled = true;
        }
        fail(self.from, toUuid);
    }

    /** 迁移失败且已到终态：备份原数据、清除标记、记录通知（玩家进服后提示联系管理员） */
    private void fail(UUID fromUuid, UUID toUuid) {
        File backup = null;
        try {
            backup = files.backupOriginals(fromUuid, toUuid);
        } catch (RuntimeException e) {
            plugin.getLogger().warning(I18n.get("log.migrate_backup_failed", fromUuid, e.getMessage()));
        }
        clearMarker(toUuid);
        if (backup != null) {
            plugin.getLogger().warning(I18n.get("log.migrate_backed_up", backup.getAbsolutePath(), fromUuid, toUuid));
        } else {
            plugin.getLogger().warning(I18n.get("log.migrate_nothing_to_back_up", fromUuid, toUuid));
        }
        data.recordMigrationNotice(toUuid, backup == null ? "" : backup.getAbsolutePath());
    }

    private Path markerPath(UUID toUuid) {
        return markerDir.toPath().resolve(toUuid.toString());
    }

    private void writeMarker(UUID fromUuid, UUID toUuid) throws IOException {
        Files.createDirectories(markerDir.toPath());
        Files.writeString(markerPath(toUuid), fromUuid.toString());
    }

    private void clearMarker(UUID toUuid) {
        try {
            Files.deleteIfExists(markerPath(toUuid));
        } catch (IOException e) {
            plugin.getLogger().warning(I18n.get("log.migrate_marker_failed", markerPath(toUuid), e.getMessage()));
        }
    }

    /** 读取标记里的来源 UUID；内容空白、不是合法 UUID 或读取失败时返回 null */
    private UUID readSource(Path marker) {
        String content;
        try {
            content = Files.readString(marker);
        } catch (IOException e) {
            // 文件在读取间隙被清除时同样落到这里，由调用方复查文件是否存在来区分
            return null;
        }
        try {
            return UUID.fromString(content.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
