package org.howsauth.plugin.command;

import org.howsauth.plugin.HowSAuth;
import org.howsauth.plugin.I18n;
import org.howsauth.plugin.auth.UpgradeConflictService;
import org.bukkit.entity.Player;

import java.util.UUID;

/**
 * 升级指令：将离线账号升级为正版账号。
 * <p>
 * 普通阶段：/upgrade 标记升级，/upgrade cancel 取消。
 * 若正版验证发现目标 UUID 已有账号，升级流程暂停并提示选择：
 * /upgrade confirm 覆盖、/upgrade keep 不覆盖、/upgrade cancel 取消。
 */
public final class UpgradeAccountCommand extends PlayerOnlyCommand {

    private final HowSAuth plugin;

    public UpgradeAccountCommand(HowSAuth plugin) {
        this.plugin = plugin;
    }

    @Override
    protected void run(Player player, String[] args) {
        UUID uuid = player.getUniqueId();
        UpgradeConflictService.Confirmation conflict = plugin.accountModes().upgradeConflicts()
                .find(uuid, player.getName());
        if (!plugin.sessions().isLoggedIn(player) && conflict == null) {
            // 升级冲突阶段的玩家尚未登录，但必须允许其使用 /upgrade 完成选择
            player.sendMessage(I18n.msg("listener.must_login", player));
            return;
        }
        if (conflict != null) {
            if (args.length == 0) {
                player.sendMessage(I18n.msg("upgrade.conflict_usage", player));
                return;
            }
            UpgradeConflictService.Choice choice = switch (args[0].toLowerCase()) {
                case "confirm" -> UpgradeConflictService.Choice.OVERWRITE;
                case "keep" -> UpgradeConflictService.Choice.KEEP;
                case "cancel" -> UpgradeConflictService.Choice.CANCEL;
                default -> null;
            };
            if (choice == null) {
                player.sendMessage(I18n.msg("upgrade.conflict_usage", player));
                return;
            }
            if (choice == UpgradeConflictService.Choice.CANCEL) {
                cancelConflict(player, conflict);
                return;
            }
            // 先记录选择并踢出；实际迁移在 PlayerQuitEvent 收尾时执行
            plugin.accountModes().upgradeConflicts().defer(uuid, conflict.premiumUuid(), choice);
            player.kick(I18n.msg("upgrade.conflict_kicked", player));
            return;
        }

        if (plugin.accounts().isPremium(player)) {
            player.sendMessage(I18n.msg("upgrade.already_premium", player));
            return;
        }
        if (!plugin.config().premium().enabled() || !plugin.config().premium().upgradeEnabled()) {
            player.sendMessage(I18n.msg("feature.disabled", player));
            return;
        }
        if (!plugin.accounts().hasAccount(uuid)) {
            player.sendMessage(I18n.msg("upgrade.no_account", player));
            return;
        }

        if (args.length > 0) {
            if (args[0].equalsIgnoreCase("cancel")) {
                player.sendMessage(I18n.msg(plugin.accountModes().cancelUpgrade(uuid)
                        ? "upgrade.cancelled" : "upgrade.nothing_to_cancel", player));
            } else {
                player.sendMessage(I18n.msg("upgrade.usage", player));
            }
            return;
        }

        // 无参数：原有切换语义
        if (plugin.accountModes().toggleUpgrade(uuid)) {
            player.sendMessage(I18n.msg("upgrade.marked_success", player));
        } else {
            player.sendMessage(I18n.msg("upgrade.cancelled", player));
        }
    }

    /**
     * 世界内取消升级冲突：清掉冲突与升级标记后踢出。
     * 当前连接已经是目标正版 UUID，只有重新连接才能回到离线账号。
     * <p>
     * 包可见：测试可直接驱动，无需构造命令栈。
     */
    void cancelConflict(Player player, UpgradeConflictService.Confirmation conflict) {
        plugin.loginFlow().cancelUpgradeConflict(conflict.premiumUuid());
        player.kick(I18n.msg("upgrade.cancel_kicked", player));
    }
}
