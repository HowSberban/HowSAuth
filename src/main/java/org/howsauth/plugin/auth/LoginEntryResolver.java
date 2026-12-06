package org.howsauth.plugin.auth;

import java.util.UUID;

/**
 * 登录入口判断：把“这次连接应该免密、走密码、走 2FA，还是走注册”的判断集中在一处，
 * 供配置阶段 Dialog 与进入世界后的命令路径共用。
 * <p>
 * 本类只做只读查询，不弹窗、不挂起、不踢人、不修改状态；两条路径根据同一个 LoginEntry
 * 决定各自的展示方式，避免正版/会话/2FA 条件在两个入口各写一遍。
 */
public final class LoginEntryResolver {

    private final AccountLifecycle accounts;
    private final AccountModeSwitch modes;
    private final SessionStore sessions;
    private final TwoFactorAuth twoFactor;

    LoginEntryResolver(AccountLifecycle accounts, AccountModeSwitch modes,
                       SessionStore sessions, TwoFactorAuth twoFactor) {
        this.accounts = accounts;
        this.modes = modes;
        this.sessions = sessions;
        this.twoFactor = twoFactor;
    }

    public LoginEntry resolve(UUID uuid, String ip) {
        boolean hasAccount = accounts.hasAccount(uuid);
        boolean premium = hasAccount && accounts.isPremium(uuid);
        boolean premiumFallback = premium && modes.isPremiumFallback(uuid);
        boolean passwordless = hasAccount && accounts.isPasswordless(uuid);
        boolean sessionHit = hasAccount && sessions.hasSession(uuid, ip);
        boolean twoFactorSessionHit = hasAccount && twoFactor.hasSession(uuid, ip);
        boolean requiresTwoFactor = hasAccount && twoFactor.requiresAtLogin(uuid, ip);
        boolean hasTwoFactorSecret = hasAccount && twoFactor.hasTotpSecret(uuid);
        boolean noUsableLoginMethod = hasAccount && accounts.hasNoUsableLoginMethod(uuid);
        return new LoginEntry(hasAccount, premium, premiumFallback, passwordless,
                sessionHit, twoFactorSessionHit, requiresTwoFactor,
                hasTwoFactorSecret, noUsableLoginMethod);
    }

    /**
     * 一次登录入口的共享判断结果。
     * <p>
     * 这些字段是两条路径共同的事实；如何展示由 Dialog 或命令路径决定。
     */
    public record LoginEntry(
            boolean hasAccount,
            boolean premium,
            boolean premiumFallback,
            boolean passwordless,
            boolean sessionHit,
            boolean twoFactorSessionHit,
            boolean requiresTwoFactor,
            boolean hasTwoFactorSecret,
            boolean noUsableLoginMethod
    ) {
        /** 可跳过密码：正版且非回退，或登录会话命中。 */
        public boolean autoLogin() {
            return (premium && !premiumFallback) || sessionHit;
        }

        /** 无密码账户的 2FA 会话命中：可跳过密码与验证码直接登录。 */
        public boolean passwordlessAutoLogin() {
            return passwordless && twoFactorSessionHit;
        }
    }
}
