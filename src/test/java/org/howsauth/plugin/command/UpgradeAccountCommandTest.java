package org.howsauth.plugin.command;

import static org.junit.jupiter.api.Assertions.assertFalse;

import org.howsauth.plugin.OfflineUuids;
import org.howsauth.plugin.auth.UpgradeConflictService;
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
 * 取消不产生数据变更，但当前连接已经是目标正版 UUID，必须踢出后重新连接，
 * 玩家才能回到原离线账号。
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class UpgradeAccountCommandTest {

    private MockBukkitHarness env;
    private UpgradeAccountCommand command;

    @BeforeEach
    void setUp() throws Exception {
        env = MockBukkitHarness.start("hsauth-upgrade-command-");
        command = new UpgradeAccountCommand(env.plugin());
    }

    @AfterEach
    void tearDown() {
        if (env != null) {
            env.close();
        }
    }

    /** 取消升级冲突后必须踢出，重连时才可能回到离线账号 */
    @Test
    void cancelConflictKicksInsteadOfLoggingInAsPremium() {
        TestPlayerMock player = env.addScheduledPlayer("Resumer");
        UUID premiumUuid = player.getUniqueId();
        env.data().createPremiumPlayer(premiumUuid, "Resumer", "203.0.113.81", "[]");
        UpgradeConflictService.Confirmation conflict = new UpgradeConflictService.Confirmation(
                OfflineUuids.of("Resumer"), premiumUuid, "Resumer", "203.0.113.81", "[]");
        env.accountModes().upgradeConflicts().record(conflict);

        command.cancelConflict(player, conflict);

        assertFalse(env.accountModes().upgradeConflicts().has(premiumUuid, "Resumer"),
                "the conflict must be cleared before reconnecting as the offline account");
        assertFalse(env.sessions().isLoggedIn(premiumUuid),
                "cancel must not log the player in as the target premium account");
        assertFalse(player.isOnline(), "cancelling the upgrade must kick the player");
    }
}
