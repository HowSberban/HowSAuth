package org.howsauth.plugin.command;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;

import io.papermc.paper.command.brigadier.CommandSourceStack;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.howsauth.plugin.support.MockBukkitHarness;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockbukkit.mockbukkit.command.ConsoleCommandSenderMock;

import java.util.concurrent.TimeUnit;

/**
 * 玩家专用命令入口：非玩家执行者必须在进入命令逻辑之前被拒绝，
 * 且只收到一条"仅玩家可用"提示。
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PlayerOnlyCommandTest {

    private MockBukkitHarness env;

    @BeforeEach
    void setUp() throws Exception {
        env = MockBukkitHarness.start("hsauth-command-guard-");
    }

    @AfterEach
    void tearDown() {
        if (env != null) {
            env.close();
        }
    }

    @Test
    void nonPlayerSenderIsRejectedBeforeTheCommandBodyRuns() {
        ConsoleCommandSenderMock console = (ConsoleCommandSenderMock) env.server().getConsoleSender();
        PlayerOnlyCommand command = new PlayerOnlyCommand() {
            @Override
            protected void run(Player player, String[] args) {
                fail("the command body must not run for a non-player sender");
            }
        };

        command.execute(new FakeStack(console), new String[0]);

        Component message = console.nextComponentMessage();
        assertNotNull(message, "a non-player sender must receive the player-only message");
    }

    /** 最小命令来源：测试路径只用到发送者 */
    private record FakeStack(CommandSender sender) implements CommandSourceStack {
        @Override
        public Location getLocation() {
            return null;
        }

        @Override
        public CommandSender getSender() {
            return sender;
        }

        @Override
        public Entity getExecutor() {
            return null;
        }

        @Override
        public CommandSourceStack withLocation(Location location) {
            return this;
        }

        @Override
        public CommandSourceStack withExecutor(Entity entity) {
            return this;
        }
    }
}
