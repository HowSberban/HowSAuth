package org.howsauth.plugin.auth;

import org.howsauth.plugin.HowSAuth;
import org.howsauth.plugin.I18n;
import org.howsauth.plugin.config.ConfigManager;
import org.howsauth.plugin.data.PlayerDataManager;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 账号登录方式的切换状态：离线→正版（升级标记与冲突确认）、正版→离线（降级标记与迁移），
 * 以及正版验证失败回退进入的会话标记。
 * <p>
 * 这三组状态都只回答"这次登录该用哪套身份"，随登录方式的变化而改动；
 * 账号本身的创建、注销与属性查询在 {@link AccountLifecycle}，随账号生命周期而改动。
 * 分开后两者各自的变更理由与测试面不再纠缠。
 * <p>
 * <b>线程契约</b>：状态为并发 Set/Map，可从任意线程读写；{@link #executeDowngrade} 只启动原版
 * 数据文件迁移（由 {@link PlayerDataMigration} 跟踪与结算），不在此等待文件 IO。
 */
public final class AccountModeSwitch {

    private final HowSAuth plugin;
    private final PlayerDataManager dataManager;
    private final ConfigManager configManager;

    // 待升级离线账号（离线 UUID）：玩家执行升级指令后标记，下次登录时尝试正版验证
    private final Set<UUID> pendingUpgrade = ConcurrentHashMap.newKeySet();
    // 升级到已存在正版 UUID 时等待玩家确认覆盖/保留的冲突
    private final UpgradeConflictService upgradeConflicts = new UpgradeConflictService();
    // 正版账号降级标记（内存，不持久化）：下次进入时迁移数据到离线 UUID
    private final Set<UUID> pendingDowngrade = ConcurrentHashMap.newKeySet();
    // 正版验证失败回退进入的正版玩家（正版 UUID → 标记时间戳）：本次需密码登录，不自动免密。
    // 标记仅代表当前连接会话，正常路径由退出清理；未进世界即断开的连接无退出事件，靠 TTL 过期兜底，
    // TTL 复用回退确认窗口（premium.fallback.cache-seconds）
    private final Map<UUID, Long> premiumFallback = new ConcurrentHashMap<>();

    AccountModeSwitch(HowSAuth plugin, PlayerDataManager dataManager, ConfigManager configManager) {
        this.plugin = plugin;
        this.dataManager = dataManager;
        this.configManager = configManager;
    }

    // ===== 离线账号升级为正版 =====

    /** 切换升级标记：无标记则打上（返回 true），已有标记则取消（返回 false）。 */
    public boolean toggleUpgrade(UUID offlineUuid) {
        if (!pendingUpgrade.add(offlineUuid)) {
            pendingUpgrade.remove(offlineUuid);
            return false;
        }
        return true;
    }

    /** 取消升级标记（返回 true 表示此前存在） */
    public boolean cancelUpgrade(UUID offlineUuid) {
        return pendingUpgrade.remove(offlineUuid);
    }

    /** 检查离线账号是否有升级标记 */
    public boolean hasPendingUpgrade(UUID offlineUuid) {
        return pendingUpgrade.contains(offlineUuid);
    }

    /** 清除升级标记（验证成功、确认完成或失败回退时调用） */
    public void clearUpgradePending(UUID offlineUuid) {
        pendingUpgrade.remove(offlineUuid);
    }

    /** 等待玩家确认的覆盖冲突与延迟迁移 */
    public UpgradeConflictService upgradeConflicts() {
        return upgradeConflicts;
    }

    // ===== 正版账号降级为离线 =====

    /** 打上降级标记（返回 true 表示新标记，false 表示此前已标记） */
    public boolean markDowngrade(UUID premiumUuid) {
        return pendingDowngrade.add(premiumUuid);
    }

    /** 取消降级标记（返回 true 表示已移除，false 表示此前无标记） */
    public boolean cancelDowngrade(UUID premiumUuid) {
        return pendingDowngrade.remove(premiumUuid);
    }

    /** 检查正版账号是否有降级标记 */
    public boolean hasPendingDowngrade(UUID premiumUuid) {
        return pendingDowngrade.contains(premiumUuid);
    }

    /**
     * 执行降级迁移（正版 UUID → 离线 UUID）：账号数据与原版玩家数据一并迁移，
     * 此后以密码或 2FA 登录。正版记录不存在时跳过（注销竞态，标记已由注销清理）。
     */
    public void executeDowngrade(UUID premiumUuid, UUID offlineUuid, String name) {
        if (!dataManager.migrateToOffline(premiumUuid, offlineUuid)) return;
        plugin.dataMigration().migrate(premiumUuid, offlineUuid);
        pendingDowngrade.remove(premiumUuid);
        premiumFallback.remove(premiumUuid);
        plugin.getLogger().info(I18n.get("log.downgrade_migrated", name));
    }

    // ===== 正版验证失败回退进入 =====

    /** 标记正版玩家本次为正版验证失败回退进入（需密码登录） */
    public void markPremiumFallback(UUID premiumUuid) {
        premiumFallback.put(premiumUuid, System.currentTimeMillis());
    }

    /** 清除正版回退标记（密码登录成功或下次正版验证成功时调用） */
    public void clearPremiumFallback(UUID premiumUuid) {
        premiumFallback.remove(premiumUuid);
    }

    /** 正版玩家是否为验证失败回退进入（本次需密码登录）。
     *  超过回退确认窗口的残留标记视为过期（回退后未进世界即断开的连接无退出事件清理），按正常正版流程处理 */
    public boolean isPremiumFallback(UUID premiumUuid) {
        Long markedAt = premiumFallback.get(premiumUuid);
        if (markedAt == null) return false;
        long ttl = configManager.premium().fallbackCacheSeconds() * 1000L;
        if (System.currentTimeMillis() - markedAt >= ttl) {
            premiumFallback.remove(premiumUuid);
            return false;
        }
        return true;
    }

    /** 诊断：当前处于正版回退标记状态的玩家数 */
    int premiumFallbackCount() {
        return premiumFallback.size();
    }

    // ===== 注销 =====

    /**
     * 注销时清理该 UUID 的全部模式标记与冲突：账号已不存在，任何登录方式标记都不再有意义。
     * 同名重新注册会得到同一 UUID，残留标记会让新账号带上上一任的状态。
     */
    public void purge(UUID uuid) {
        pendingUpgrade.remove(uuid);
        upgradeConflicts.removeFor(uuid);
        pendingDowngrade.remove(uuid);
        premiumFallback.remove(uuid);
    }
}
