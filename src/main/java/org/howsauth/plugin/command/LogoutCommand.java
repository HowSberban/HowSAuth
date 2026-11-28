package org.howsauth.plugin.command;

import org.howsauth.plugin.I18n;
import org.howsauth.plugin.auth.LoginFlow;
import org.howsauth.plugin.auth.SessionStore;
import org.bukkit.entity.Player;

public final class LogoutCommand extends PlayerOnlyCommand {

    private final LoginFlow loginFlow;
    private final SessionStore sessions;

    public LogoutCommand(LoginFlow loginFlow, SessionStore sessions) {
        this.loginFlow = loginFlow;
        this.sessions = sessions;
    }

    @Override
    protected void run(Player player, String[] args) {
        if (!sessions.isLoggedIn(player)) {
            player.sendMessage(I18n.msg("logout.not_logged_in", player));
            return;
        }

        // 登出流程：进入待登录状态 → 踢出服务器
        // 退出位置由退出流程统一保存（PlayerListener#onQuit 对本次连接已认证的玩家保存）
        loginFlow.forceLogout(player.getUniqueId());
        player.kick(I18n.msg("logout.success", player));
    }
}
