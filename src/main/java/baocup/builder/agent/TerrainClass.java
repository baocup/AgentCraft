package baocup.builder.agent;

import com.google.gson.JsonObject;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.LiquidBlock;

/** 地形勘测用的方块归类：自然地表 / 树木 / 植被 / 人工建筑，以及俯瞰覆盖码。 */
final class TerrainClass {
    private TerrainClass() {
    }

    static String key(String id) {
        return id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
    }

    static boolean tree(BlockState state) {
        return state.is(BlockTags.LEAVES);
    }

    static boolean plant(String id, BlockState state) {
        return state.is(BlockTags.FLOWERS) || state.is(BlockTags.SAPLINGS) || state.is(BlockTags.CROPS)
                || veg(id);
    }

    static boolean veg(String k) {
        if (k.endsWith("_sapling") || k.endsWith("_grass") || k.endsWith("_fern") || k.endsWith("_tulip")
                || k.endsWith("_orchid") || k.endsWith("_daisy") || k.endsWith("_bluet") || k.endsWith("_rose")
                || k.endsWith("_fungus") || k.endsWith("_roots") || k.endsWith("_sprouts") || k.endsWith("_vines")
                || k.contains("coral") || k.endsWith("_stem") || k.endsWith("_crop") || k.endsWith("_azalea")
                || k.endsWith("_lichen") || k.endsWith("_mushroom")) {
            return true;
        }
        switch (k) {
            case "fern", "pink_petals", "dandelion", "poppy", "cornflower", "lily_pad", "lily_of_the_valley", "wither_rose",
                 "sunflower", "lilac", "peony", "rose_bush", "pitcher_plant", "torchflower", "dead_bush",
                 "cactus", "bamboo", "sugar_cane", "vine", "seagrass", "kelp", "sea_pickle", "wheat",
                 "carrots", "potatoes", "beetroots", "sweet_berry_bush", "big_dripleaf", "small_dripleaf",
                 "spore_blossom", "hanging_roots", "glow_lichen", "azalea", "flowering_azalea",
                 "moss_carpet", "pale_hanging_moss", "brown_mushroom", "red_mushroom" -> {
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    static boolean terrain(String k) {
        if (k.endsWith("_ore") || k.endsWith("_terracotta") && !k.endsWith("_glazed_terracotta") || k.endsWith("_nylium") || k.endsWith("_ice")
                || k.startsWith("infested_") || k.equals("sandstone") || k.equals("red_sandstone")) {
            return true;
        }
        switch (k) {
            case "stone", "granite", "diorite", "andesite", "deepslate", "tuff", "calcite", "dripstone_block",
                 "pointed_dripstone", "basalt", "smooth_basalt", "blackstone", "netherrack", "soul_sand",
                 "soul_soil", "magma_block", "end_stone", "obsidian", "crying_obsidian", "glowstone",
                 "amethyst_block", "budding_amethyst", "clay", "moss_block", "mud", "muddy_mangrove_roots",
                 "sand", "red_sand", "gravel", "dirt", "coarse_dirt", "rooted_dirt", "podzol", "mycelium",
                 "grass_block", "snow_block", "snow", "ice", "packed_ice", "blue_ice", "powder_snow",
                 "terracotta", "bedrock" -> {
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    /** 俯瞰时该列最上层是什么。 */
    static char cover(String k, BlockState st) {
        if (st.getBlock() instanceof LiquidBlock) {
            return st.getFluidState().is(FluidTags.LAVA) ? '!' : '~';
        }
        if (tree(st)) {
            return 'T';
        }
        if (plant(k, st)) {
            return 'v';
        }
        if (st.is(BlockTags.LOGS) || !terrain(k)) {
            return '#';
        }
        if (k.equals("grass_block")) {
            return 'g';
        }
        if (k.contains("snow") || k.contains("ice")) {
            return 'i';
        }
        if (k.equals("sand") || k.equals("red_sand") || k.equals("gravel")
                || k.equals("sandstone") || k.equals("red_sandstone")) {
            return 'a';
        }
        if (k.contains("nether") || k.contains("soul_") || k.contains("magma") || k.contains("nylium")
                || k.equals("basalt") || k.equals("blackstone") || k.equals("glowstone")) {
            return 'n';
        }
        if (k.equals("end_stone") || k.contains("obsidian")) {
            return 'e';
        }
        if (k.equals("clay") || k.contains("terracotta") || k.equals("mud")) {
            return 'c';
        }
        if (k.contains("dirt") || k.equals("podzol") || k.equals("mycelium") || k.equals("moss_block")) {
            return 'd';
        }
        return 'r';
    }

    static JsonObject legend(char[] bands) {
        JsonObject o = new JsonObject();
        o.addProperty("altitudeBands", new String(bands) + "（低→高，按选区 min..max 均分）");
        o.addProperty("overlays", "~ 水面 / ! 岩浆 / T 树木 / # 既有建筑或人工方块 / ? 区块未加载 / 空格 无地表");
        o.addProperty("coverCodes", "g 草方块 d 泥土类 a 沙/沙岩/沙砾 r 岩石类 i 冰雪 n 下界岩类 "
                + "e 末地/黑曜石 c 黏土/陶瓦/泥 v 植被 T 树 # 人工 ~ 水 ! 岩浆");
        return o;
    }
}