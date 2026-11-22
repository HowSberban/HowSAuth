package org.howsauth.plugin.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.UUID;

/** 升级冲突的查找、延迟选择与清理。 */
class UpgradeConflictServiceTest {

    @Test
    void findsByPremiumUuidAndFallsBackToUsername() {
        UpgradeConflictService service = new UpgradeConflictService();
        UUID offline = UUID.randomUUID();
        UUID premium = UUID.randomUUID();
        UpgradeConflictService.Confirmation confirmation = new UpgradeConflictService.Confirmation(
                offline, premium, "RenamedPlayer", "127.0.0.1", "{\"skin\":true}");
        service.record(confirmation);

        assertEquals(confirmation, service.find(premium, null));
        assertEquals(confirmation, service.find(UUID.randomUUID(), "renamedplayer"));
        assertNull(service.find(UUID.randomUUID(), "other"));
    }

    @Test
    void deferredChoiceIsKeyedByPlayerUuid() {
        UpgradeConflictService service = new UpgradeConflictService();
        UUID player = UUID.randomUUID();
        UUID premium = UUID.randomUUID();
        service.defer(player, premium, UpgradeConflictService.Choice.KEEP);

        UpgradeConflictService.Deferred deferred = service.takeDeferred(player);
        assertNotNull(deferred);
        assertEquals(premium, deferred.premiumUuid());
        assertEquals(UpgradeConflictService.Choice.KEEP, deferred.choice());
        assertNull(service.takeDeferred(player));
    }

    @Test
    void removeForClearsPendingAndDeferred() {
        UpgradeConflictService service = new UpgradeConflictService();
        UUID offline = UUID.randomUUID();
        UUID premium = UUID.randomUUID();
        service.record(new UpgradeConflictService.Confirmation(offline, premium, "Player", "ip", null));
        service.defer(premium, premium, UpgradeConflictService.Choice.CANCEL);

        service.removeFor(offline);

        assertFalse(service.has(premium, "Player"));
        assertNull(service.takeDeferred(premium));
    }
}
