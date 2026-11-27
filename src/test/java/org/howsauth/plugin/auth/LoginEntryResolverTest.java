package org.howsauth.plugin.auth;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.howsauth.plugin.support.MockBukkitHarness;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

/** 登录入口判断：Dialog 与命令路径共用的事实。 */
class LoginEntryResolverTest {

    private MockBukkitHarness env;

    @BeforeEach
    void setUp() throws Exception {
        env = MockBukkitHarness.start("hsauth-login-entry-");
    }

    @AfterEach
    void tearDown() {
        if (env != null) env.close();
    }

    @Test
    void resolvesAccountAndLoginSessionFacts() {
        UUID uuid = UUID.randomUUID();
        String ip = "203.0.113.50";
        assertTrue(env.accounts().forceRegister(uuid, "EntryUser", "pw"), "fixture account must exist");

        LoginEntryResolver resolver = env.auth().loginEntry();
        LoginEntryResolver.LoginEntry before = resolver.resolve(uuid, ip);
        assertTrue(before.hasAccount());
        assertFalse(before.premium());
        assertFalse(before.sessionHit());
        assertFalse(before.autoLogin());

        env.sessions().markLoginSession(uuid, ip);
        LoginEntryResolver.LoginEntry after = resolver.resolve(uuid, ip);
        assertTrue(after.sessionHit());
        assertTrue(after.autoLogin());
        assertFalse(after.requiresTwoFactor());
    }

    @Test
    void unknownAccountHasNoEntryFacts() {
        LoginEntryResolver.LoginEntry entry = env.auth().loginEntry().resolve(UUID.randomUUID(), "203.0.113.51");
        assertFalse(entry.hasAccount());
        assertFalse(entry.premium());
        assertFalse(entry.passwordless());
        assertFalse(entry.autoLogin());
        assertFalse(entry.noUsableLoginMethod());
    }
}
