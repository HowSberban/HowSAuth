package org.howsauth.plugin.auth;

import org.howsauth.plugin.Debug;
import org.howsauth.plugin.HowSAuth;
import org.howsauth.plugin.config.ConfigManager;
import org.howsauth.plugin.data.PlayerDataManager;
import org.howsauth.plugin.data.PlayerData;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.UUID;
import java.util.function.Consumer;

/**
 * 账号生命周期：注册（含 IP 名额与并发原子性）、注销、原版玩家数据删除，
 * 以及账号属性查询（是否注册/正版/无密码/无可用登录方式）。
 * <p>
 * 登录方式的状态（升级/降级标记、覆盖冲突、正版回退标记）不在这里，见 {@link AccountModeSwitch}：
 * 那些随"用哪套身份登录"变化，这里随"账号是否存在"变化。
 * <p>
 * <b>跨服务协作</b>：注销需要清除由各服务持有的残留状态（会话、失败计数、2FA、登录方式标记），
 * 故本类依赖 {@link SessionStore}/{@link FailProtection}/{@link TwoFactorAuth}/{@link AccountModeSwitch}；
 * 批量注销后的全局过期状态清理由组装根以 {@code expiredStateCleanup} 回调提供，
 * 避免本类反向依赖 {@link AuthManager}。
 * <p>
 * <b>线程契约</b>：bcrypt 校验与文件 IO 一律在异步线程执行，结果回调回到玩家区域线程；
 * 注销为同步操作，其状态清理均为并发容器。
 */
public final class AccountLifecycle {

    private final HowSAuth plugin;
    private final PlayerDataManager dataManager;
    private final ConfigManager configManager;
    private final AuthEvents events;
    private final SessionStore sessions;
    private final FailProtection failProtection;
    private final TwoFactorAuth twoFactor;
    // 原版玩家数据文件（.dat/advancements/stats）的删除与迁移：注销流程的收尾步骤
    private final PlayerFiles playerFiles;
    // 登录方式状态（升级/降级/回退标记与覆盖冲突）：注销时一并清空
    private final AccountModeSwitch modes;
    // 组装根提供的"清理全部服务过期状态"回调（批量注销时顺手清理，防止累积）
    private final Runnable expiredStateCleanup;
    private volatile Consumer<UUID> unregisterConfirmInvalidator;

    AccountLifecycle(HowSAuth plugin, PlayerDataManager dataManager, ConfigManager configManager,
                     AuthEvents events, SessionStore sessions, FailProtection failProtection,
                     TwoFactorAuth twoFactor, PlayerFiles playerFiles, AccountModeSwitch modes,
                     Runnable expiredStateCleanup) {
        this.plugin = plugin;
        this.dataManager = dataManager;
        this.configManager = configManager;
        this.events = events;
        this.sessions = sessions;
        this.failProtection = failProtection;
        this.twoFactor = twoFactor;
        this.playerFiles = playerFiles;
        this.modes = modes;
        this.expiredStateCleanup = expiredStateCleanup;
    }

    public boolean hasAccount(Player player) {
        return hasAccount(player.getUniqueId());
    }

    public boolean hasAccount(UUID uuid) {
        return dataManager.hasAccount(uuid);
    }

    /** 是否为正版账号（premium=1），用于免密登录判断 */
    public boolean isPremium(Player player) {
        return isPremium(player.getUniqueId());
    }

    public boolean isPremium(UUID uuid) {
        return dataManager.isPremium(uuid);
    }

    /** 是否为无密码账户（密码哈希为空，登录依赖验证码或正版验证） */
    public boolean isPasswordless(UUID uuid) {
        PlayerData data = dataManager.getPlayer(uuid);
        return data != null && (data.passwordHash() == null || data.passwordHash().isEmpty());
    }

    /** 是否无可用登录方式：无密码、未绑验证器且非正版（正版可免密），任何认证路径都不可行 */
    public boolean hasNoUsableLoginMethod(UUID uuid) {
        return isPasswordless(uuid) && !twoFactor.hasTotpSecret(uuid) && !isPremium(uuid);
    }

    // ===== 注册 =====

    /**
     * 同 IP 已注册账号数是否已达上限：仅按已注册账号数判定，未注册玩家不占用名额。
     * 连接阶段（拦截已满的 IP）与注册阶段（精确兜底）共用。
     * @param ip 玩家 IP（null 视为未达上限）
     * @return true 已达上限，false 仍可注册/进入
     */
    public boolean isIpAccountLimitReached(String ip) {
        int max = configManager.register().maxAccountsPerIp();
        if (max <= 0) return false;
        if (ip == null) return false;
        return dataManager.findByIp(ip).size() >= max;
    }

    /** 创建账号（哈希+写库）：强制注册专用（管理员绕过 IP 名额限制）；同名账号（含正版）已存在时拒绝，维持用户名全局唯一。name 为 null 时仅按 UUID 查重；ip 可为 null（记为 "unknown"） */
    private boolean createAccount(UUID uuid, String name, String password, String ip) {
        if (dataManager.hasAccountByName(name) || dataManager.hasAccount(uuid)) {
            return false;
        }
        String hash = PasswordHash.hashPassword(password, configManager.password().hashAlgorithm(), configManager.password().bcryptCost());
        dataManager.createPlayer(uuid, hash, ip != null ? ip : "unknown");
        return true;
    }

    /**
     * 强制注册：管理员绕过 IP 限制强制为玩家创建账号。
     * 同名账号已存在时返回 false。玩家在线时记录其当前 IP，离线时记为 "unknown"（下次登录时更新）。
     * 不会自动登录，玩家需自行 /login。
     */
    public boolean forceRegister(UUID uuid, String name, String password) {
        Player online = Bukkit.getPlayer(uuid);
        String ip = online != null ? SessionStore.clientIp(online) : null;
        if (!createAccount(uuid, name, password, ip)) return false;
        events.register(uuid, online);
        return true;
    }

    /** 配置阶段注册（Pre-join Dialog）：仅创建账号，登录状态与注册事件延迟到玩家进入世界时处理。IP 已满或同名账号已存在时拒绝 */
    public boolean registerConfig(UUID uuid, String name, String password, String ip) {
        // 前置快速判定（避免无谓的 bcrypt 计算）；权威判定在建号临界区内原子完成
        if (isIpAccountLimitReached(ip)) {
            return false;
        }
        if (dataManager.hasAccountByName(name) || dataManager.hasAccount(uuid)) {
            return false;
        }
        String hash = PasswordHash.hashPassword(password, configManager.password().hashAlgorithm(), configManager.password().bcryptCost());
        // 名额判定与建号原子完成：并发注册同一 IP 不会全部通过检查（防 max-accounts-per-ip 被绕过）
        return dataManager.createPlayerIfIpAllowed(uuid, hash, ip != null ? ip : "unknown",
                configManager.register().maxAccountsPerIp()) != null;
    }

    // ===== 注销 =====

    public void setUnregisterConfirmInvalidator(Consumer<UUID> invalidator) {
        this.unregisterConfirmInvalidator = invalidator;
    }

    /** 使注销确认失效（退出清理与凭据变更时调用） */
    void invalidateUnregisterConfirm(UUID uuid) {
        Consumer<UUID> invalidator = unregisterConfirmInvalidator;
        if (invalidator != null) invalidator.accept(uuid);
    }

    /**
     * 异步校验自助注销凭据：按账户持有情况校验密码与 2FA 验证码（均已绑定时两项都须通过），
     * 正版账户凭正版验证直接通过。bcrypt 校验在异步线程执行，结果回调回到玩家区域线程
     */
    public void verifyUnregisterCredentialsAsync(Player player, String password, String code, Consumer<Boolean> done) {
        UUID uuid = player.getUniqueId();
        PlayerData data = dataManager.getPlayer(uuid);
        if (data == null) {
            done.accept(false);
            return;
        }
        // 正版账户：正版验证即身份凭证，免凭据校验
        if (data.premium()) {
            done.accept(true);
            return;
        }
        boolean hasPassword = data.passwordHash() != null && !data.passwordHash().isEmpty();
        String secret = data.totpSecret();
        // 无密码账户：验证码为唯一凭据（HMAC 计算开销极小，同步校验）
        if (!hasPassword) {
            done.accept(secret != null && code != null && Totp.verifyCode(secret, code));
            return;
        }
        // 有密码账户：bcrypt 校验异步执行，验证码一并校验后回调
        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            boolean pwOk = password != null && PasswordHash.checkPassword(password, data.passwordHash());
            boolean codeOk = secret == null || (code != null && Totp.verifyCode(secret, code));
            boolean ok = pwOk && codeOk;
            player.getScheduler().run(plugin, task2 -> done.accept(ok), null);
        });
    }

    /**
     * 注销账号：删除账号记录、清除各服务持有的该玩家状态、按配置处理原版数据文件，最后触发注销事件。
     * @return true 账号存在并已注销；false 账号本就不存在
     */
    public boolean unregister(UUID uuid) {
        if (!dataManager.hasAccount(uuid)) {
            if (Debug.on()) {
                Debug.log("auth", "unregister %s: failed (no account)", Debug.shortId(uuid));
            }
            return false;
        }
        dataManager.removePlayer(uuid);
        clearServiceState(uuid);
        handleVanillaDataOnUnregister(uuid);
        events.unregister(uuid);
        return true;
    }

    /**
     * 清除各服务持有的该玩家状态：登录态、2FA 待验证与防重放计数、失败计数、过渡标记、
     * 登录方式标记与原版数据迁移标记。账号已不存在，这些状态若残留，同名重新注册的新账号会带上上一任的状态。
     */
    private void clearServiceState(UUID uuid) {
        sessions.invalidateLoggedIn(uuid);
        twoFactor.clearPending(uuid);
        twoFactor.clearPendingSecret(uuid);
        // 防重放计数一并清理：残留计数会误拒重绑定新密钥后的正确验证码（counter 单调消费）
        twoFactor.clearCounter(uuid);
        failProtection.clear(uuid);
        sessions.removeInvulnerablePending(uuid);
        sessions.consumeSpectatorPending(uuid);
        sessions.clearLoginSession(uuid);
        twoFactor.clearSession(uuid);
        modes.purge(uuid);
        // 该账号若仍有未完成的原版数据迁移：标记一并丢弃，同名重新注册得到同一 UUID 时不被旧数据覆盖
        plugin.dataMigration().abandon(uuid);
    }

    /** 按 account.real-delete 决定是否删除原版玩家数据；在线玩家延到退出事件（避免文件锁冲突） */
    private void handleVanillaDataOnUnregister(UUID uuid) {
        if (!configManager.settings().realUnreg()) {
            if (Debug.on()) {
                Debug.log("auth", "unregister %s: account removed, vanilla data kept (real-unreg off)",
                        Debug.shortId(uuid));
            }
            return;
        }
        // 记录注销时间，5 秒内拒绝重连，确保 .dat 删除完成
        sessions.markRecentUnregister(uuid);
        if (Bukkit.getPlayer(uuid) != null) {
            // 玩家在线：标记后由 PlayerQuitEvent 删除（避免文件锁冲突）
            if (Debug.on()) {
                Debug.log("auth", "unregister %s: account removed, vanilla data delete deferred to quit",
                        Debug.shortId(uuid));
            }
            sessions.addPendingDatDelete(uuid);
        } else {
            // 玩家离线：无文件锁，立即安排删除（异步：删除含等待 .dat 保存完成的重试循环，
            // 本方法可能由命令/API 在主线程调用，不得在此阻塞）
            if (Debug.on()) {
                Debug.log("auth", "unregister %s: account removed, vanilla data delete scheduled",
                        Debug.shortId(uuid));
            }
            playerFiles.deleteAsync(uuid);
        }
        // 顺手清理已过期的踢出记录、失败计数和注销拒绝重连记录，防止批量注销时累积
        expiredStateCleanup.run();
    }
}
