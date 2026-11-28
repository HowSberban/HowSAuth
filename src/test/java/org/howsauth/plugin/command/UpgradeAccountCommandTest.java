package org.howsauth.plugin.command;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.howsauth.plugin.HowSAuth;
import org.howsauth.plugin.OfflineUuids;
import org.howsauth.plugin.auth.UpgradeConflictService;
import org.howsauth.plugin.pearl.PendingPearlManager;
import org.howsauth.plugin.support.MockBukkitHarness;
import org.howsauth.plugin.support.MockBukkitHarness.TestPlayerMock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 世界内升级冲突选择（{@code /upgrade keep|confirm|cancel}）的行为回归。
 * <p>
 * 取消与另外两个选择不同：它不产生数据变更，因此不踢出玩家，而是回到未登录状态，
 * 再按正常登录判断继续——正版/会话命中就直接免密登录。
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class UpgradeAccountCommandTest {

    private MockBukkitHarness env;
    private UpgradeAccountCommand command;

    @BeforeEach
    void setUp() throws Exception {
        env = MockBukkitHarness.start("hsauth-upgrade-command-");
        // 世界内路径依赖 PlayerListener（生产由 onEnable 装配）
        assertNotNull(env.playerListener(), "the harness must provide a PlayerListener for in-world flows");
        // 登录收尾会返还保管的末影珍珠，需与 onEnable 一致的依赖
        MockBukkitHarness.inject(HowSAuth.class, "pendingPearlManager", env.plugin(),
                new PendingPearlManager(env.plugin()));
        command = new UpgradeAccountCommand(env.plugin());
    }

    @AfterEach
    void tearDown() {
        if (env != null) {
            env.close();
        }
    }

    /** 正版玩家取消升级冲突后应立即免密登录，且不会被踢出 */
    @Test
    void cancelConflictLogsThePremiumPlayerInWithoutKicking() {
        TestPlayerMock player = env.addScheduledPlayer("Resumer");
        UUID premiumUuid = player.getUniqueId();
        env.data().createPremiumPlayer(premiumUuid, "Resumer", "203.0.113.81", "[]");
        UpgradeConflictService.Confirmation conflict = new UpgradeConflictService.Confirmation(
                OfflineUuids.of("Resumer"), premiumUuid, "Resumer", "203.0.113.81", "[]");
        env.accounts().upgradeConflicts().record(conflict);

        command.cancelConflict(player, conflict);

        assertFalse(env.accounts().upgradeConflicts().has(premiumUuid, "Resumer"),
                "the conflict must be cleared so the player can continue");
        assertTrue(env.sessions().isLoggedIn(premiumUuid),
                "a premium player must be logged in again right after cancelling the upgrade");
        assertTrue(player.isOnline(), "cancelling the upgrade must not kick the player");
    }
}
