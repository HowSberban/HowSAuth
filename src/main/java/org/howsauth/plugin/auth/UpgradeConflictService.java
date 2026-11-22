package org.howsauth.plugin.auth;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 升级到已存在正版 UUID 时的冲突状态与延迟执行队列。
 * <p>
 * 正版验证发现目标 UUID 已有账号时只登记冲突，不迁移；Dialog 或世界内命令选择后，
 * 统一由本服务查找冲突、记录选择，并在退出事件后交给登录流程迁移。
 */
public final class UpgradeConflictService {

    /** 用户在冲突提示中的选择 */
    public enum Choice {
        /** 取消升级，保留离线账号与目标正版账号原状 */
        CANCEL,
        /** 不覆盖：保留目标正版账号数据，删除离线账号记录 */
        KEEP,
        /** 覆盖：用离线账号数据覆盖目标正版账号并迁移原版文件 */
        OVERWRITE
    }

    /** 一次待确认的升级冲突 */
    public record Confirmation(UUID offlineUuid, UUID premiumUuid, String username,
                               String ip, String properties) {
    }

    /** 世界内选择后等待退出事件的延迟迁移 */
    public record Deferred(UUID premiumUuid, Choice choice) {
    }

    // key 为目标正版 UUID：配置阶段/世界内都能用玩家当前 UUID 直接查找
    private final Map<UUID, Confirmation> pending = new ConcurrentHashMap<>();
    // key 为世界内玩家当前 UUID；退出事件按玩家 UUID 取出
    private final Map<UUID, Deferred> deferred = new ConcurrentHashMap<>();

    public void record(Confirmation confirmation) {
        pending.put(confirmation.premiumUuid(), confirmation);
    }

    /**
     * 按玩家 UUID 查找；配置阶段 profile UUID 可能是离线 UUID，再按用户名回退。
     */
    public Confirmation find(UUID playerUuid, String playerName) {
        if (playerUuid != null) {
            Confirmation confirmation = pending.get(playerUuid);
            if (confirmation != null) return confirmation;
        }
        if (playerName == null) return null;
        for (Confirmation confirmation : pending.values()) {
            if (playerName.equalsIgnoreCase(confirmation.username())) return confirmation;
        }
        return null;
    }

    public boolean has(UUID playerUuid, String playerName) {
        return find(playerUuid, playerName) != null;
    }

    public Confirmation remove(UUID premiumUuid) {
        Confirmation removed = pending.remove(premiumUuid);
        if (removed != null) {
            deferred.values().removeIf(d -> d.premiumUuid().equals(premiumUuid));
        }
        return removed;
    }

    /** 世界内选择：记录到退出事件再取走 */
    public void defer(UUID playerUuid, UUID premiumUuid, Choice choice) {
        deferred.put(playerUuid, new Deferred(premiumUuid, choice));
    }

    /** 退出事件中取走延迟选择 */
    public Deferred takeDeferred(UUID playerUuid) {
        return deferred.remove(playerUuid);
    }

    /** 账号注销/迁移完成时清理相关冲突，避免残留 */
    public void removeFor(UUID uuid) {
        for (Confirmation confirmation : pending.values()) {
            if (confirmation.premiumUuid().equals(uuid) || confirmation.offlineUuid().equals(uuid)) {
                deferred.values().removeIf(d -> d.premiumUuid().equals(confirmation.premiumUuid()));
            }
        }
        pending.values().removeIf(c -> c.premiumUuid().equals(uuid) || c.offlineUuid().equals(uuid));
        deferred.values().removeIf(d -> d.premiumUuid().equals(uuid));
        deferred.remove(uuid);
    }
}
