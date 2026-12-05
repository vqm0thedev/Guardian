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
    /** Terrain the world generates by itself: a room made mostly of these is a cave, not a player build. */
    private static boolean[] natural = new boolean[0];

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
        boolean[] nat = new boolean[size];
        for (int i = 0; i < size; i++) {
            BlockState s = Block.BLOCK_STATE_REGISTRY.byId(i);
            if (s == null) continue;
            boolean see = seeThrough.matches(s);
            boolean wall = solid.matches(s);
            pass[i] = !wall && (see || (!(cfg.lavaBlocksFlood && s.getFluidState().is(FluidTags.LAVA)) && !s.isSolidRender()));
            occ[i] = wall || (!see && s.isSolidRender());
            boolean h = false;
            if (cfg.hideOres) h = (cfg.hideAllOres && isOre(s)) || ores.matches(s) || (cfg.hideAllBlockEntities && s.hasBlockEntity());
            if (!h && cfg.hideAmethyst) h = amethyst.matches(s);
            hide[i] = h;
            gr[i] = grow.matches(s);
            nat[i] = isNatural(s);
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
        natural = nat;
    }

    /**
     * Terrain the world generates by itself (stone, dirt, sand, ores, wood, plants, fluids...). Anything else is a
     * player-placed build material (planks, bricks, glass, concrete, chests...), which is how a base is recognised.
     */
    private static boolean isNatural(BlockState s) {
        if (s.isAir()) return true;
        Block b = s.getBlock();
        if (b == Blocks.STONE || b == Blocks.DEEPSLATE || b == Blocks.GRANITE || b == Blocks.DIORITE
                || b == Blocks.ANDESITE || b == Blocks.TUFF || b == Blocks.CALCITE || b == Blocks.DRIPSTONE_BLOCK
                || b == Blocks.BASALT || b == Blocks.SMOOTH_BASALT || b == Blocks.BLACKSTONE || b == Blocks.GRAVEL
                || b == Blocks.DIRT || b == Blocks.COARSE_DIRT || b == Blocks.ROOTED_DIRT || b == Blocks.GRASS_BLOCK
                || b == Blocks.PODZOL || b == Blocks.MYCELIUM || b == Blocks.MUD || b == Blocks.CLAY || b == Blocks.SAND
                || b == Blocks.RED_SAND || b == Blocks.SANDSTONE || b == Blocks.RED_SANDSTONE || b == Blocks.TERRACOTTA
                || b == Blocks.NETHERRACK || b == Blocks.SOUL_SAND || b == Blocks.SOUL_SOIL || b == Blocks.MAGMA_BLOCK
                || b == Blocks.END_STONE || b == Blocks.OBSIDIAN || b == Blocks.BEDROCK || b == Blocks.SNOW_BLOCK
                || b == Blocks.ICE || b == Blocks.PACKED_ICE || b == Blocks.BLUE_ICE || b == Blocks.PRISMARINE
                || b == Blocks.DARK_PRISMARINE || b == Blocks.SCULK || b == Blocks.MOSS_BLOCK
                || b == Blocks.MUDDY_MANGROVE_ROOTS || b == Blocks.MANGROVE_ROOTS) return true;
        if (s.is(BlockTags.LEAVES) || s.is(BlockTags.LOGS)
                || s.is(BlockTags.SAND) || s.is(BlockTags.DIRT) || s.is(BlockTags.BASE_STONE_OVERWORLD)
                || s.is(BlockTags.BASE_STONE_NETHER) || s.is(BlockTags.CROPS) || s.is(BlockTags.FLOWERS)
                || s.is(BlockTags.SAPLINGS)) return true;
        String key = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
        if (key.endsWith("_ore")) return true;
        return !s.getFluidState().isEmpty();
    }

    /** Every ore in the game (vanilla + datapack ores registered under an _ore id), plus raw ore blocks. */
    public static boolean isOre(BlockState s) {
        if (s == null || s.isAir()) return false;
        String key = BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
        return key.endsWith("_ore") || key.startsWith("raw_") || key.equals("ancient_debris");
    }

    /** A cell that looks like a player build rather than terrain (planks, bricks, glass, chests...). */
    public static boolean isBuilt(BlockState s) {
        if (s == null || s.isAir()) return false;
        // structure / build materials that vanilla generates but only ever inside a created structure
        if (isStructureBlock(s)) return true;
        int i = id(s);
        return i >= 0 && i < natural.length && !natural[i];
    }

    /** Blocks that only appear in built structures (trial chamber, stronghold, ancient city, mineshaft, village...). */
    private static boolean isStructureBlock(BlockState s) {
        Block b = s.getBlock();
        return b == Blocks.CHISELED_TUFF || b == Blocks.POLISHED_TUFF || b == Blocks.TUFF_BRICKS
                || b == Blocks.CHISELED_TUFF_BRICKS || b == Blocks.POLISHED_TUFF_SLAB || b == Blocks.TUFF_BRICK_SLAB
                || b == Blocks.CHISELED_TUFF_BRICKS || b == Blocks.WAXED_COPPER_BULB || b == Blocks.COPPER_BULB
                || b == Blocks.CHISELED_COPPER || b == Blocks.COPPER_GRATE || b == Blocks.CHISELED_STONE_BRICKS
                || b == Blocks.STONE_BRICKS || b == Blocks.CRACKED_STONE_BRICKS || b == Blocks.MOSSY_STONE_BRICKS
                || b == Blocks.SMOOTH_STONE || b == Blocks.COBBLESTONE || b == Blocks.MOSSY_COBBLESTONE
                || b == Blocks.STONE_BRICK_STAIRS || b == Blocks.STONE_BRICK_SLAB || b == Blocks.IRON_BARS
                || b == Blocks.IRON_DOOR || b == Blocks.IRON_TRAPDOOR || b == Blocks.DEEPSLATE_BRICKS
                || b == Blocks.DEEPSLATE_TILES || b == Blocks.POLISHED_DEEPSLATE || b == Blocks.COBBLED_DEEPSLATE
                || b == Blocks.CHISELED_DEEPSLATE || b == Blocks.POLISHED_BLACKSTONE_BRICKS
                || b == Blocks.CHISELED_POLISHED_BLACKSTONE || b == Blocks.BLACKSTONE_STAIRS
                || b == Blocks.GILDED_BLACKSTONE || b == Blocks.SOUL_LANTERN || b == Blocks.CHISELED_SANDSTONE
                || b == Blocks.CUT_SANDSTONE || b == Blocks.SMOOTH_SANDSTONE || b == Blocks.NETHER_BRICKS
                || b == Blocks.CHISELED_NETHER_BRICKS || b == Blocks.RED_NETHER_BRICKS || b == Blocks.OAK_PLANKS
                || b == Blocks.OAK_LOG || b == Blocks.OAK_FENCE || b == Blocks.TORCH || b == Blocks.LANTERN
                || b == Blocks.COBWEB || b == Blocks.RAIL || b == Blocks.CHEST || b == Blocks.BARREL;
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
