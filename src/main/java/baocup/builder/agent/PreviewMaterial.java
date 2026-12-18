package baocup.builder.agent;

/**
 * 用原创几何色块标注交互面和铺设方向，不需要客户端贴图。
 * 颜色绑定方块状态。家具朝向、床头和箱扣可在固定机位直接比较。
 */
record PreviewMaterial(Kind kind, int side, int top, int front, boolean head, boolean lit) {
    enum Kind { PLAIN, BED, CHEST, WORKBENCH, FURNACE, MASONRY, PLANKS, LADDER }

    static PreviewMaterial of(Placement p) {
        String id = p.block;
        String state = p.state == null ? "" : p.state;
        Kind kind = switch (id) {
            case "minecraft:chest", "minecraft:trapped_chest", "minecraft:ender_chest" -> Kind.CHEST;
            case "minecraft:crafting_table" -> Kind.WORKBENCH;
            case "minecraft:furnace", "minecraft:blast_furnace", "minecraft:smoker" -> Kind.FURNACE;
            case "minecraft:ladder" -> Kind.LADDER;
            default -> id.endsWith("_bed") ? Kind.BED : id.endsWith("_planks") ? Kind.PLANKS
                    : id.endsWith("bricks") || id.endsWith("_tiles") ? Kind.MASONRY : Kind.PLAIN;
        };
        int front = state.contains("facing=east") ? 1 : state.contains("facing=west") ? -1
                : state.contains("facing=south") ? 2 : -2;
        int side = switch (kind) {
            case BED -> VisualRenderer.colorOf(id.substring(0,id.length()-4)+"_wool", 0);
            case CHEST -> id.equals("minecraft:ender_chest") ? 0x275350 : 0xCA843B;
            case WORKBENCH -> 0xAE733C;
            case FURNACE -> 0x838488;
            case LADDER -> 0xC99955;
            default -> VisualRenderer.colorOf(id,0);
        };
        int top = kind == Kind.PLAIN ? VisualRenderer.colorOf(id,1) : side;
        return new PreviewMaterial(kind,side,top,front,state.contains("part=head"),state.contains("lit=true"));
    }

    int paint(int nx, int ny, int nz, double u, double v, double pixel) {
        int base = ny > 0 ? top : side;
        if (kind == Kind.PLAIN || pixel > 0.10) return base;
        boolean face = nx+2*nz == front;
        double x = Math.abs(u-0.5);
        return switch (kind) {
            case BED -> {
                double along = Math.abs(front)==1 ? u : v;
                if (ny > 0 && head && (front>0 ? along>0.52 : along<0.48)) yield 0xFAF0D6;
                if (ny == 0 && v < 0.29 || ny < 0) yield 0x855433;
                yield base;
            }
            case CHEST -> {
                if (ny == 0 && face && x < 0.08 && v>0.36 && v<0.66) yield 0xF5D778;
                if (x > 0.36 || (ny == 0 && (v < 0.08 || v>0.80 || Math.abs(v-0.57)<0.036))
                        || (ny!=0 && Math.abs(v-0.5)>0.36)) yield 0x5C371E;
                yield base;
            }
            case FURNACE -> {
                if (face && x < 0.34 && (v>0.66 && v<0.78 || v>0.18 && v<0.46)) {
                    yield lit && v<0.46 ? 0xFFCE69 : 0x242732;
                }
                if (x>0.42 || v<0.07 || v>0.93) yield 0x52565A;
                yield base;
            }
            case WORKBENCH -> {
                if (x>0.39 || v<0.10 || v>0.90) yield 0x633824;
                if (ny>0) yield Math.abs(x-0.13)<0.02 || Math.abs(Math.abs(v-0.5)-0.13)<0.02
                        ? 0x623B24 : 0xE0A753;
                yield Math.abs(v-0.69)<0.045 || x<0.04 && v>0.28 ? 0xDCBD86 : base;
            }
            case MASONRY -> {
                if (ny!=0 || pixel > 0.04) yield base;
                yield Math.abs(v-0.5)<0.022 || (v<0.5 ? x<0.02 : x>0.48)
                        ? VisualRenderer.shift(base,-24) : base;
            }
            case PLANKS -> {
                if (pixel > 0.045) yield base;
                yield Math.abs(4*v-Math.rint(4*v)) < 0.055 ? VisualRenderer.shift(base,-22) : base;
            }
            case LADDER -> x > 0.32 || Math.abs(4*v-Math.rint(4*v)) < 0.2 ? base : 0x684A2D;
            default -> base;
        };
    }
}
