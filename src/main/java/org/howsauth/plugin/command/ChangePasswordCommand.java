package org.howsauth.plugin.command;

import org.howsauth.plugin.HowSAuth;
import org.howsauth.plugin.I18n;
import org.howsauth.plugin.auth.PasswordValidator;
import org.bukkit.entity.Player;

public final class ChangePasswordCommand extends PlayerOnlyCommand {

    private final HowSAuth plugin;

    public ChangePasswordCommand(HowSAuth plugin) {
        this.plugin = plugin;
    }

    @Override
    protected void run(Player player, String[] args) {
        if (!plugin.sessions().isLoggedIn(player)) {
            player.sendMessage(I18n.msg("listener.must_login", player));
            return;
        }

        // 无密码账户没有旧密码，设置密码走 /addpassword
        if (plugin.accounts().isPasswordless(player.getUniqueId())) {
            player.sendMessage(I18n.msg("changepw.use_addpassword", player));
            return;
        }

        if (args.length < 2) {
            player.sendMessage(I18n.msg("changepw.usage", player));
            return;
        }

        String oldPassword = args[0];
        String newPassword = args[1];

        if (PasswordValidator.invalid(plugin, player, newPassword)) return;

        // 异步修改：旧密码校验与新密码哈希（bcrypt 耗时）在异步线程执行，回调回到玩家区域线程
        plugin.loginFlow().changePasswordAsync(player, oldPassword, newPassword, success ->
                player.sendMessage(I18n.msg(success ? "changepw.success" : "changepw.incorrect_old", player)));
    }
}
