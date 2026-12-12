package com.vt.vt.cleaner;

import java.nio.file.Path;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.vt.vt.config.ConfigCommon;
import com.vt.vt.debug.ModMemoryProfiler;

import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleMenuProvider;
import net.neoforged.fml.loading.FMLPaths;

public class VTCommandRegistry {

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
            Commands.literal("vt")
                // 1. 手動立即清理：/vt clean
                .then(Commands.literal("clean")
                    .requires(src -> ConfigCommon.CLEANER_PERMISSION.get().hasPermission(src))
                    .executes(ctx -> {
                        int count = TrashCleanerService.executeCleanup(ctx.getSource().getServer());
                        ctx.getSource().sendSuccess(() -> Component.translatable("vt.command.clean.success", count), true);
                        return count;
                    })
                )
                // 2. 查看回檔倉庫：/vt rollback [回檔編號]
                .then(Commands.literal("rollback")
                    .requires(src -> ConfigCommon.CLEANER_PERMISSION.get().hasPermission(src))
                    .executes(ctx -> handleRollbackCommand(ctx.getSource(), 1))
                    .then(Commands.argument("index", IntegerArgumentType.integer(1))
                        .executes(ctx -> {
                            int idx = IntegerArgumentType.getInteger(ctx, "index");
                            return handleRollbackCommand(ctx.getSource(), idx);
                        })
                    )
                )
                .then(Commands.literal("memdump")
                    .executes(ctx -> {
                        ctx.getSource().sendSuccess(() -> Component.literal("§e[VT] 正在執行 JVM 堆積與堆外記憶體深度掃描..."), false);

                        Path out = FMLPaths.GAMEDIR.get().resolve("logs/vt_memory_dump.log").toAbsolutePath().normalize();
                        new ModMemoryProfiler().dumpAll(out, 2L * 1024 * 1024); // 門檻: 2MB

                        Component fileLink = Component.literal("[" + out.getFileName() + "]")
                                .withStyle(style -> style
                                        .withColor(ChatFormatting.AQUA)
                                        .withUnderlined(true)
                                        .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_FILE, out.toString()))
                                        .withHoverEvent(new HoverEvent(
                                                HoverEvent.Action.SHOW_TEXT,
                                                Component.literal("點擊直接開啟記憶體報告:\n" + out)
                                        ))
                                );

                        Component msg = Component.literal("§a[VT] 掃描完成！點擊開啟報告：").append(fileLink);
                        ctx.getSource().sendSuccess(() -> msg, false);
                        return 1;
                    })
                )
        );
    }

    private static int handleRollbackCommand(CommandSourceStack source, int index) {
        if (!source.isPlayer()) {
            source.sendFailure(Component.translatable("vt.command.no_permission"));
            return 0;
        }

        ServerPlayer player = source.getPlayer();
        if (player == null) {
            return 0;
        }

        return openRollbackMenu(player, index);
    }

    private static int openRollbackMenu(ServerPlayer player, int index) {
        SharedTrashInventory inventory = CleanupManager.getOrCreateSharedInventory(player.getServer(), index);
        if (inventory == null) {
            player.sendSystemMessage(Component.translatable("vt.command.rollback.not_found", index));
            return 0;
        }

        player.openMenu(
            new SimpleMenuProvider(
                (id, pInv, p) -> new TrashRollbackMenu(id, pInv, index),
                Component.translatable("vt.gui.rollback.title", index)
            ),
            buffer -> buffer.writeInt(index)
        );

        // 開啟後將當前快照內的物品資料發送給該玩家客戶端
        CleanupManager.broadcastInventoryUpdate(player.getServer(), index);
        return 1;
    }
}