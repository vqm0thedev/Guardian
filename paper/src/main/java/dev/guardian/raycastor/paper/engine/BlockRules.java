package dev.guardian.raycastor.paper.engine;

import dev.guardian.raycastor.paper.GuardianConfig;
import dev.guardian.raycastor.paper.GuardianPlugin;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Per-BlockState lookup tables (see the Fabric version for the rules). Indexed by Block.BLOCK_STATE_REGISTRY id. */
public final class BlockRules {
    private static boolean[] passable = new boolean[0];
    private static boolean[] espOccluder = new boolean[0];
    private static boolean[] hideable = new boolean[0];
    private static boolean[] growth = new boolean[0];
    /** Trees & plants that sit on the ground: not terrain (the surface line looks through them). */
    private static boolean[] notTerrain = new boolean[0];

    public static final BlockState AIR = Blocks.AIR.defaultBlockState();
    public static final BlockState STONE = Blocks.STONE.defaultBlockState();
    public static final BlockState DEEPSLATE = Blocks.DEEPSLATE.defaultBlockState();
    public static final BlockState NETHERRACK = Blocks.NETHERRACK.defaultBlockState();
    public static final BlockState END_STONE = Blocks.END_STONE.defaultBlockState();

    private BlockRules() {}

    private record Matcher(Set<Block> blocks, List<TagKey<Block>> tags) {
        boolean matches(BlockState s) {
            if (blocks.contains(s.getBlock())) return true;
            for (TagKey<Block> t : tags) if (s.is(t)) return true;
            return false;
        }
    }

    private static Matcher parse(List<String> ids, String what) {
        Set<Block> blocks = new HashSet<>();
        List<TagKey<Block>> tags = new ArrayList<>();
        for (String raw : ids) {
            try {
                if (raw.startsWith("#")) {
                    tags.add(TagKey.create(Registries.BLOCK, Identifier.parse(raw.substring(1))));
                } else {
                    Identifier id = Identifier.parse(raw);
                    if (BuiltInRegistries.BLOCK.containsKey(id)) blocks.add(BuiltInRegistries.BLOCK.getValue(id));
                    else GuardianPlugin.LOGGER.warn("Unknown block in {}: {}", what, raw);
                }
            } catch (RuntimeException e) {
                GuardianPlugin.LOGGER.warn("Bad {} entry: {}", what, raw);
            }
        }
        return new Matcher(blocks, tags);
    }

    public static void rebuild() {
        GuardianConfig cfg = GuardianConfig.get();
        Matcher ores = parse(cfg.hiddenBlocks, "hiddenBlocks");
        Matcher amethyst = parse(cfg.amethystBlocks, "amethystBlocks");
        Matcher grow = parse(cfg.growthBlocks, "growthBlocks");
        Matcher seeThrough = parse(cfg.seeThroughBlocks, "seeThroughBlocks");
        Matcher solid = parse(cfg.solidBlocks, "solidBlocks");

        int size = Block.BLOCK_STATE_REGISTRY.size();
        boolean[] pass = new boolean[size];
        boolean[] occ = new boolean[size];
        boolean[] hide = new boolean[size];
        boolean[] gr = new boolean[size];
        boolean[] nt = new boolean[size];
        for (int i = 0; i < size; i++) {
            BlockState s = Block.BLOCK_STATE_REGISTRY.byId(i);
            if (s == null) continue;
            boolean see = seeThrough.matches(s);
            boolean wall = solid.matches(s);
            pass[i] = !wall && (see || (!(cfg.lavaBlocksFlood && s.getFluidState().is(FluidTags.LAVA)) && !s.isSolidRender()));
            occ[i] = wall || (!see && s.isSolidRender() && !s.is(BlockTags.LOGS));
            boolean h = false;
            if (cfg.hideOres) h = ores.matches(s) || (cfg.hideAllBlockEntities && s.hasBlockEntity());
            if (!h && cfg.hideAmethyst) h = amethyst.matches(s);
            hide[i] = h;
            gr[i] = grow.matches(s);
            nt[i] = s.is(BlockTags.LEAVES) || s.is(BlockTags.LOGS) || s.is(BlockTags.BAMBOO_BLOCKS)
                    || s.is(Blocks.BROWN_MUSHROOM_BLOCK) || s.is(Blocks.RED_MUSHROOM_BLOCK) || s.is(Blocks.MUSHROOM_STEM)
                    || s.is(Blocks.BAMBOO) || s.is(Blocks.VINE) || s.is(Blocks.COCOA) || s.is(Blocks.BEE_NEST)
                    || s.is(Blocks.MANGROVE_ROOTS) || s.is(Blocks.MUDDY_MANGROVE_ROOTS) || s.is(Blocks.MOSS_CARPET)
                    || s.is(Blocks.PALE_MOSS_CARPET) || s.is(Blocks.PALE_HANGING_MOSS) || s.is(Blocks.SNOW)
                    || s.is(Blocks.CACTUS) || s.is(Blocks.SUGAR_CANE) || s.is(Blocks.MELON) || s.is(Blocks.PUMPKIN);
        }
        passable = pass;
        espOccluder = occ;
        hideable = hide;
        growth = gr;
        notTerrain = nt;
    }

    private static int id(BlockState s) {
        return Block.BLOCK_STATE_REGISTRY.getId(s);
    }

    public static boolean isPassable(BlockState s) {
        int i = id(s);
        return i >= 0 && i < passable.length ? passable[i] : !s.isSolidRender();
    }

    public static boolean isEspOccluder(BlockState s) {
        int i = id(s);
        return i >= 0 && i < espOccluder.length && espOccluder[i];
    }

    public static boolean isHideable(BlockState s) {
        int i = id(s);
        return i >= 0 && i < hideable.length && hideable[i];
    }

    /** Tree / plant block: not part of the ground. */
    public static boolean isNotTerrain(BlockState s) {
        int i = id(s);
        return i >= 0 && i < notTerrain.length && notTerrain[i];
    }

    public static boolean isGrowth(BlockState s) {
        int i = id(s);
        return i >= 0 && i < growth.length && growth[i];
    }

    /** Fake rock for one block: natural-looking blobs when naturalFill is on, plain rock otherwise. */
    public static BlockState solidFiller(WorldMode mode, int x, int y, int z) {
        if (GuardianConfig.get().naturalFill) return NaturalFill.at(mode, x, y, z);
        return solidFiller(mode, y);
    }

    public static BlockState solidFiller(WorldMode mode, int y) {
        return switch (mode) {
            case FULL_HIDE -> NETHERRACK;
            case END -> END_STONE;
            case GENERIC -> STONE;
            default -> y < 8 ? DEEPSLATE : STONE;
        };
    }
}
