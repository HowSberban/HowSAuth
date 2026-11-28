package org.howsauth.plugin.command;

import org.howsauth.plugin.HowSAuth;
import org.howsauth.plugin.I18n;
import org.howsauth.plugin.auth.PasswordValidator;
import org.bukkit.entity.Player;

/** 为无密码账户设置密码（/addpassword <新密码> <确认新密码>），已有密码的账户请使用 /changepassword */
public final class AddPasswordCommand extends PlayerOnlyCommand {

    private final HowSAuth plugin;

    public AddPasswordCommand(HowSAuth plugin) {
        this.plugin = plugin;
    }

    @Override
    protected void run(Player player, String[] args) {
        if (!plugin.sessions().isLoggedIn(player)) {
            player.sendMessage(I18n.msg("listener.must_login", player));
            return;
        }

        if (!plugin.accounts().isPasswordless(player.getUniqueId())) {
            player.sendMessage(I18n.msg("addpassword.has_password", player));
            return;
        }

        if (args.length < 2) {
            player.sendMessage(I18n.msg("addpassword.usage", player));
            return;
        }

        String password = args[0];
        String confirm = args[1];

        if (!password.equals(confirm)) {
            player.sendMessage(I18n.msg("register.password_mismatch", player));
            return;
        }

        if (PasswordValidator.invalid(plugin, player, password)) return;

        // 异步设置：bcrypt 哈希耗时，避免阻塞玩家区域线程；回调在玩家区域线程执行
        plugin.loginFlow().addPasswordAsync(player, password, success ->
                player.sendMessage(I18n.msg(success ? "addpassword.success" : "addpassword.failed", player)));
    }
}
