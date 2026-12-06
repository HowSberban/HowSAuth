package org.howsauth.plugin.auth;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.howsauth.plugin.I18n;
import org.howsauth.plugin.OfflineUuids;
import org.howsauth.plugin.data.PlayerDataManager;
import org.howsauth.plugin.support.MockBukkitHarness;
import org.howsauth.plugin.support.MockBukkitHarness.TestPlayerMock;
import org.howsauth.plugin.support.VanillaFiles;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 原版玩家数据迁移结算（{@link PlayerDataMigration}）的回归。
 * <p>
 * 账号记录迁移落库之后，原版数据文件可能因为文件被占用而搬不完。此前这类失败要么被静默丢弃，
 * 要么让玩家以未迁移的数据进服且此后无人补做。本测试锁住结算后的三种结局：
 * <ol>
 *   <li>成功：文件就位、标记清除，玩家无感知；</li>
 *   <li>失败但玩家尚未进服：进服前补做一次，成功即恢复正常；</li>
 *   <li>补做仍失败：备份留在原 UUID 下的原文件、清除标记、登记通知，放行后不再自动补做
 *       （否则会覆盖玩家进服后的新进度），玩家进入世界时收到一次提示。</li>
 * </ol>
 * 目录结构与"目标被占用"的构造由 {@link VanillaFiles} 提供：把目标路径做成一个非空目录，
 * {@code File.delete()} 删不掉它、改名也无法覆盖，且在各个平台上行为一致。
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PlayerDataMigrationTest {

    private MockBukkitHarness env;
    private VanillaFiles files;
    private PlayerDataMigration migration;
    private UUID from;
    private UUID to;

    @BeforeEach
    void setUp() throws Exception {
        env = MockBukkitHarness.start("hsauth-datamigration-");
        files = new VanillaFiles(env);
        migration = env.auth().dataMigration();
        // 缩短重试窗口：失败分支不必空等 5 秒（生产值），行为与结论不变
        env.migrationRetryWindow(20L);
        from = UUID.randomUUID();
        to = UUID.randomUUID();
        files.writeOriginals(from);
    }

    @AfterEach
    void tearDown() {
        if (env != null) {
            env.close();
        }
    }

    // ---------- 成功路径 ----------

    /** 迁移成功：三个文件搬到新 UUID，标记清除，没有备份也没有通知 */
    @Test
    void successfulMigrationMovesFilesAndClearsMarker() throws Exception {
        migration.migrate(from, to).get(10, TimeUnit.SECONDS);

        assertMigrated();
        assertFalse(files.hasMarker(to), "a completed migration must not leave a marker behind");
        assertNull(env.data().migrationNotice(to), "a completed migration must not raise a notice");
        assertEquals(List.of(), files.backups(), "a completed migration must not create a backup");
    }

    /** 玩家没有待迁移的文件：结算是空操作 */
    @Test
    void settleWithoutMarkerDoesNothing() throws Exception {
        migration.settle(to);

        assertFalse(files.hasMarker(to));
        assertNull(env.data().migrationNotice(to));
        assertEquals(List.of(), files.backups());
    }

    /** 目标 UUID 已有同名文件（正版账号原有数据）：迁移把它替换掉，这正是"覆盖"的语义 */
    @Test
    void migrationReplacesAnExistingTargetFile() throws Exception {
        Files.writeString(files.dat(to), "old-premium-data");

        migration.migrate(from, to).get(10, TimeUnit.SECONDS);

        assertEquals("dat", Files.readString(files.dat(to)), "the offline data must take the target's place");
    }

    // ---------- 失败后玩家尚未进服：补做 ----------

    /**
     * 服务端在迁移途中关闭的情形：标记留下，文件原地未动。
     * 下次进服前结算补做一次即成功，玩家照常进入，不产生备份与通知。
     */
    @Test
    void settleRetriesALeftoverMigrationBeforeThePlayerJoins() throws Exception {
        files.writeMarker(from, to);

        migration.settle(to);

        assertMigrated();
        assertFalse(files.hasMarker(to), "a successful retry must clear the marker");
        assertNull(env.data().migrationNotice(to), "a successful retry must not raise a notice");
        assertEquals(List.of(), files.backups());
    }

    /** 进服时迁移仍在进行：结算等它结束，玩家进入世界前文件已经就位 */
    @Test
    void settleWaitsForAMigrationThatIsStillRunning() throws Exception {
        migration.migrate(from, to);

        migration.settle(to);

        assertMigrated();
        assertNull(env.data().migrationNotice(to));
    }

    /** 原文件已不存在（无需迁移）：补做视为成功，清除标记，不产生备份与通知 */
    @Test
    void settleSucceedsWhenThereIsNothingLeftToMove() throws Exception {
        deleteOriginals(from);
        files.writeMarker(from, to);

        migration.settle(to);

        assertFalse(files.hasMarker(to));
        assertNull(env.data().migrationNotice(to));
        assertEquals(List.of(), files.backups());
    }

    // ---------- 补做仍失败：备份、通知、放行 ----------

    /**
     * 目标文件被占用导致迁移失败：标记保留。
     * 玩家进服前结算，补做仍失败——留在原 UUID 下的文件被备份，标记清除，通知登记。
     */
    @Test
    void unfixableFailureBacksUpTheOriginalsAndRaisesANotice() throws Exception {
        files.blockTarget(to);
        assertThrows(ExecutionException.class, () -> migration.migrate(from, to).get(10, TimeUnit.SECONDS),
                "a migration whose target cannot be replaced must fail");
        assertTrue(files.hasMarker(to), "a failed migration must keep its marker for the next join to settle");

        migration.settle(to);

        assertFalse(files.hasMarker(to), "the failure is final: the marker must be cleared once settled");
        // 成就与统计已在上一次尝试中搬完，只有 player.dat 被卡住
        Path backup = singleBackup();
        assertEquals("dat", Files.readString(backup.resolve("playerdata").resolve(from + ".dat")),
                "the file left under the original UUID must be copied");
        assertEquals("dat", Files.readString(files.dat(from)),
                "backing up copies; it must not move the original away");
        assertEquals("adv", Files.readString(files.advancements(to)));
        assertEquals("stats", Files.readString(files.stats(to)));
        assertEquals(backup.toFile().getAbsolutePath(), env.data().migrationNotice(to),
                "the notice must carry the backup location");
    }

    /** 进服时迁移仍在进行且最终失败：结算等到失败后同样走备份与通知 */
    @Test
    void settleBacksUpWhenTheRunningMigrationFails() throws Exception {
        files.blockTarget(to);
        migration.migrate(from, to);

        migration.settle(to);

        assertFalse(files.hasMarker(to));
        assertNotNull(env.data().migrationNotice(to), "a failed in-flight migration must raise a notice");
        assertTrue(Files.exists(singleBackup().resolve("playerdata").resolve(from + ".dat")));
    }

    /** 结算后的失败是终态：即使之后文件不再被占用，也不会再自动补做（玩家已用新数据游玩） */
    @Test
    void aSettledFailureIsNeverRetriedAutomatically() throws Exception {
        files.blockTarget(to);
        assertThrows(ExecutionException.class, () -> migration.migrate(from, to).get(10, TimeUnit.SECONDS));
        migration.settle(to);
        files.unblockTarget(to);

        migration.settle(to);

        assertTrue(Files.exists(files.dat(from)),
                "the original must stay where it was: retrying now could overwrite progress made after the join");
        assertFalse(Files.exists(files.dat(to)));
    }

    /** 标记目录无法创建（磁盘异常）时，本次运行期仍要靠在途记录把失败结算掉 */
    @Test
    void settleStillHandlesTheFailureWhenTheMarkerCouldNotBeWritten() throws Exception {
        // 把标记目录的路径做成普通文件：createDirectories 失败，writeMarker 抛 IOException
        Files.writeString(files.marker(to).getParent(), "not a directory");
        files.blockTarget(to);
        assertThrows(ExecutionException.class, () -> migration.migrate(from, to).get(10, TimeUnit.SECONDS),
                "the migration itself must still fail on the stuck target");
        assertFalse(files.hasMarker(to), "precondition: the marker could not be written");

        migration.settle(to);

        assertNotNull(env.data().migrationNotice(to), "an untracked failure must still be reported to the player");
        assertTrue(Files.exists(singleBackup().resolve("playerdata").resolve(from + ".dat")));
    }

    // ---------- 触发路径的接线 ----------

    /** 降级（正版 → 离线）：账号记录迁移后随迁文件，下次连接时结算完成 */
    @Test
    void downgradeMigratesTheFilesToTheOfflineUuid() throws Exception {
        String name = "Downgrader";
        UUID offlineUuid = OfflineUuids.of(name);
        // 降级方向：正版 UUID → 离线 UUID，故原文件在正版 UUID 下
        files.writeOriginals(to);
        env.data().createPremiumPlayer(to, name, "203.0.113.31", "[]");

        env.accountModes().executeDowngrade(to, offlineUuid, name);
        // 降级发生在退出时，下一次连接由结算补完
        migration.settle(offlineUuid);

        assertEquals("dat", Files.readString(files.dat(offlineUuid)));
        assertEquals("adv", Files.readString(files.advancements(offlineUuid)));
        assertEquals("stats", Files.readString(files.stats(offlineUuid)));
        assertFalse(Files.exists(files.dat(to)));
        assertFalse(files.hasMarker(offlineUuid), "a settled downgrade must not leave a marker");
        assertNull(env.data().migrationNotice(offlineUuid));
    }

    /** 注销账号时丢弃遗留标记：同名重新注册得到同一 UUID，不该再被上一任账号的旧数据覆盖 */
    @Test
    void unregisteringTheAccountDropsALeftoverMarker() throws Exception {
        env.data().createPlayer(to, "hash", "203.0.113.32");
        files.writeMarker(from, to);

        assertTrue(env.accounts().unregister(to));

        assertFalse(files.hasMarker(to), "the unregistered account must not keep its pending migration");
        assertTrue(Files.exists(files.dat(from)),
                "the original file stays where it was; nothing retries it for this uuid");
    }

    // ---------- 标记的边界 ----------

    /** 结算接口可直接丢弃标记：注销流程依赖它，丢弃后同名账号不会再被旧数据覆盖 */
    @Test
    void abandonDropsTheMarker() throws Exception {
        files.writeMarker(from, to);

        migration.abandon(to);

        assertFalse(files.hasMarker(to));
        migration.settle(to);
        assertTrue(Files.exists(files.dat(from)),
                "an abandoned migration must never be retried for the same UUID");
    }

    /** 标记内容损坏：无从得知来源，清除并放行，不产生通知 */
    @Test
    void corruptMarkerIsClearedWithoutANotice() throws Exception {
        files.writeMarker(to, "not-a-uuid");

        migration.settle(to);

        assertFalse(files.hasMarker(to), "a corrupt marker must be removed");
        assertNull(env.data().migrationNotice(to));
    }

    // ---------- 并发 ----------

    /** 两个连接同时结算同一玩家：只备份一次、只登记一条通知 */
    @Test
    void concurrentSettlesBackUpOnlyOnce() throws Exception {
        files.writeMarker(from, to);
        files.blockTarget(to);

        settleConcurrently();

        singleBackup(); // 断言恰好一个备份目录
        assertNotNull(env.data().migrationNotice(to));
    }

    /** 两个连接在同一迁移失败后同时结算：只备份一次、只登记一条通知 */
    @Test
    void concurrentSettlesOfTheSameRunningMigrationBackUpOnlyOnce() throws Exception {
        // 拉长重试窗口：让两个结算都落在"等待在途迁移"的阶段，迁移失败后一起往下走
        env.migrationRetryWindow(300L);
        files.blockTarget(to);
        migration.migrate(from, to);

        settleConcurrently();

        singleBackup();
        assertNotNull(env.data().migrationNotice(to));
    }

    /** 两个线程在同一瞬间调用 settle，等到都结束后返回 */
    private void settleConcurrently() throws InterruptedException {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 2; i++) {
                pool.execute(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    migration.settle(to);
                });
            }
            start.countDown();
        } finally {
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "both settles must finish");
        }
    }

    // ---------- 接线：连接阶段的准入检查 ----------

    /** 连接阶段准入检查在玩家数据被服务端加载之前结算：遗留迁移在放行前补做完成 */
    @Test
    void preLoginGuardSettlesALeftoverMigrationBeforeAdmittingThePlayer() throws Exception {
        files.writeMarker(from, to);

        AsyncPlayerPreLoginEvent event = preLogin();

        assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
        assertMigrated();
        assertFalse(files.hasMarker(to));
    }

    /** 连接时迁移仍在进行：准入检查等它结束再放行，玩家不会比改名更早进入世界 */
    @Test
    void preLoginGuardWaitsForARunningMigrationBeforeAdmittingThePlayer() throws Exception {
        migration.migrate(from, to);

        AsyncPlayerPreLoginEvent event = preLogin();

        assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
        assertMigrated();
    }

    /** 补做仍失败也不拒绝进入：备份并登记通知后照常放行 */
    @Test
    void preLoginGuardAdmitsThePlayerEvenWhenTheRetryFails() throws Exception {
        files.writeMarker(from, to);
        files.blockTarget(to);

        AsyncPlayerPreLoginEvent event = preLogin();

        assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult(),
                "a failed migration must never keep the player out");
        assertNotNull(env.data().migrationNotice(to));
    }

    private AsyncPlayerPreLoginEvent preLogin() throws Exception {
        AsyncPlayerPreLoginEvent event = new AsyncPlayerPreLoginEvent(
                "Settled", java.net.InetAddress.getByName("203.0.113.5"), to, false);
        env.playerListener().onPreLogin(event);
        return event;
    }

    // ---------- 通知 ----------

    /** 玩家进入世界时收到提示，通知随之清除；再次进入不再重复提示 */
    @Test
    void joiningPlayerIsNotifiedExactlyOnce() {
        TestPlayerMock player = env.addScheduledPlayer("Notified");
        UUID uuid = player.getUniqueId();
        env.data().recordMigrationNotice(uuid, "/backup/location");
        String expected = plain(I18n.msg("migration.failed_notice", player));

        env.playerListener().onJoin(new PlayerJoinEvent(player, Component.text("")));

        List<String> first = drain(player);
        assertEquals(expected, first.getFirst(), "the failure notice must be the first thing the player sees on join");
        assertNull(env.data().migrationNotice(uuid), "the notice must be cleared once delivered");

        env.playerListener().onJoin(new PlayerJoinEvent(player, Component.text("")));
        assertFalse(drain(player).contains(expected), "a delivered notice must not be sent again");
    }

    /** 通知跨重启保留：服务器在失败与玩家下次上线之间重启，玩家仍会收到提示 */
    @Test
    void noticeSurvivesARestart() throws Exception {
        env.data().recordMigrationNotice(to, "/backup/location");
        env.data().awaitPendingWrites();

        try (PlayerDataManager restarted = new PlayerDataManager(env.plugin())) {
            assertEquals("/backup/location", restarted.migrationNotice(to), "the notice must be persisted");
        }
        env.data().clearMigrationNotice(to);
        env.data().awaitPendingWrites();
        try (PlayerDataManager restarted = new PlayerDataManager(env.plugin())) {
            assertNull(restarted.migrationNotice(to), "a delivered notice must be gone after a restart");
        }
    }

    /** 注销账号时通知一并清除：同名重新注册得到同一 UUID 时不该收到上一任账号的提示 */
    @Test
    void unregisteringTheAccountDropsItsNotice() throws Exception {
        env.data().createPlayer(to, "hash", "203.0.113.9");
        env.data().recordMigrationNotice(to, "/backup/location");
        env.data().awaitPendingWrites();

        assertTrue(env.accounts().unregister(to));
        env.data().awaitPendingWrites();

        assertNull(env.data().migrationNotice(to));
        try (PlayerDataManager restarted = new PlayerDataManager(env.plugin())) {
            assertNull(restarted.migrationNotice(to), "the notice row must be deleted with the account");
        }
    }

    // ---------- 辅助 ----------

    /** 三个原版文件都在新 UUID 下，且原 UUID 下没有残留 */
    private void assertMigrated() throws Exception {
        assertEquals("dat", Files.readString(files.dat(to)));
        assertEquals("adv", Files.readString(files.advancements(to)));
        assertEquals("stats", Files.readString(files.stats(to)));
        assertFalse(Files.exists(files.dat(from)));
        assertFalse(Files.exists(files.advancements(from)));
        assertFalse(Files.exists(files.stats(from)));
    }

    private void deleteOriginals(UUID uuid) throws Exception {
        Files.delete(files.dat(uuid));
        Files.delete(files.advancements(uuid));
        Files.delete(files.stats(uuid));
    }

    /** 备份根目录下必须恰好有一个备份目录（名字以目标 UUID 开头），返回它 */
    private Path singleBackup() throws Exception {
        List<Path> backups = files.backups();
        assertEquals(1, backups.size(), "exactly one backup directory is expected");
        Path backup = backups.getFirst();
        assertTrue(backup.getFileName().toString().startsWith(to + "_"),
                "the backup directory must be named after the target UUID");
        return backup;
    }

    private static String plain(Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }

    /** 取出玩家收到的全部消息（按顺序）；PlayerMock 的队列取空后返回 null */
    private static List<String> drain(PlayerMock player) {
        List<String> messages = new ArrayList<>();
        Component next;
        while ((next = player.nextComponentMessage()) != null) {
            messages.add(plain(next));
        }
        return messages;
    }
}
