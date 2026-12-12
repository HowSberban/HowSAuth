package org.howsauth.plugin.auth;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.howsauth.plugin.I18n;
import org.howsauth.plugin.OfflineUuids;
import org.howsauth.plugin.data.PlayerDataManager;
import org.howsauth.plugin.data.PlayerDataMoves;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 原版玩家数据交接（{@link PlayerDataHandoff}）的行为回归。
 * <p>
 * 锁住四种结局：成功搬移；没有可搬的（空操作）；搬不动（备份 + 一次通知 + 终态不再重试）；
 * 基础设施问题（标记为可重试、不打扰玩家）。以及三个接线点：连接阶段结算、加入事件通知、注销清理。
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PlayerDataHandoffTest {

    private MockBukkitHarness env;
    private VanillaFiles files;
    private PlayerDataHandoff handoff;
    private PlayerDataMoves moves;
    private UUID from;
    private UUID to;

    @BeforeEach
    void setUp() throws Exception {
        env = MockBukkitHarness.start("hsauth-handoff-");
        files = new VanillaFiles(env);
        handoff = env.auth().dataHandoff();
        moves = env.data().moves();
        // 单次尝试：失败分支不必空等，结论不变
        env.migrationRetryWindow(0L);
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

    @Test
    void successfulHandoffMovesFilesAndClearsTheJob() throws Exception {
        handoff.enqueue(from, to);
        assertTrue(handoff.settleBeforeWorldLoad(to), "the migration must report success");

        assertMigrated();
        assertNull(moves.get(to), "a completed handoff must leave no job behind");
        assertNull(moves.noticeBackupPath(to), "a completed handoff must not raise a notice");
        assertEquals(List.of(), files.backups(), "a completed handoff must not create a backup");
    }

    @Test
    void settleWithoutAJobDoesNothing() throws Exception {
        handoff.settleBeforeWorldLoad(to);

        assertNull(moves.get(to));
        assertNull(moves.noticeBackupPath(to));
        assertEquals(List.of(), files.backups());
    }

    @Test
    void handoffReplacesAnExistingTargetFile() throws Exception {
        Files.writeString(files.dat(to), "old-premium-data");

        handoff.enqueue(from, to);
        assertTrue(handoff.settleBeforeWorldLoad(to));

        assertEquals("dat", Files.readString(files.dat(to)), "the offline data must take the target's place");
    }

    /** 入队发生在连接阶段之前、结算发生在连接阶段：遗留作业在进服前补完 */
    @Test
    void enqueueThenSettleBeforeJoinMovesTheFiles() throws Exception {
        handoff.enqueue(from, to);
        assertEquals(PlayerDataMoves.State.PENDING, moves.get(to).state(),
                "the enqueued job must be visible before settling");

        handoff.settleBeforeWorldLoad(to);

        assertMigrated();
        assertNull(moves.get(to), "a settled handoff must clear the job");
        assertNull(moves.noticeBackupPath(to));
    }

    @Test
    void settleSucceedsWhenThereIsNothingLeftToMove() throws Exception {
        Files.delete(files.dat(from));
        Files.delete(files.advancements(from));
        Files.delete(files.stats(from));
        handoff.enqueue(from, to);

        handoff.settleBeforeWorldLoad(to);

        assertNull(moves.get(to), "nothing to move is still a completed handoff");
        assertNull(moves.noticeBackupPath(to));
        assertEquals(List.of(), files.backups());
    }

    // ---------- 搬不动：备份 + 通知 + 终态 ----------

    @Test
    void stuckTargetIsBackedUpAndNotified() throws Exception {
        files.blockTarget(to);
        handoff.enqueue(from, to);

        assertFalse(handoff.settleBeforeWorldLoad(to), "a blocked target must fail the handoff");

        PlayerDataMoves.Move move = moves.get(to);
        assertNotNull(move, "the failed job must be kept for the notice and diagnostics");
        assertEquals(PlayerDataMoves.State.FAILED, move.state());
        Path backup = singleBackup();
        assertEquals("dat", Files.readString(backup.resolve("playerdata").resolve(from + ".dat")),
                "the file left under the original UUID must be copied");
        assertEquals("dat", Files.readString(files.dat(from)),
                "backing up copies; it must not move the original away");
        assertEquals("adv", Files.readString(files.advancements(to)),
                "files that did move before the failure stay at the target");
        assertEquals(backup.toFile().getAbsolutePath(), moves.noticeBackupPath(to),
                "the notice must carry the backup location");
    }

    /** 失败是终态：后续进服不再自动补做（否则会覆盖玩家进服后的新进度） */
    @Test
    void failedJobIsNeverRetriedByLaterJoins() throws Exception {
        files.blockTarget(to);
        handoff.enqueue(from, to);
        assertFalse(handoff.settleBeforeWorldLoad(to));
        files.unblockTarget(to);

        handoff.settleBeforeWorldLoad(to);

        assertTrue(Files.exists(files.dat(from)), "the original must stay where it was");
        assertFalse(Files.exists(files.dat(to)), "a failed handoff must not move files later");
        assertEquals(PlayerDataMoves.State.FAILED, moves.get(to).state());
    }

    /** 基础设施问题标记为 BLOCKED：终态、不备份、不通知玩家（管理员可见） */
    @Test
    void blockedJobIsTerminalAndDoesNotNotify() throws Exception {
        handoff.enqueue(from, to);
        moves.markBlocked(to, "world root unresolved");
        assertNull(moves.noticeBackupPath(to), "infrastructure problems must not notify the player");

        handoff.settleBeforeWorldLoad(to);

        assertTrue(Files.exists(files.dat(from)), "a terminal blocked job must not move files later");
        assertEquals(PlayerDataMoves.State.BLOCKED, moves.get(to).state());
        assertEquals(List.of(), files.backups());
    }

    // ---------- 触发路径 ----------

    @Test
    void downgradeMovesFilesToTheOfflineUuid() throws Exception {
        String name = "Downgrader";
        UUID offlineUuid = OfflineUuids.of(name);
        // 降级方向：正版 UUID → 离线 UUID，故原文件在正版 UUID 下
        files.writeOriginals(to);
        env.data().createPremiumPlayer(to, name, "203.0.113.31", "[]");

        env.accountModes().executeDowngrade(to, offlineUuid, name);
        handoff.settleBeforeWorldLoad(offlineUuid);

        assertEquals("dat", Files.readString(files.dat(offlineUuid)));
        assertEquals("adv", Files.readString(files.advancements(offlineUuid)));
        assertEquals("stats", Files.readString(files.stats(offlineUuid)));
        assertFalse(Files.exists(files.dat(to)));
        assertNull(moves.get(offlineUuid), "a settled downgrade must not leave a job");
        assertNull(moves.noticeBackupPath(offlineUuid));
    }

    @Test
    void unregisteringTheAccountCancelsTheJob() throws Exception {
        env.data().createPlayer(to, "hash", "203.0.113.32");
        handoff.enqueue(from, to);

        assertTrue(env.accounts().unregister(to));

        assertNull(moves.get(to), "the unregistered account must not keep its pending handoff");
        assertTrue(Files.exists(files.dat(from)),
                "the original file stays where it was; nothing retries it for this uuid");
    }

    @Test
    void cancelDropsTheJob() throws Exception {
        handoff.enqueue(from, to);

        handoff.cancel(to);

        assertNull(moves.get(to));
        handoff.settleBeforeWorldLoad(to);
        assertTrue(Files.exists(files.dat(from)), "a cancelled handoff must never be retried");
    }

    // ---------- 并发 ----------

    /** 两个连接同时结算同一玩家：只搬一次、只备份一次、只登记一条通知 */
    @Test
    void concurrentSettlesBackUpOnlyOnce() throws Exception {
        files.blockTarget(to);
        handoff.enqueue(from, to);

        settleConcurrently();

        singleBackup();
        assertEquals(PlayerDataMoves.State.FAILED, moves.get(to).state());
        assertNotNull(moves.noticeBackupPath(to));
    }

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
                    handoff.settleBeforeWorldLoad(to);
                });
            }
            start.countDown();
        } finally {
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "both settles must finish");
        }
    }

    // ---------- 接线：连接阶段准入 ----------

    @Test
    void preLoginGuardSettlesTheJobBeforeAdmittingThePlayer() throws Exception {
        handoff.enqueue(from, to);

        AsyncPlayerPreLoginEvent event = preLogin();

        assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
        assertMigrated();
        assertNull(moves.get(to));
    }

    @Test
    void preLoginGuardAdmitsThePlayerEvenWhenTheHandoffFails() throws Exception {
        files.blockTarget(to);
        handoff.enqueue(from, to);

        AsyncPlayerPreLoginEvent event = preLogin();

        assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult(),
                "a failed handoff must never keep the player out");
        assertNotNull(moves.noticeBackupPath(to));
    }

    private AsyncPlayerPreLoginEvent preLogin() throws Exception {
        AsyncPlayerPreLoginEvent event = new AsyncPlayerPreLoginEvent(
                "Settled", java.net.InetAddress.getByName("203.0.113.5"), to, false);
        env.playerListener().onPreLogin(event);
        return event;
    }

    // ---------- 通知 ----------

    @Test
    void joiningPlayerIsNotifiedExactlyOnce() {
        TestPlayerMock player = env.addScheduledPlayer("Notified");
        UUID uuid = player.getUniqueId();
        handoff.enqueue(from, uuid);
        moves.markFailed(uuid, "test failure", "/backup/location");
        String expected = plain(I18n.msg("migration.failed_notice", player));

        env.playerListener().onJoin(new PlayerJoinEvent(player, Component.text("")));

        List<String> first = drain(player);
        assertEquals(expected, first.getFirst(), "the failure notice must be the first thing the player sees on join");
        assertNull(moves.noticeBackupPath(uuid), "the notice must be cleared once delivered");

        env.playerListener().onJoin(new PlayerJoinEvent(player, Component.text("")));
        assertFalse(drain(player).contains(expected), "a delivered notice must not be sent again");
    }

    @Test
    void failedNoticeSurvivesARestart() throws Exception {
        handoff.enqueue(from, to);
        moves.markFailed(to, "test failure", "/backup/location");
        env.data().awaitPendingWrites();

        try (PlayerDataManager restarted = new PlayerDataManager(env.plugin())) {
            assertEquals("/backup/location", restarted.moves().noticeBackupPath(to),
                    "the notice must be persisted");
        }
        assertTrue(moves.claimNotice(to));
        env.data().awaitPendingWrites();
        try (PlayerDataManager restarted = new PlayerDataManager(env.plugin())) {
            assertNull(restarted.moves().noticeBackupPath(to), "a delivered notice must be gone after a restart");
        }
    }

    @Test
    void unregisteringTheAccountDropsItsJobAndNotice() throws Exception {
        env.data().createPlayer(to, "hash", "203.0.113.9");
        handoff.enqueue(from, to);
        moves.markFailed(to, "test failure", "/backup/location");
        env.data().awaitPendingWrites();

        assertTrue(env.accounts().unregister(to));
        env.data().awaitPendingWrites();

        assertNull(moves.get(to));
        try (PlayerDataManager restarted = new PlayerDataManager(env.plugin())) {
            assertNull(restarted.moves().get(to), "the job row must be deleted with the account");
        }
    }

    // ---------- 辅助 ----------

    private void assertMigrated() throws Exception {
        assertEquals("dat", Files.readString(files.dat(to)));
        assertEquals("adv", Files.readString(files.advancements(to)));
        assertEquals("stats", Files.readString(files.stats(to)));
        assertFalse(Files.exists(files.dat(from)));
        assertFalse(Files.exists(files.advancements(from)));
        assertFalse(Files.exists(files.stats(from)));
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

    private static List<String> drain(PlayerMock player) {
        List<String> messages = new ArrayList<>();
        Component next;
        while ((next = player.nextComponentMessage()) != null) {
            messages.add(plain(next));
        }
        return messages;
    }
}
