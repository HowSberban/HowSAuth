package org.howsauth.plugin.dialog;

import io.papermc.paper.connection.PlayerConfigurationConnection;
import io.papermc.paper.event.connection.configuration.AsyncPlayerConnectionConfigureEvent;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.howsauth.plugin.Debug;
import org.howsauth.plugin.HowSAuth;
import org.howsauth.plugin.I18n;
import org.howsauth.plugin.auth.AccountLifecycle;
import org.howsauth.plugin.auth.FailProtection;
import org.howsauth.plugin.auth.LoginFlow;
import org.howsauth.plugin.auth.SessionStore;
import org.howsauth.plugin.auth.TwoFactorAuth;
import org.howsauth.plugin.auth.LoginEntryResolver;
import org.howsauth.plugin.auth.UpgradeConflictService;
import org.howsauth.plugin.config.ConfigManager;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Pre-join Dialog 登录（Paper 配置阶段事件，1.21.6+）：
 * 玩家进入世界前弹窗完成登录/注册，认证成功才放行，登录前不接收任何世界信息（坐标保护天然不需要）。
 * 流程：配置阶段事件 → 弹窗阻塞等待提交 → 认证成功记录结果 → 进入世界由 onJoin 消费结果收尾。
 * 回退聊天栏提示：Dialog 未启用 / 客户端&lt;1.21.6 / 正版或会话命中（未绑定 2FA）/ 已登录；超时按 kick-on-timeout 踢出或放行收尾。
 * <p>
 * 本类只负责配置阶段状态机；窗口展示与确认回调在 {@link PreJoinDialogFlow}，
 * 会话对象在 {@link PreJoinSession}，客户端能力/语言解析在 {@link PreJoinClientSupport}。
 */
public final class PreJoinAuthListener implements Listener {

    /** 配置阶段认证结果（玩家进入世界时消费） */
    public enum AuthOutcome {
        /** 密码/双因素验证通过 */
        LOGIN,
        /** 注册完成 */
        REGISTER
    }

    private final HowSAuth plugin;
    private final SessionStore sessions;
    private final AccountLifecycle accounts;
    private final TwoFactorAuth twoFactor;
    // 配置阶段认证结果：UUID → 结果（进入世界时移除）
    private final Map<UUID, AuthOutcome> outcomes = new ConcurrentHashMap<>();
    // 活跃的配置阶段会话（Dialog 提交回调查找）
    private final Map<UUID, PreJoinSession> configSessions = new ConcurrentHashMap<>();
    // 配置阶段玩家名认领：先到者持续占有连接，后来者被拒（离线模式同名解析为同一 UUID）
    private final NameClaims nameClaims;
    private final PreJoinDialogFlow dialogs;
    // timeout=0 时由配置阶段连接生命周期负责释放 Session
    private static final int CONFIG_WAIT_FALLBACK_SECONDS = 600;
    /** 等待期间的连接存活检查间隔（毫秒）：客户端断开后尽快收尾，不必空等到超时 */
    private static final long WAIT_POLL_MILLIS = 250L;

    public PreJoinAuthListener(HowSAuth plugin, SessionStore sessions,
                               FailProtection failProtection, TwoFactorAuth twoFactor,
                               AccountLifecycle accounts, LoginFlow loginFlow, DialogManager dialogManager) {
        this.plugin = plugin;
        this.sessions = sessions;
        this.accounts = accounts;
        this.twoFactor = twoFactor;
        this.nameClaims = new NameClaims(plugin.config());
        this.dialogs = new PreJoinDialogFlow(plugin, loginFlow, twoFactor, accounts,
                failProtection, dialogManager, configSessions);
    }

    /**
     * 玩家进入世界后释放名字认领：play 阶段起服务端的同名单会话检查接管，
     * 插件侧的配置阶段认领不再需要（不释放会让名字在 TTL 内无法被重新连接使用）。
     */
    public void releaseClaim(String name) {
        nameClaims.releaseByName(name);
    }

    /** 玩家进入世界时消费配置阶段认证结果（无结果返回 null，走正常登录流程） */
    public AuthOutcome consume(Player player) {
        AuthOutcome outcome = outcomes.remove(player.getUniqueId());
        if (Debug.on()) {
            Debug.log("dialog", "consume pre-join result for %s: %s", player.getName(),
                    outcome != null ? outcome : "none");
        }
        return outcome;
    }

    /** 配置阶段是否已完成认证（供出生点决策查询，不消费结果） */
    public boolean hasCompleted(UUID uuid) {
        return outcomes.containsKey(uuid);
    }

    /** 当前处于 Pre-join 等待中的玩家名（供管理命令补全）。 */
    public Set<String> waitingPlayerNames() {
        Set<String> names = new LinkedHashSet<>();
        for (PreJoinSession session : configSessions.values()) {
            if (session.kicked || session.fallback) continue;
            String name = session.connection.getProfile().getName();
            if (name != null) names.add(name);
        }
        return names;
    }

    /** 管理员强制放行的结果。 */
    public enum ForceResult {
        /** 已标记成功并唤醒配置线程。 */
        COMPLETED,
        /** 当前没有该玩家的 Pre-join 会话。 */
        NOT_WAITING,
        /** 会话存在，但该 UUID 没有账号，不能强制登录。 */
        NO_ACCOUNT
    }

    /**
     * 管理员强制放行处于 Pre-join Dialog 的玩家：只标记会话成功并释放闭锁，
     * 后续 outcome 消费与进入世界收尾仍走现有流程。
     * <p>
     * 调用方需具备管理员权限；本方法绕过密码/2FA，不创建账号。
     */
    public ForceResult forceLogin(String playerName) {
        if (playerName == null) return ForceResult.NOT_WAITING;
        synchronized (configSessions) {
            UUID target = null;
            PreJoinSession targetSession = null;
            for (Map.Entry<UUID, PreJoinSession> entry : configSessions.entrySet()) {
                String name = entry.getValue().connection.getProfile().getName();
                if (playerName.equalsIgnoreCase(name)) {
                    target = entry.getKey();
                    targetSession = entry.getValue();
                    break;
                }
            }
            if (target == null || targetSession == null
                    || configSessions.get(target) != targetSession
                    || targetSession.kicked || targetSession.fallback) {
                return ForceResult.NOT_WAITING;
            }
            if (!accounts.hasAccount(target)) {
                return ForceResult.NO_ACCOUNT;
            }
            targetSession.success = true;
            targetSession.latch.countDown();
            return ForceResult.COMPLETED;
        }
    }

    /**
     * 注册配置阶段会话：同 UUID 的重连/并发连接会接管旧会话，
     * 旧会话标记踢出并释放闭锁，避免其回调失效后遗留阻塞线程。
     */
    private PreJoinSession openSession(UUID uuid, PlayerConfigurationConnection conn) {
        PreJoinSession session = new PreJoinSession(conn);
        synchronized (configSessions) {
            PreJoinSession previous = configSessions.put(uuid, session);
            if (previous != null) {
                previous.kicked = true;
                previous.latch.countDown();
                previous.connection.disconnect(I18n.msgForLocale("listener.login_timeout",
                        PreJoinClientSupport.resolveLocale(previous.connection)));
            }
        }
        return session;
    }

    /**
     * 配置阶段升级冲突：弹窗等待选择；选择后先断开连接，再异步执行迁移。
     * 未选择超时：kick-on-timeout 开启则断连，否则放行进入世界由命令补选。
     */
    private void handleUpgradeConflict(PlayerConfigurationConnection conn, UUID sessionUuid,
                                       UUID premiumUuid, String name) {
        PreJoinSession session = openSession(sessionUuid, conn);
        String locale = PreJoinClientSupport.resolveLocale(conn);
        try {
            dialogs.showUpgradeConflict(session, sessionUuid, locale);
            int configuredTimeout = plugin.config().login().timeout();
            int timeout = configuredTimeout > 0 ? configuredTimeout : CONFIG_WAIT_FALLBACK_SECONDS;
            // 闭锁结果只用于诊断：是否拿到选择由 session.upgradeChoice 判定
            // （窗口发送失败同样会立即释放闭锁，与真正超时表现为同一状态）
            boolean signalled = awaitSession(session, timeout);
            if (!signalled && Debug.on()) {
                Debug.log("dialog", "upgrade conflict wait for %s ended without signal (connected=%s, %ss)",
                        Debug.shortId(sessionUuid), conn.isConnected(), timeout);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (configSessions) {
                configSessions.remove(sessionUuid, session);
            }
        }
        completeUpgradeConflict(conn, premiumUuid, name, session, locale);
    }

    /**
     * 升级冲突等待结束后的收尾：应用玩家选择。
     * <p>
     * 覆盖/不覆盖在配置阶段内应用完成后直接放行：玩家尚在配置阶段、未进入世界，
     * 此处的迁移不与服务端的玩家数据读写竞争，因此无需断线重连。
     * 取消必须断开：当前连接已经是目标正版 UUID，只有重新连接才能回到离线账号。
     * <p>
     * 名字认领只在断连/被接管时释放；继续进入世界的连接由 onJoin 统一释放。
     * <p>
     * 包可见：测试可直接注入选择结果驱动本方法，无需真实弹窗。
     */
    void completeUpgradeConflict(PlayerConfigurationConnection conn, UUID premiumUuid,
                                 String name, PreJoinSession session, String locale) {
        // 被接管的旧会话：连接已被断开，本次选择不再生效
        if (session.kicked) {
            nameClaims.release(name, conn);
            return;
        }
        UpgradeConflictService.Choice choice = session.upgradeChoice;
        if (!conn.isConnected()) {
            // 客户端已离开：没人等待结果，但玩家已经做出的选择仍要落地
            nameClaims.release(name, conn);
            if (choice == UpgradeConflictService.Choice.CANCEL) {
                plugin.loginFlow().cancelUpgradeConflict(premiumUuid);
            } else if (choice != null) {
                plugin.loginFlow().resolveUpgradeConflict(premiumUuid, choice);
            }
            return;
        }
        // 窗口发送失败：与普通登录路径同口径，放行进世界由 /upgrade 完成选择。
        // 认领保留到 onJoin 释放，避免配置阶段末尾出现同名竞争。
        if (session.fallback) return;
        if (choice == null) {
            // 未选择即超时：kick-on-timeout 关闭时放行进世界由 /upgrade 补选
            if (plugin.config().login().kickOnTimeout()) {
                disconnectAndRelease(conn, name, "listener.login_timeout", locale);
            }
            return;
        }
        if (choice == UpgradeConflictService.Choice.OVERWRITE) {
            // 覆盖：账号记录迁移成功即继续进服，玩家无需断线重连
            // （文件迁移失败由结算处理——备份原数据并记录通知——不会走到下面的断连）
            if (plugin.loginFlow().resolveUpgradeConflictAwaitingData(premiumUuid, choice)) {
                if (Debug.on()) {
                    Debug.log("dialog", "upgrade conflict for %s: overwrite applied, continuing into world",
                            Debug.shortId(premiumUuid));
                }
                return;
            }
            disconnectAndRelease(conn, name, "upgrade.migration_failed", locale);
            return;
        }
        if (choice == UpgradeConflictService.Choice.CANCEL) {
            // 取消后当前连接仍是目标正版 UUID；必须断线，重连时才能回到离线账号
            plugin.loginFlow().cancelUpgradeConflict(premiumUuid);
            disconnectAndRelease(conn, name, "upgrade.cancel_kicked", locale);
            return;
        }
        // 不覆盖：只删除离线记录，保留目标正版数据，配置阶段内应用完成后直接放行
        boolean applied = plugin.loginFlow().resolveUpgradeConflict(premiumUuid, choice);
        if (applied) {
            if (Debug.on()) {
                Debug.log("dialog", "upgrade conflict for %s: %s applied, continuing into world",
                        Debug.shortId(premiumUuid), choice);
            }
            return;
        }
        disconnectAndRelease(conn, name, "upgrade.migration_failed", locale);
    }

    private void disconnectAndRelease(PlayerConfigurationConnection conn, String name,
                                      String messageKey, String locale) {
        nameClaims.release(name, conn);
        conn.disconnect(I18n.msgForLocale(messageKey, locale));
    }

    /**
     * 放行进入世界：连接若已断开，onJoin 不会执行，这里立即释放名字认领，
     * 避免同名重连在 TTL 内被"已在连接中"拒绝。
     */
    private void passToWorld(PlayerConfigurationConnection conn, String name) {
        if (!conn.isConnected()) {
            nameClaims.release(name, conn);
        }
    }

    /**
     * 分段等待配置阶段结果：每 {@link #WAIT_POLL_MILLIS} 毫秒检查一次连接是否仍在。
     * 客户端断开立即返回，避免等待线程与名字认领被空占到认证超时。
     * @return true 闭锁已释放（认证完成/失败/回退）；false 连接已断开或等待超时
     */
    static boolean awaitSession(PreJoinSession session, int timeoutSeconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (session.connection.isConnected()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return false;
            if (session.latch.await(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(WAIT_POLL_MILLIS)),
                    TimeUnit.NANOSECONDS)) {
                return true;
            }
        }
        return false;
    }

    @EventHandler
    public void onConfigure(AsyncPlayerConnectionConfigureEvent event) {
        PlayerConfigurationConnection conn = event.getConnection();
        UUID uuid = conn.getProfile().getId();
        String name = conn.getProfile().getName();
        // 认领名字必须最先执行：认领失败时不得触碰任何共享状态
        if (!claimName(conn, uuid, name)) return;
        clearStaleSessionState(uuid);
        // 升级到已存在正版 UUID：优先询问覆盖策略，不进入普通登录/注册窗口
        if (askUpgradeConflictOrPass(conn, uuid, name)) return;
        // 无凭据账号在配置阶段先行处理（弹窗会一直卡到超时）
        if (rejectNoUsableLoginMethod(conn, uuid, name)) return;
        // 三类无需窗口的放行：窗口关闭 / 已登录（reconfigure）/ 客户端不支持配置阶段窗口
        if (passWithoutDialog(conn, uuid, name)) return;

        // 登录入口判断与命令路径共用：正版/会话/2FA/无密码账户只在这里判定一次
        LoginEntryResolver.LoginEntry entry = plugin.auth().loginEntry()
                .resolve(uuid, PreJoinClientSupport.clientIp(conn));
        // 免密与 2FA 会话命中：不进窗口，交给 onJoin 收尾
        if (passAutoLogin(conn, uuid, name, entry)) return;

        String locale = PreJoinClientSupport.resolveLocale(conn);
        PreJoinSession session = awaitAuthentication(conn, uuid, locale, entry);
        finishDialog(conn, uuid, name, session, locale);
    }

    /**
     * 认领玩家名：先到者持续占有连接，后来者直接拒绝（"您已登录此服务器"）。
     * <p>
     * 离线模式同名解析为同一 UUID，而服务端的同名单会话检查要到创建 ServerPlayer（play 阶段）才生效，
     * 配置阶段的同名竞争只能在此拦截。也正因如此，认领失败时必须立即返回、不得触碰任何共享状态——
     * 否则会清掉先到者正在进行的认证结果。
     * @return true 认领成功可继续；false 已被占用（连接已断开）
     */
    private boolean claimName(PlayerConfigurationConnection conn, UUID uuid, String name) {
        if (nameClaims.claim(name, conn)) return true;
        if (Debug.on()) {
            Debug.log("dialog", "pre-join %s: name already claimed, disconnect", Debug.shortId(uuid));
        }
        conn.disconnect(I18n.msgForLocale("prelogin.already_online", PreJoinClientSupport.resolveLocale(conn)));
        return false;
    }

    /**
     * 清除上次连接可能残留的会话状态：认证结果与 2FA 待验证标记
     * （pre-join 阶段断开无 PlayerQuitEvent → clearSession 不执行，残留的 pending2fa
     *  会让下次连接的密码玩家凭旧会话状态直接 /2fa 跳过密码验证）。
     */
    private void clearStaleSessionState(UUID uuid) {
        if (uuid == null) return;
        outcomes.remove(uuid);
        twoFactor.clearPending(uuid);
    }

    /**
     * 升级到已存在正版 UUID：优先询问覆盖策略，不进入普通登录/注册窗口；
     * 无窗口（未启用或客户端不支持）时放行进世界，由 JoinAuthFlow 以登录前限制 + 命令完成选择。
     * <p>
     * profile UUID 可能是离线 UUID，故冲突同时按 UUID 与用户名匹配。
     * @return true 已处理（弹窗或放行），调用方应直接返回
     */
    private boolean askUpgradeConflictOrPass(PlayerConfigurationConnection conn, UUID uuid, String name) {
        UpgradeConflictService.Confirmation conflict = plugin.accountModes().upgradeConflicts().find(uuid, name);
        if (conflict == null) return false;
        if (uuid == null) return true;
        if (!plugin.config().login().dialogEnabled()
                || PreJoinClientSupport.dialogsUnsupported(uuid)) {
            passToWorld(conn, name);
            return true;
        }
        handleUpgradeConflict(conn, uuid, conflict.premiumUuid(), name);
        return true;
    }

    /**
     * 无凭据账号（无密码、未绑 2FA、非正版）：配置阶段先行处理。
     * <p>
     * AsyncPlayerConnectionConfigureEvent 早于 onPreLogin 的 AsyncPlayerPreLoginEvent，
     * 弹窗验证会卡死到超时（reject 开关在 dialog 场景轮不到），此处与连接层拦截口径一致。
     * @return true 已处理（断连或放行），调用方应直接返回
     */
    private boolean rejectNoUsableLoginMethod(PlayerConfigurationConnection conn, UUID uuid, String name) {
        if (uuid == null || !accounts.hasAccount(uuid) || !accounts.hasNoUsableLoginMethod(uuid)) {
            return false;
        }
        if (plugin.config().protectionMisc().rejectNoAuthAccount()) {
            if (Debug.on()) {
                Debug.log("dialog", "pre-join %s: no usable login method, disconnect", Debug.shortId(uuid));
            }
            // 连接就此断开，不会进入游戏，立即释放名字认领
            nameClaims.release(name, conn);
            conn.disconnect(I18n.msgForLocale("prelogin.account_locked",
                    PreJoinClientSupport.resolveLocale(conn)));
            return true;
        }
        // 放行：跳过验证窗口（无凭据永远验不过），由 onJoin 的 beginAuthFlow 挂起至超时踢出
        passToWorld(conn, name);
        return true;
    }

    /**
     * 三种不需要配置阶段窗口的情形，一并放行进世界：
     * 窗口未启用（回退聊天栏）、已登录（reconfigure 场景）、客户端不支持配置阶段 Dialog
     * （&lt;1.21.6 收到 Show Dialog 包会断连，同样回退聊天栏提示）。
     * @return true 已放行，调用方应直接返回
     */
    private boolean passWithoutDialog(PlayerConfigurationConnection conn, UUID uuid, String name) {
        if (!plugin.config().login().dialogEnabled()) {
            if (Debug.on()) {
                Debug.log("dialog", "pre-join %s: dialog disabled, fallback to chat", Debug.shortId(uuid));
            }
            passToWorld(conn, name);
            return true;
        }
        if (uuid == null || sessions.isLoggedIn(uuid)) {
            if (Debug.on()) {
                Debug.log("dialog", "pre-join %s: already logged in, pass", Debug.shortId(uuid));
            }
            passToWorld(conn, name);
            return true;
        }
        if (PreJoinClientSupport.dialogsUnsupported(uuid)) {
            if (Debug.on()) {
                Debug.log("dialog", "pre-join %s: dialogs unsupported, fallback to chat", Debug.shortId(uuid));
            }
            passToWorld(conn, name);
            return true;
        }
        return false;
    }

    /**
     * 免密放行：正版非回退或 IP 会话命中时由 onJoin 的免密分支收尾；
     * 无密码账户仅在 2FA 会话命中时记下登录结果直接放行（跳过验证码窗口）。
     * @return true 已放行，调用方应直接返回
     */
    private boolean passAutoLogin(PlayerConfigurationConnection conn, UUID uuid, String name,
                                  LoginEntryResolver.LoginEntry entry) {
        if (entry.requiresTwoFactor()) return false;
        if (entry.autoLogin()) {
            if (Debug.on()) {
                Debug.log("dialog", "pre-join %s: auto login (premium/session), pass", Debug.shortId(uuid));
            }
            passToWorld(conn, name);
            return true;
        }
        if (entry.passwordlessAutoLogin()) {
            if (Debug.on()) {
                Debug.log("dialog", "pre-join %s: passwordless 2FA session, mark login", Debug.shortId(uuid));
            }
            outcomes.put(uuid, AuthOutcome.LOGIN);
            passToWorld(conn, name);
            return true;
        }
        return false;
    }

    /**
     * 弹出登录/注册/验证码窗口并阻塞配置线程直到认证完成或超时
     * （虚拟线程阻塞开销极小；配置超时为 0 表示聊天流程无超时，但配置阶段仍需有上限，
     * 避免客户端断开后 latch 无人释放）。会话在返回前已从 configSessions 移除并记录结果。
     */
    private PreJoinSession awaitAuthentication(PlayerConfigurationConnection conn, UUID uuid,
                                              String locale, LoginEntryResolver.LoginEntry entry) {
        PreJoinSession session = openSession(uuid, conn);
        try {
            showAuthDialog(session, uuid, locale, entry);
            int timeout = dialogTimeout(entry.hasAccount());
            // 闭锁结果只用于诊断：认证结果由会话的成功/踢出/回退标记判定
            boolean signalled = awaitSession(session, timeout);
            if (!signalled && Debug.on()) {
                Debug.log("dialog", "pre-join %s: dialog wait ended without signal (connected=%s, %ss)",
                        Debug.shortId(uuid), conn.isConnected(), timeout);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            recordOutcome(uuid, session);
        }
        return session;
    }

    /** 按登录入口选择窗口：免密或无密码账户跳过密码窗口直接验证验证码，其余按有无账号区分登录/注册 */
    private void showAuthDialog(PreJoinSession session, UUID uuid, String locale,
                                LoginEntryResolver.LoginEntry entry) {
        boolean isLogin = entry.hasAccount();
        if (Debug.on()) {
            String type = (entry.autoLogin() || (isLogin && entry.passwordless())) ? "2fa"
                    : isLogin ? "login" : "register";
            Debug.log("dialog", "pre-join %s: show %s dialog", Debug.shortId(uuid), type);
        }
        if (entry.autoLogin() || (isLogin && entry.passwordless())) {
            session.passwordless2fa = true;
            twoFactor.markPending(uuid);
            dialogs.show2fa(session, uuid, locale, null);
        } else if (isLogin) {
            dialogs.showLogin(session, uuid, locale, null);
        } else {
            dialogs.showRegister(session, uuid, locale, null);
        }
    }

    /** 配置阶段等待上限：0 按聊天流程"不限时"处理，但仍需兜底，避免客户端断开后 latch 无人释放 */
    private int dialogTimeout(boolean isLogin) {
        ConfigManager cfg = plugin.config();
        int configuredTimeout = isLogin ? cfg.login().timeout() : cfg.login().registerTimeout();
        return configuredTimeout > 0 ? configuredTimeout : CONFIG_WAIT_FALLBACK_SECONDS;
    }

    /** 会话收尾：从 configSessions 移除，并把成功的认证结果留给 onJoin 消费 */
    private void recordOutcome(UUID uuid, PreJoinSession session) {
        synchronized (configSessions) {
            boolean current = configSessions.get(uuid) == session;
            configSessions.remove(uuid, session);
            if (current && session.success && !session.kicked && !session.fallback) {
                outcomes.put(uuid, session.registered ? AuthOutcome.REGISTER : AuthOutcome.LOGIN);
                if (Debug.on()) {
                    Debug.log("dialog", "record pre-join result for %s: %s", Debug.shortId(uuid),
                            session.registered ? "REGISTER" : "LOGIN");
                }
            }
        }
    }

    /** 窗口结束后的收尾：被接管/客户端离开/回退聊天栏/认证成功/超时未完成 */
    private void finishDialog(PlayerConfigurationConnection conn, UUID uuid, String name,
                              PreJoinSession session, String locale) {
        // 被接管的旧会话：连接已被 disconnect，不会进入游戏，释放名字认领
        if (session.kicked) {
            nameClaims.release(name, conn);
            return;
        }
        // 等待期间客户端断开：不会进入游戏，立即释放名字认领
        // （否则同名重连要等满认证超时/TTL 才被接受，玩家会收到"已在连接中"）
        if (!conn.isConnected()) {
            nameClaims.release(name, conn);
            return;
        }
        // 发送窗口失败回退聊天栏：仍会进入游戏，认领由 onJoin 释放
        if (session.fallback) return;
        if (session.success) return;
        // 超时未完成：kick-on-timeout 开启时踢出（连接断开，释放认领）；
        // 关闭时由 onJoin 的 beginAuthFlow 接管（仍会进入游戏，认领保留到 onJoin）
        if (plugin.config().login().kickOnTimeout()) {
            nameClaims.release(name, conn);
            conn.disconnect(I18n.msgForLocale("listener.login_timeout", locale));
        }
    }

}
