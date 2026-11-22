package com.vt.vt.test;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.vt.vt.server.PacketThrottleManager;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.util.RandomSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;

import java.util.Collection;
import java.util.Collections;

public class TestBombardCommand {

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
            Commands.literal("vt")
                .requires(source -> source.hasPermission(2))
                // 切換開關：/vt toggle
                .then(Commands.literal("toggle")
                    .executes(context -> {
                        PacketThrottleManager.ENABLED = !PacketThrottleManager.ENABLED;
                        boolean state = PacketThrottleManager.ENABLED;
                        context.getSource().sendSuccess(() -> Component.literal(
                                "§e[VT] 傷害節流優化功能當前狀態: " + (state ? "§a[開啟]" : "§c[關閉]") + "§r"
                        ), true);
                        return state ? 1 : 0;
                    })
                )
                // 測試轟炸
                .then(Commands.literal("test_bombard")
                    // /vt test_bombard (預設 50 次，0.1 傷害，0.2 隨機推力)
                    .executes(context -> executeBombard(
                            context.getSource(),
                            Collections.singleton(context.getSource().getEntityOrException()),
                            50,
                            0.1F,
                            0.2F
                    ))
                    // /vt test_bombard <count>
                    .then(Commands.argument("count", IntegerArgumentType.integer(1, 1000))
                        .executes(context -> executeBombard(
                                context.getSource(),
                                Collections.singleton(context.getSource().getEntityOrException()),
                                IntegerArgumentType.getInteger(context, "count"),
                                0.1F,
                                0.2F
                        ))
                        // /vt test_bombard <count> <targets>
                        .then(Commands.argument("targets", EntityArgument.entities())
                            .executes(context -> executeBombard(
                                    context.getSource(),
                                    EntityArgument.getEntities(context, "targets"),
                                    IntegerArgumentType.getInteger(context, "count"),
                                    0.1F,
                                    0.2F
                            ))
                            // /vt test_bombard <count> <targets> <damagePerHit>
                            .then(Commands.argument("damagePerHit", FloatArgumentType.floatArg(0.01F, 100.0F))
                                .executes(context -> executeBombard(
                                        context.getSource(),
                                        EntityArgument.getEntities(context, "targets"),
                                        IntegerArgumentType.getInteger(context, "count"),
                                        FloatArgumentType.getFloat(context, "damagePerHit"),
                                        0.2F
                                ))
                                // /vt test_bombard <count> <targets> <damagePerHit> <knockbackStrength>
                                .then(Commands.argument("knockbackStrength", FloatArgumentType.floatArg(0.0F, 10.0F))
                                    .executes(context -> executeBombard(
                                            context.getSource(),
                                            EntityArgument.getEntities(context, "targets"),
                                            IntegerArgumentType.getInteger(context, "count"),
                                            FloatArgumentType.getFloat(context, "damagePerHit"),
                                            FloatArgumentType.getFloat(context, "knockbackStrength")
                                    ))
                                )
                            )
                        )
                    )
                )
        );
    }

    private static int executeBombard(CommandSourceStack source, Collection<? extends Entity> targets, int count, float damagePerHit, float knockbackStrength) {
        DamageSource genericDamage = source.getLevel().damageSources().generic();
        RandomSource random = source.getLevel().getRandom();
        int affected = 0;

        for (Entity target : targets) {
            if (target instanceof LivingEntity living) {
                int originalInvulnerableTime = living.invulnerableTime;

                for (int i = 0; i < count; i++) {
                    living.invulnerableTime = 0;
                    living.hurt(genericDamage, damagePerHit);

                    // 每次受擊追加隨機方向的衝擊推力
                    if (knockbackStrength > 0.0F) {
                        double rx = (random.nextDouble() - 0.5) * 2.0 * knockbackStrength;
                        double ry = (random.nextDouble() * 0.5) * knockbackStrength; // 微幅向上擊飛
                        double rz = (random.nextDouble() - 0.5) * 2.0 * knockbackStrength;

                        // 累加伺服端實體動量，並設置衝擊標記以觸發 SetEntityMotionPacket 發送流程
                        Vec3 currentMovement = living.getDeltaMovement();
                        living.setDeltaMovement(currentMovement.add(rx, ry, rz));
                        living.hasImpulse = true;
                    }
                }

                living.invulnerableTime = originalInvulnerableTime;
                affected++;
            }
        }

        final int finalAffectedCount = affected;
        source.sendSuccess(() -> Component.literal(
                String.format("§a[VT] 已對 %d 個實體施加轟炸：連續 %d 次 (每次 %.2f 傷害，推力強度 %.2f，總傷害 %.2f)§r",
                        finalAffectedCount, count, damagePerHit, knockbackStrength, count * damagePerHit)
        ), true);

        return finalAffectedCount;
    }
}