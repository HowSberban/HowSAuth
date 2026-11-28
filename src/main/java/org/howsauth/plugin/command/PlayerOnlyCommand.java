package org.howsauth.plugin.command;

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.howsauth.plugin.I18n;
import org.jetbrains.annotations.NotNull;

/**
 * 玩家专用命令入口：统一处理"非玩家执行者"的拒绝提示，子类只实现 {@link #run(Player, String[])}。
 * <p>
 * 登录检查不在此收口：各命令的判定条件与提示文案不同
 * （如 /login 是反向判断、/upgrade 允许升级冲突中的未登录玩家）。
 */
abstract class PlayerOnlyCommand implements BasicCommand {

    @Override
    public final void execute(CommandSourceStack stack, String @NotNull [] args) {
        CommandSender sender = stack.getSender();
        if (!(sender instanceof Player player)) {
            sender.sendMessage(I18n.msg("command.player_only"));
            return;
        }
        run(player, args);
    }

    /** 命令实际逻辑；执行者已保证是玩家 */
    protected abstract void run(Player player, String[] args);
}
