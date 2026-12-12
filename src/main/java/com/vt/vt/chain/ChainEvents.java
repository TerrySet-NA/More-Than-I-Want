package com.vt.vt.chain;

import com.vt.vt.VTMod;
import com.vt.vt.config.ConfigCommon;
import com.vt.vt.network.NetworkHandler;
import com.vt.vt.network.PacketChainFeedback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.stats.Stats;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@EventBusSubscriber(modid = VTMod.MODID)
public class ChainEvents {

    private static final ThreadLocal<Boolean> IS_SIMULATING = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<BlockPos> CURRENT_TARGET_POS = ThreadLocal.withInitial(() -> null);
    private static final ThreadLocal<List<ItemStack>> COLLECTED_ITEMS = ThreadLocal.withInitial(ArrayList::new);
    private static final ThreadLocal<Integer> COLLECTED_XP = ThreadLocal.withInitial(() -> 0);

    private static final Map<UUID, Long> LAST_CHAIN_RIGHT_CLICK_TICK = new ConcurrentHashMap<>();

    @SubscribeEvent
    public static void onBreakSpeed(PlayerEvent.BreakSpeed event) {
        if (event.getEntity() == null) return;
        Player player = event.getEntity();
        Level level = player.level();
        
        BlockPos startPos = event.getPosition().orElse(null);
        if (startPos == null) return;

        BlockState startState = event.getState();
        Set<BlockPos> targetBlocks = Collections.emptySet();
        
        if (level.isClientSide()) {
            if (com.vt.vt.client.chain.ClientChainInputHandler.isActive) {
                ChainMode mode = com.vt.vt.client.chain.ClientChainInputHandler.currentMode;
                Set<BlockPos> cached = com.vt.vt.client.chain.ClientVisuals.cachedBlocks;
                if (mode.isMine()) {
                    targetBlocks = cached;
                } else if (mode.isPlace() && startState.canBeReplaced()) {
                    targetBlocks = filterReplaceableNonAir(level, cached, startPos);
                }
            }
        } else {
            NetworkHandler.PlayerChainState state = NetworkHandler.SERVER_STATES.get(player.getUUID());
            if (state != null && state.isActive() && state.cachedTarget() != null && state.cachedTarget().equals(startPos) && state.cachedShape() != null) {
                if (state.mode().isMine()) {
                    targetBlocks = state.cachedShape();
                } else if (state.mode().isPlace() && startState.canBeReplaced()) {
                    targetBlocks = filterReplaceableNonAir(level, state.cachedShape(), startPos);
                }
            }
        }

        if (!targetBlocks.isEmpty()) {
            float maxHardness = 0.0f;
            for (BlockPos p : targetBlocks) {
                if (level.isLoaded(p)) {
                    float h = level.getBlockState(p).getDestroySpeed(level, p);
                    if (h > maxHardness) maxHardness = h;
                }
            }

            if (maxHardness > 0) {
                float baseMult = ConfigCommon.BASE_TIME_MULTIPLIER.get().floatValue();
                float perBlockMult = ConfigCommon.PER_BLOCK_TIME_MULTIPLIER.get().floatValue();
                
                int extraBlocks = Math.max(0, targetBlocks.size() - 1);
                float targetHardness = (maxHardness * baseMult) + (maxHardness * perBlockMult * extraBlocks);
                targetHardness = Math.max(0.001F, targetHardness);
                
                float currentHardness = startState.getDestroySpeed(level, startPos);
                event.setNewSpeed(event.getNewSpeed() * (currentHardness / targetHardness));
            }
        }
    }

    @SubscribeEvent
    public static void onEntityJoinLevel(EntityJoinLevelEvent event) {
        if (!IS_SIMULATING.get()) return;
        BlockPos currentPos = CURRENT_TARGET_POS.get();
        if (currentPos == null) return;
        if (event.getEntity().position().distanceToSqr(Vec3.atCenterOf(currentPos)) > 1024.0) return;

        if (event.getEntity() instanceof ItemEntity itemEntity) {
            event.setCanceled(true);
            addAndMergeCollectedItem(itemEntity.getItem().copy());
        } else if (event.getEntity().getType() == EntityType.EXPERIENCE_ORB && event.getEntity() instanceof ExperienceOrb xpOrb) {
            event.setCanceled(true);
            COLLECTED_XP.set(COLLECTED_XP.get() + xpOrb.getValue());
        }
    }

    private static void addAndMergeCollectedItem(ItemStack incoming) {
        if (incoming.isEmpty()) return;
        List<ItemStack> collected = COLLECTED_ITEMS.get();

        for (ItemStack existing : collected) {
            if (existing.getCount() < existing.getMaxStackSize()
                    && ItemStack.isSameItemSameComponents(existing, incoming)) {
                int space = existing.getMaxStackSize() - existing.getCount();
                int toTransfer = Math.min(space, incoming.getCount());
                existing.grow(toTransfer);
                incoming.shrink(toTransfer);
                if (incoming.isEmpty()) {
                    return;
                }
            }
        }

        while (!incoming.isEmpty()) {
            int splitCount = Math.min(incoming.getCount(), incoming.getMaxStackSize());
            collected.add(incoming.split(splitCount));
        }
    }

    @SubscribeEvent
    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        if (event.getLevel().isClientSide() || IS_SIMULATING.get()) return;
        if (!(event.getPlayer() instanceof ServerPlayer player)) return;

        NetworkHandler.PlayerChainState state = NetworkHandler.SERVER_STATES.get(player.getUUID());
        if (state == null || !state.isActive()) return;

        BlockPos startPos = event.getPos().immutable();
        Level level = (Level) event.getLevel();
        BlockState startState = level.getBlockState(startPos);
        if (startState.isAir()) return;

        if (state.cachedTarget() == null || !state.cachedTarget().equals(startPos)) {
            return;
        }

        if (state.mode().isPlace()) {
            if (!startState.canBeReplaced()) {
                return;
            }

            Set<BlockPos> rawShape;
            if (state.cachedShape() != null && !state.cachedShape().isEmpty()) {
                rawShape = state.cachedShape();
            } else {
                int serverMax = ConfigCommon.MAX_CHAIN_BLOCKS.get();
                int maxCount = ChainSelector.getEffectiveMaxCount(player, state.mode(), state.clientMaxCount(), serverMax, state.preventToolBreak());
                rawShape = ChainSelector.selectBlocks(level, player, startPos, null, state.mode(), maxCount, state.dx(), state.dy(), state.dz());
            }

            Set<BlockPos> replaceableBlocks = filterReplaceableNonAir(level, rawShape, startPos);
            if (replaceableBlocks.isEmpty()) return;

            event.setCanceled(true);
            executeChainMine(level, player, startPos, replaceableBlocks, state.mode(), state.preventToolBreak());
            return;
        }

        event.setCanceled(true);
        Set<BlockPos> connectedBlocks;

        if (state.cachedShape() != null && !state.cachedShape().isEmpty()) {
            connectedBlocks = state.cachedShape();
        } else {
            int serverMax = ConfigCommon.MAX_CHAIN_BLOCKS.get();
            int maxCount = ChainSelector.getEffectiveMaxCount(player, state.mode(), state.clientMaxCount(), serverMax, state.preventToolBreak());
            connectedBlocks = ChainSelector.selectBlocks(level, player, startPos, null, state.mode(), maxCount, state.dx(), state.dy(), state.dz());
        }

        executeChainMine(level, player, startPos, connectedBlocks, state.mode(), state.preventToolBreak());
    }

    private static Set<BlockPos> filterReplaceableNonAir(Level level, Set<BlockPos> shape, BlockPos startPos) {
        Set<BlockPos> filtered = new LinkedHashSet<>();
        if (level.isLoaded(startPos)) {
            BlockState startState = level.getBlockState(startPos);
            if (!startState.isAir() && startState.canBeReplaced()) {
                filtered.add(startPos);
            }
        }
        if (shape != null) {
            for (BlockPos pos : shape) {
                if (level.isLoaded(pos)) {
                    BlockState s = level.getBlockState(pos);
                    if (!s.isAir() && s.canBeReplaced()) {
                        filtered.add(pos);
                    }
                }
            }
        }
        return filtered;
    }

    @SubscribeEvent
    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (event.getLevel().isClientSide() || IS_SIMULATING.get()) return;
        if (!(event.getEntity() instanceof ServerPlayer player)) return;

        NetworkHandler.PlayerChainState state = NetworkHandler.SERVER_STATES.get(player.getUUID());
        if (state == null || !state.isActive()) return;

        Level level = event.getLevel();
        long currentTick = level.getGameTime();
        Long lastTick = LAST_CHAIN_RIGHT_CLICK_TICK.get(player.getUUID());
        if (lastTick != null && lastTick == currentTick) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.SUCCESS);
            return;
        }

        BlockHitResult hitResult = event.getHitVec();
        BlockPos startPos = hitResult.getBlockPos();
        Direction clickedFace = hitResult.getDirection();
        InteractionHand hand = event.getHand();
        BlockState blockState = level.getBlockState(startPos);

        if (blockState.getMenuProvider(level, startPos) != null || blockState.hasBlockEntity()) return;

        Vec3 hitLoc = hitResult.getLocation();
        Vec3 relativeOffset = new Vec3(
            Mth.clamp(hitLoc.x - startPos.getX(), 0.0, 1.0),
            Mth.clamp(hitLoc.y - startPos.getY(), 0.0, 1.0),
            Mth.clamp(hitLoc.z - startPos.getZ(), 0.0, 1.0)
        );

        Set<BlockPos> connectedBlocks;
        if (state.cachedTarget() != null && state.cachedTarget().equals(startPos) && state.cachedShape() != null) {
            connectedBlocks = state.cachedShape();
        } else {
            int serverMax = ConfigCommon.MAX_CHAIN_BLOCKS.get();
            int maxCount = ChainSelector.getEffectiveMaxCount(player, state.mode(), state.clientMaxCount(), serverMax, state.preventToolBreak());
            connectedBlocks = ChainSelector.selectBlocks(level, player, startPos, clickedFace, state.mode(), maxCount, state.dx(), state.dy(), state.dz(), relativeOffset);
        }

        boolean handled = executeChainRightClick(level, player, startPos, hitResult, hand, connectedBlocks, state.mode(), state.preventToolBreak(), relativeOffset);

        if (handled) {
            LAST_CHAIN_RIGHT_CLICK_TICK.put(player.getUUID(), currentTick);
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.SUCCESS);
        }
    }

    private static boolean executeChainRightClick(Level level, ServerPlayer player, BlockPos startPos, BlockHitResult originalHit, InteractionHand hand, Set<BlockPos> connectedBlocks, ChainMode mode, boolean preventToolBreak, Vec3 relativeOffset) {
        if (connectedBlocks.isEmpty()) return false;

        ItemStack initialStack = player.getItemInHand(hand);
        boolean startedWithItem = !initialStack.isEmpty();
        if (startedWithItem && mode.isMine() && isToolBroken(initialStack, preventToolBreak)) return false;

        Direction face = originalHit.getDirection();
        boolean isInside = originalHit.isInside();

        boolean isBlockItem = startedWithItem && (initialStack.getItem() instanceof BlockItem);
        Block targetBlock = isBlockItem ? ((BlockItem) initialStack.getItem()).getBlock() : null;

        Map<BlockPos, BlockState> preSnapshot = new HashMap<>();
        if (isBlockItem) {
            if (level.isLoaded(startPos)) preSnapshot.put(startPos, level.getBlockState(startPos));
            for (Direction dir : Direction.values()) {
                BlockPos adj = startPos.relative(dir);
                if (level.isLoaded(adj)) preSnapshot.put(adj, level.getBlockState(adj));
            }
        }

        COLLECTED_ITEMS.get().clear();
        COLLECTED_XP.set(0);
        BlockPos dropAnchorPos = startPos.immutable();

        IS_SIMULATING.set(true);
        CURRENT_TARGET_POS.set(startPos);
        InteractionResult firstResult;
        try {
            firstResult = player.gameMode.useItemOn(player, level, initialStack, hand, originalHit);
        } finally {
            CURRENT_TARGET_POS.set(null);
            IS_SIMULATING.set(false);
        }

        if (!firstResult.consumesAction()) {
            if (level instanceof ServerLevel serverLevel) {
                flushCollectedDrops(serverLevel, dropAnchorPos);
            }
            return false;
        }

        BlockPos actualPlacedPos = null;
        BlockState templateState = null;

        if (isBlockItem && targetBlock != null) {
            for (Map.Entry<BlockPos, BlockState> entry : preSnapshot.entrySet()) {
                BlockPos checkPos = entry.getKey();
                BlockState preState = entry.getValue();
                if (!level.isLoaded(checkPos)) continue;
                BlockState postState = level.getBlockState(checkPos);

                if (postState.is(targetBlock) && !postState.equals(preState)) {
                    actualPlacedPos = checkPos;
                    templateState = postState;
                    break;
                }
            }
        }

        boolean isBlockPlaceConfirmed = (actualPlacedPos != null && templateState != null && targetBlock != null);
        // 以原版理論起點（startPos 若可替換則為 startPos，否則為 startPos.relative(face)）作為基準
        // 只要實際落點本身就在線框內，偏移量為 ZERO（絕不破壞線框座標）；僅當第三方模組改寫點擊面把落點移出線框外時才套用 ±1 格面修正
        BlockPos vanillaFirstPos = (preSnapshot.containsKey(startPos) && preSnapshot.get(startPos).canBeReplaced())
                ? startPos
                : startPos.relative(face);
        BlockPos alignmentShift = (isBlockPlaceConfirmed && !connectedBlocks.contains(actualPlacedPos))
                ? actualPlacedPos.subtract(vanillaFirstPos)
                : BlockPos.ZERO;

        IS_SIMULATING.set(true);
        try {
            boolean isFirst = true;
            for (BlockPos rawTargetPos : connectedBlocks) {
                if (!isBlockPlaceConfirmed && isFirst) {
                    isFirst = false;
                    continue;
                }
                isFirst = false;

                ItemStack currentStack = player.getItemInHand(hand);
                if (startedWithItem && currentStack.isEmpty()) break;
                if (startedWithItem && mode.isMine() && isToolBroken(currentStack, preventToolBreak)) break;

                BlockPos targetPos = isBlockPlaceConfirmed ? rawTargetPos.offset(alignmentShift) : rawTargetPos;
                if (isBlockPlaceConfirmed && targetPos.equals(actualPlacedPos)) {
                    continue;
                }

                CURRENT_TARGET_POS.set(targetPos);

                if (isBlockPlaceConfirmed) {
                    if (!placeWithTemplateState(level, player, hand, currentStack, targetPos, face, relativeOffset, templateState)) {
                        continue;
                    }
                } else {
                    Vec3 simLocation = Vec3.atLowerCornerOf(targetPos).add(relativeOffset);
                    BlockHitResult simulatedHit = new BlockHitResult(simLocation, face, targetPos, isInside);
                    InteractionResult result = player.gameMode.useItemOn(player, level, currentStack, hand, simulatedHit);
                    if (!result.consumesAction()) {
                        continue;
                    }
                }
            }
        } finally {
            CURRENT_TARGET_POS.set(null);
            if (level instanceof ServerLevel serverLevel) {
                flushCollectedDrops(serverLevel, dropAnchorPos);
            }
            IS_SIMULATING.set(false);
        }

        return true;
    }

    private static boolean placeWithTemplateState(Level level, ServerPlayer player, InteractionHand hand, ItemStack stack, BlockPos targetPos, Direction face, Vec3 relativeOffset, BlockState templateState) {
        if (!level.isLoaded(targetPos)) return false;

        Vec3 simLocation = Vec3.atLowerCornerOf(targetPos).add(relativeOffset);
        BlockHitResult simulatedHit = new BlockHitResult(simLocation, face, targetPos, false);
        BlockPlaceContext placeContext = new BlockPlaceContext(player, hand, stack, simulatedHit);

        BlockState existingState = level.getBlockState(targetPos);
        if (!existingState.canBeReplaced(placeContext)) {
            return false;
        }

        if (existingState.is(templateState.getBlock())) {
            InteractionResult mergeResult = player.gameMode.useItemOn(player, level, stack, hand, simulatedHit);
            return mergeResult.consumesAction();
        }

        BlockState stateToPlace = templateState;

        if (stateToPlace.getBlock() instanceof SlabBlock && stateToPlace.hasProperty(BlockStateProperties.SLAB_TYPE)) {
            if (stateToPlace.getValue(BlockStateProperties.SLAB_TYPE) == SlabType.DOUBLE) {
                BlockState singleSlab = stateToPlace.getBlock().getStateForPlacement(placeContext);
                if (singleSlab != null) {
                    stateToPlace = singleSlab;
                }
            } else if (face == Direction.UP && Math.abs(relativeOffset.y - 0.5) < 1e-4) {
                stateToPlace = stateToPlace.setValue(BlockStateProperties.SLAB_TYPE, SlabType.TOP);
            }
        }

        if (stateToPlace.hasProperty(BlockStateProperties.WATERLOGGED)) {
            boolean isWater = level.getFluidState(targetPos).getType() == Fluids.WATER;
            stateToPlace = stateToPlace.setValue(BlockStateProperties.WATERLOGGED, isWater);
        }

        if (!stateToPlace.canSurvive(level, targetPos)) {
            return false;
        }

        CollisionContext collisionContext = CollisionContext.of(player);
        if (!level.isUnobstructed(stateToPlace, targetPos, collisionContext)) {
            return false;
        }

        BlockSnapshot snapshot = BlockSnapshot.create(level.dimension(), level, targetPos);
        if (!level.setBlock(targetPos, stateToPlace, 11)) {
            return false;
        }

        if (NeoForge.EVENT_BUS.post(new BlockEvent.EntityPlaceEvent(snapshot, level.getBlockState(targetPos.below()), player)).isCanceled()) {
            snapshot.restore(Block.UPDATE_ALL);
            return false;
        }

        BlockState placedState = level.getBlockState(targetPos);
        placedState.getBlock().setPlacedBy(level, targetPos, placedState, player, stack);

        if (!player.getAbilities().instabuild) {
            stack.shrink(1);
        }
        player.awardStat(Stats.ITEM_USED.get(stack.getItem()));

        SoundType soundType = placedState.getSoundType(level, targetPos, player);
        level.playSound(
                null,
                targetPos,
                soundType.getPlaceSound(),
                SoundSource.BLOCKS,
                (soundType.getVolume() + 1.0F) / 2.0F,
                soundType.getPitch() * 0.8F
        );

        return true;
    }

    private static void executeChainMine(Level level, ServerPlayer player, BlockPos startPos, Set<BlockPos> connectedBlocks, ChainMode mode, boolean preventToolBreak) {
        IS_SIMULATING.set(true);
        COLLECTED_ITEMS.get().clear();
        COLLECTED_XP.set(0);

        List<BlockPos> brokenBlocks = new ArrayList<>();
        int stateId = 0;
        BlockPos dropAnchorPos = startPos.immutable();

        try {
            for (BlockPos targetPos : connectedBlocks) {
                ItemStack currentStack = player.getMainHandItem();
                if (isToolBroken(currentStack, preventToolBreak)) break;

                CURRENT_TARGET_POS.set(targetPos);

                BlockState targetState = level.getBlockState(targetPos);
                if (targetState.isAir()) continue;
                if (stateId == 0) stateId = Block.getId(targetState);
                if (!targetPos.equals(dropAnchorPos)) brokenBlocks.add(targetPos);

                player.gameMode.destroyBlock(targetPos);
            }
        } finally {
            CURRENT_TARGET_POS.set(null);

            if (connectedBlocks.size() > 1 && !player.isCreative()) {
                int extraBlocks = connectedBlocks.size() - 1;
                float exhaustMult = ConfigCommon.EXHAUSTION_MULTIPLIER.get().floatValue();
                player.causeFoodExhaustion(0.005F * extraBlocks * Math.max(0.0F, exhaustMult));
            }

            if (!brokenBlocks.isEmpty() && level instanceof ServerLevel sl) {
                PacketChainFeedback packet = new PacketChainFeedback(dropAnchorPos, brokenBlocks, stateId);
                PacketDistributor.sendToPlayersTrackingChunk(sl, new ChunkPos(dropAnchorPos), packet);
            }

            if (level instanceof ServerLevel serverLevel) {
                flushCollectedDrops(serverLevel, dropAnchorPos);
            }
            IS_SIMULATING.set(false);
        }
    }

    private static boolean isToolBroken(ItemStack stack, boolean preventToolBreak) {
        if (!stack.isDamageableItem()) return false;
        int limit = preventToolBreak ? 1 : 0;
        return stack.getDamageValue() >= stack.getMaxDamage() - limit;
    }

    private static void flushCollectedDrops(ServerLevel level, BlockPos spawnPos) {
        List<ItemStack> mergedItems = COLLECTED_ITEMS.get();
        int totalXp = COLLECTED_XP.get();
        Vec3 dropPos = new Vec3(spawnPos.getX() + 0.5, spawnPos.getY() + 0.5, spawnPos.getZ() + 0.5);

        if (!mergedItems.isEmpty()) {
            for (ItemStack stack : mergedItems) {
                if (stack.isEmpty()) continue;
                ItemEntity itemEntity = new ItemEntity(level, dropPos.x, dropPos.y, dropPos.z, stack);
                itemEntity.setDeltaMovement(Vec3.ZERO);
                itemEntity.setDefaultPickUpDelay();
                level.addFreshEntity(itemEntity);
            }
            mergedItems.clear();
        }
        if (totalXp > 0) {
            ExperienceOrb.award(level, dropPos, totalXp);
            COLLECTED_XP.set(0);
        }
    }
}