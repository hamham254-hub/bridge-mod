package com.example.bridge;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.Predicate;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

public class BambooMod implements ClientModInitializer {
    private boolean running, paused, plant, looping;
    private int length, rows, row, cell, ticks, reports;
    private BlockPos origin, point1, point2;
    // Up to 3 areas: points 1-2, 3-4 and 5-6 are done one after another
    private final BlockPos[] pts = new BlockPos[6];
    private int areaIdx;
    private Direction forward, right;
    private Item held;
    private final List<BlockPos> chests = new ArrayList<>(); // up to 20
    private int chestIndex, tries, delay;
    private boolean waiting, chestsEmpty, returning;
    private List<BlockPos> path = new ArrayList<>();
    private int pathIndex, stuckTicks;
    private Vec3 lastPos;
    private boolean noPath;
    private int supply, slotIndex; // supply: 0 planting, 1 walking to chest, 2 opening, 3 taking

    // Mud and farmland are slightly lower than a full block, so round the feet up
    private static BlockPos standingCell(double x, double y, double z) {
        return BlockPos.containing(x, y + 0.2, z);
    }

    private void release(Minecraft mc) {
        mc.options.keyUp.setDown(false);
        mc.options.keySprint.setDown(false);
        mc.options.keyShift.setDown(false);
        mc.options.keyJump.setDown(false);
    }

    private void stop(Minecraft mc) {
        if (running) release(mc);
        running = paused = looping = false;
        path.clear();
        noPath = false;
        lastPos = null;
        waiting = chestsEmpty = returning = false;
        delay = 0;
        supply = 0;
        held = null;
    }

    // Both points are opposite corners; rows run along the longer side
    private void setArea(BlockPos a, BlockPos b) {
        int dx = b.getX() - a.getX();
        int dz = b.getZ() - a.getZ();
        Direction xDir = dx >= 0 ? Direction.EAST : Direction.WEST;
        Direction zDir = dz >= 0 ? Direction.SOUTH : Direction.NORTH;
        boolean alongX = Math.abs(dx) >= Math.abs(dz);
        forward = alongX ? xDir : zDir;
        right = alongX ? zDir : xDir;
        length = Math.min(256, Math.max(Math.abs(dx), Math.abs(dz)) + 1);
        rows = Math.min(256, Math.min(Math.abs(dx), Math.abs(dz)) + 1);
        origin = a;
    }

    private void begin(Minecraft mc) {
        row = cell = ticks = 0;
        paused = false;
        running = true;
        // Holding a block: walk and plant. Empty hand or tool: just run.
        plant = mc.player.getMainHandItem().getItem() instanceof BlockItem;
        // Not holding a block, but carrying bamboo: plant that
        var inv = mc.player.getInventory();
        for (int i = 0; !plant && i < 36; i++) {
            if (inv.getItem(i).getItem() == Items.BAMBOO) {
                held = Items.BAMBOO;
                plant = true;
            }
        }
        reports = 0;
        returning = true; // first run to the starting cell, then look down
        path.clear();
        say(mc, plant ? "โหมดปลูก" : "โหมดวิ่ง (ไม่พบไผ่)");
    }

    // Message shown only to this player
    private void say(Minecraft mc, String text) {
        mc.player.sendSystemMessage(Component.literal("[Bridge 1.26] " + text));
    }

    // Cell k of row r (rows alternate direction)
    private BlockPos at(int r, int k) {
        int along = r % 2 == 0 ? k : length - 1 - k;
        return origin.relative(right, r).relative(forward, along);
    }

    // Flat see-through blue floor over every marked area
    private void draw(Minecraft mc) {
        if (mc.level == null) return;
        for (int k = 0; k < 3; k++) {
            BlockPos a = pts[2 * k];
            if (a == null) continue;
            BlockPos b = pts[2 * k + 1] == null ? a : pts[2 * k + 1];
            double y = a.getY() + 0.01;
            Gizmos.cuboid(new AABB(
                    Math.min(a.getX(), b.getX()), y, Math.min(a.getZ(), b.getZ()),
                    Math.max(a.getX(), b.getX()) + 1, y + 0.01,
                    Math.max(a.getZ(), b.getZ()) + 1),
                    GizmoStyle.fill(0x600090FF));
        }
    }

    private boolean complete(int k) {
        return pts[2 * k] != null && pts[2 * k + 1] != null;
    }

    // index of the next finished area after k, or -1
    private int nextArea(int k) {
        for (int i = k + 1; i < 3; i++) if (complete(i)) return i;
        return -1;
    }

    private void useArea(int k) {
        areaIdx = k;
        point1 = pts[2 * k];
        point2 = pts[2 * k + 1];
        setArea(point1, point2);
    }

    // Point numbers 0..5 = points 1..6
    private void markPoint(Minecraft mc, int k) {
        var p = mc.player;
        if (p == null || k < 0 || k > 5) return;
        stop(mc);
        pts[k] = standingCell(p.getX(), p.getY(), p.getZ());
        if (k % 2 == 0) pts[k + 1] = null; // a new first corner starts a new pair
        if (k < 2) {
            point1 = pts[0];
            point2 = pts[1];
            if (k == 0) origin = null;
            if (complete(0)) setArea(pts[0], pts[1]);
        }
    }

    // Purple menu: category tabs on the left, actions on the right
    private class Menu extends Screen {
        private final String[] tabs = {"AREA", "PLANT"};
        private final String[][][] items = {
            {{"POINT 1", "p0"}, {"POINT 2", "p1"}, {"POINT 3", "p2"}, {"POINT 4", "p3"},
             {"POINT 5", "p4"}, {"POINT 6", "p5"}, {"CHEST", "chest"}, {"CLEAR", ".clear"}},
            {{"START", ".start"}, {"LOOP", ".wloop"}, {"PAUSE", ".pause"},
             {"RESUME", ".resume"}, {"STOP", ".bstop"}}};
        private int tab = 1;

        Menu() {
            super(Component.literal("Bridge Mod"));
        }

        private int left() { return width / 2 - 120; }
        private int top() { return height / 2 - 85; }
        private int cols() { return items[tab].length > 5 ? 2 : 1; }
        private int itemW() { return cols() == 2 ? 68 : 140; }
        private int itemX(int i) {
            int perCol = (items[tab].length + cols() - 1) / cols();
            return left() + 90 + (i / perCol) * 72;
        }
        private int itemY(int i) {
            int perCol = (items[tab].length + cols() - 1) / cols();
            return top() + 44 + (i % perCol) * 24;
        }

        private boolean inside(double mx, double my, int x, int y, int w) {
            return mx >= x && mx < x + w && my >= y && my < y + 20;
        }

        private void box(GuiGraphicsExtractor g, String label, int x, int y, int w, boolean lit) {
            g.fill(x, y, x + w, y + 20, 0xFFB070FF);
            g.fill(x + 1, y + 1, x + w - 1, y + 19, lit ? 0xFF8A4FD6 : 0xF02A1650);
            g.centeredText(font, label, x + w / 2, y + 6, 0xFFFFFFFF);
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
            super.extractRenderState(g, mx, my, delta);
            int x = left(), y = top();
            g.fill(x, y, x + 240, y + 170, 0xFFB070FF);
            g.fill(x + 2, y + 2, x + 238, y + 168, 0xE01C0F38);
            g.centeredText(font, "BRIDGE CLIENT", x + 120, y + 10, 0xFFFFFFFF);
            g.centeredText(font, "Fabric Mod", x + 120, y + 22, 0xFFC9A8FF);
            g.fill(x + 8, y + 35, x + 232, y + 36, 0xFFB070FF);
            for (int i = 0; i < tabs.length; i++) {
                int ty = y + 44 + i * 24;
                box(g, tabs[i], x + 10, ty, 70, i == tab || inside(mx, my, x + 10, ty, 70));
            }
            for (int i = 0; i < items[tab].length; i++) {
                box(g, items[tab][i][0], itemX(i), itemY(i), itemW(),
                        inside(mx, my, itemX(i), itemY(i), itemW()));
            }
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            double mx = event.x(), my = event.y();
            int x = left(), y = top();
            for (int i = 0; i < tabs.length; i++) {
                if (inside(mx, my, x + 10, y + 44 + i * 24, 70)) {
                    tab = i;
                    return true;
                }
            }
            for (int i = 0; i < items[tab].length; i++) {
                if (inside(mx, my, itemX(i), itemY(i), itemW())) {
                    String action = items[tab][i][1];
                    Minecraft mc = Minecraft.getInstance();
                    mc.gui.setScreen(null);
                    if (action.length() == 2 && action.startsWith("p")) {
                        markPoint(mc, action.charAt(1) - '0');
                    } else if (action.equals("chest")) {
                        markChest(mc);
                    } else {
                        command(mc, new String[] {action});
                    }
                    return true;
                }
            }
            return super.mouseClicked(event, doubleClick);
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }
    }

    // Slash commands are handled on the client and never sent to the server
    private boolean slash(Minecraft mc, String text) {
        switch (text.trim()) {
            case "set a", "set 1" -> markPoint(mc, 0);
            case "set b", "set 2" -> markPoint(mc, 1);
            case "set c", "set 3" -> markPoint(mc, 2);
            case "set d", "set 4" -> markPoint(mc, 3);
            case "set e", "set 5" -> markPoint(mc, 4);
            case "set f", "set 6" -> markPoint(mc, 5);
            case "set chest" -> markChest(mc);
            case "plant start" -> command(mc, new String[] {".start"});
            case "plant loop" -> command(mc, new String[] {".wloop"});
            case "plant stop" -> stop(mc);
            default -> { return true; }
        }
        return false;
    }

    private boolean command(Minecraft mc, String[] a) {
        var p = mc.player;
        switch (a[0]) {
            case ".stop" -> { stop(mc); return true; } // MacroMod also stops and hides it
            case ".bstop" -> stop(mc);
            case ".pause" -> {
                if (running) { release(mc); running = false; paused = true; }
            }
            case ".resume" -> {
                if (paused) { paused = false; running = true; ticks = 0; }
            }
            case ".clear" -> { stop(mc); java.util.Arrays.fill(pts, null); point1 = point2 = origin = null; chests.clear(); chestIndex = 0; }
            case ".start", ".wloop" -> {
                if (p != null && complete(0)) {
                    stop(mc);
                    useArea(0);
                    begin(mc);
                    looping = a[0].equals(".wloop");
                }
            }
            case ".bamboo" -> {
                if (p == null || a.length != 3) return false;
                try {
                    int l = Math.max(1, Math.min(256, Integer.parseInt(a[1])));
                    int w = Math.max(1, Math.min(256, Integer.parseInt(a[2])));
                    stop(mc);
                    origin = point1 = standingCell(p.getX(), p.getY(), p.getZ());
                    forward = p.getDirection();
                    right = forward.getClockWise();
                    length = l;
                    rows = w;
                    point2 = origin.relative(forward, l - 1).relative(right, w - 1);
                    pts[0] = point1;
                    pts[1] = point2;
                    areaIdx = 99;
                    begin(mc);
                } catch (NumberFormatException e) {
                    return false;
                }
            }
            default -> { return true; }
        }
        return false; // not sent to the server
    }

    // Look at a chest, then mark it
    private void markChest(Minecraft mc) {
        if (mc.player == null) return;
        if (mc.hitResult instanceof BlockHitResult look
                && look.getType() == HitResult.Type.BLOCK) {
            BlockPos pos = look.getBlockPos();
            if (chests.contains(pos)) {
                say(mc, "กล่องนี้มาร์คแล้ว");
            } else if (chests.size() >= 20) {
                say(mc, "ครบ 20 กล่องแล้ว (ใช้ Clear เพื่อล้าง)");
            } else {
                chests.add(pos);
                chestIndex = chests.size() - 1; // newest chest is emptied first
                say(mc, "มาร์คกล่องที่ " + chests.size() + "/20");
            }
        } else {
            say(mc, "เล็งไปที่กล่องก่อน");
        }
    }

    // Walk to the marked chest, take the planting item, then go back to work
    private void restock(Minecraft mc) {
        var p = mc.player;
        BlockPos chest = chests.get(chestIndex);
        if (supply == 1) {
            boolean arrived = navigate(mc, c -> {
                double ddx = chest.getX() + 0.5 - (c.getX() + 0.5);
                double ddz = chest.getZ() + 0.5 - (c.getZ() + 0.5);
                return ddx * ddx + ddz * ddz <= 4.0 && Math.abs(c.getY() - chest.getY()) <= 2;
            }, chest.getX(), chest.getZ());
            if (!arrived) {
                if (++ticks > 1200) { say(mc, "เดินไปกล่องไม่ถึง"); stop(mc); }
                return;
            }
            release(mc);
            mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, new BlockHitResult(
                    Vec3.atCenterOf(chest), Direction.UP, chest, false));
            supply = 2;
            ticks = 0;
        } else if (supply == 2) {
            if (p.containerMenu != p.inventoryMenu && ++ticks > 10) {
                supply = 3;
                slotIndex = 0;
            } else if (++ticks > 100) {
                say(mc, "เปิดกล่องไม่ได้");
                nextChest(mc);
            }
        } else {
            var menu = p.containerMenu;
            int chestSlots = menu.slots.size() - 36;
            while (slotIndex < chestSlots) {
                int i = slotIndex++;
                if (menu.slots.get(i).getItem().getItem() == held) {
                    mc.gameMode.handleContainerInput(
                            menu.containerId, i, 0, ContainerInput.QUICK_MOVE, p);
                    return; // one stack per tick
                }
            }
            p.closeContainer();
            supply = 0;
            returning = true;
            path.clear();
            ticks = 0;
            if (!carrying(p.getInventory())) nextChest(mc);
        }
    }

    private void nextChest(Minecraft mc) {
        release(mc);
        path.clear();
        ticks = 0;
        chestIndex = (chestIndex - 1 + chests.size()) % chests.size(); // then the one before
        if (++tries >= chests.size()) {
            say(mc, "ไผ่หมดทุกกล่อง");
            chestsEmpty = true;
            supply = 0;
        } else {
            supply = 1;
        }
    }

    // Grown bamboo in the way: cut it with a sword from the inventory
    private boolean cutBamboo(Minecraft mc) {
        var p = mc.player;
        if (!p.horizontalCollision) return false;
        double yaw = Math.toRadians(p.getYRot());
        double fx = -Math.sin(yaw), fz = Math.cos(yaw);
        BlockPos found = null;
        for (double side : new double[] {0, -0.35, 0.35}) {
            BlockPos pos = standingCell(p.getX() + fx * 0.55 - fz * side,
                    p.getY(), p.getZ() + fz * 0.55 + fx * side);
            if (mc.level.getBlockState(pos).getBlock() == Blocks.BAMBOO) {
                found = pos;
                break;
            }
        }
        if (found == null) return false;
        var inv = p.getInventory();
        if (!p.getMainHandItem().is(ItemTags.SWORDS)) {
            for (int i = 0; i < 36; i++) {
                if (!inv.getItem(i).is(ItemTags.SWORDS)) continue;
                if (i < 9) {
                    inv.setSelectedSlot(i);
                } else {
                    mc.gameMode.handleContainerInput(p.inventoryMenu.containerId, i,
                            inv.getSelectedSlot(), ContainerInput.SWAP, p);
                }
                return true; // cut on the next tick
            }
            return false; // no sword
        }
        mc.gameMode.startDestroyBlock(found, Direction.UP);
        p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
        return true;
    }

    // ---- path finding (flat grid search that walks around grown bamboo) ----

    private static boolean passable(Minecraft mc, int x, int y, int z) {
        BlockPos pos = new BlockPos(x, y, z);
        return mc.level.getBlockState(pos).getCollisionShape(mc.level, pos).isEmpty();
    }

    private static boolean standable(Minecraft mc, int x, int y, int z) {
        return passable(mc, x, y, z) && passable(mc, x, y + 1, z) && !passable(mc, x, y - 1, z);
    }

    private static class Node {
        final BlockPos pos;
        final Node parent;
        final double g, f;
        Node(BlockPos pos, Node parent, double g, double f) {
            this.pos = pos; this.parent = parent; this.g = g; this.f = f;
        }
    }

    private List<BlockPos> findPath(Minecraft mc, BlockPos start,
            Predicate<BlockPos> goal, int tx, int tz) {
        PriorityQueue<Node> open = new PriorityQueue<>((a, b) -> Double.compare(a.f, b.f));
        Map<BlockPos, Double> best = new HashMap<>();
        open.add(new Node(start, null, 0, 0));
        best.put(start, 0.0);
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        int[] dys = {0, 1, -1, -2};
        int visited = 0;
        while (!open.isEmpty() && visited++ < 6000) {
            Node cur = open.poll();
            if (cur.g > best.getOrDefault(cur.pos, 1e9)) continue;
            if (goal.test(cur.pos)) {
                List<BlockPos> out = new ArrayList<>();
                for (Node n = cur; n.parent != null; n = n.parent) out.add(n.pos);
                Collections.reverse(out);
                return out;
            }
            for (int[] d : dirs) {
                for (int dy : dys) {
                    int nx = cur.pos.getX() + d[0], ny = cur.pos.getY() + dy;
                    int nz = cur.pos.getZ() + d[1];
                    if (Math.abs(nx - start.getX()) > 40 || Math.abs(nz - start.getZ()) > 40) continue;
                    if (!standable(mc, nx, ny, nz)) continue;
                    if (dy == 1 && !passable(mc, cur.pos.getX(), cur.pos.getY() + 2, cur.pos.getZ())) continue;
                    BlockPos np = new BlockPos(nx, ny, nz);
                    double g = cur.g + 1 + (dy != 0 ? 0.5 : 0);
                    if (g >= best.getOrDefault(np, 1e9)) continue;
                    best.put(np, g);
                    open.add(new Node(np, cur, g, g + Math.abs(nx - tx) + Math.abs(nz - tz)));
                }
            }
        }
        return new ArrayList<>();
    }

    private static float turnToward(float current, float target, float max) {
        float diff = Mth.wrapDegrees(target - current);
        return current + Math.max(-max, Math.min(max, diff));
    }

    // True if a body-wide straight line on one level is free, so the path can be cut short
    private boolean clearLine(Minecraft mc, double fx, double fz, BlockPos to, int y) {
        if (to.getY() != y) return false;
        double tx = to.getX() + 0.5, tz = to.getZ() + 0.5;
        double len = Math.hypot(tx - fx, tz - fz);
        if (len < 0.01) return true;
        double ux = (tx - fx) / len, uz = (tz - fz) / len;
        for (double d = 0; d <= len; d += 0.4) {
            for (double side : new double[] {-0.3, 0, 0.3}) {
                double x = fx + ux * d - uz * side, z = fz + uz * d + ux * side;
                BlockPos c = BlockPos.containing(x, y, z);
                if (!standable(mc, c.getX(), y, c.getZ())) return false;
            }
        }
        return true;
    }

    // Walk (sprinting, jumping when needed) until the goal cell is reached.
    // Returns true once there. Re-plans when blocked.
    private boolean navigate(Minecraft mc, Predicate<BlockPos> goal, int tx, int tz) {
        var p = mc.player;
        BlockPos here = standingCell(p.getX(), p.getY(), p.getZ());
        if (goal.test(here)) {
            path.clear();
            noPath = false;
            release(mc);
            p.setDeltaMovement(0, p.getDeltaMovement().y, 0);
            return true;
        }
        if (++stuckTicks >= 20) { // not moving: try another route
            if (lastPos != null && lastPos.distanceToSqr(p.position()) < 0.09) path.clear();
            lastPos = p.position();
            stuckTicks = 0;
        }
        if (path.isEmpty()) {
            path = findPath(mc, here, goal, tx, tz);
            pathIndex = 0;
            if (path.isEmpty() && !noPath) say(mc, "หาทางเดินไม่เจอ ลองเดินตรง");
            noPath = path.isEmpty();
        }

        double gx, gz;
        boolean needJump, openRoad = false, nearEnd = false;
        if (path.isEmpty()) { // fallback: straight line
            gx = tx + 0.5;
            gz = tz + 0.5;
            needJump = p.horizontalCollision;
        } else {
            // skip ahead to the furthest node that can be reached in a straight line
            int far = pathIndex;
            int limit = Math.min(path.size() - 1, pathIndex + 10);
            for (int j = limit; j > pathIndex; j--) {
                if (clearLine(mc, p.getX(), p.getZ(), path.get(j), here.getY())) { far = j; break; }
            }
            openRoad = far == limit && far - pathIndex >= 4;
            pathIndex = far;
            BlockPos wp = path.get(pathIndex);
            double wx = wp.getX() + 0.5 - p.getX(), wz = wp.getZ() + 0.5 - p.getZ();
            if (wx * wx + wz * wz < 0.36 && pathIndex < path.size() - 1) pathIndex++;
            wp = path.get(pathIndex);
            gx = wp.getX() + 0.5;
            gz = wp.getZ() + 0.5;
            needJump = wp.getY() > here.getY() || p.horizontalCollision;
            nearEnd = path.size() - pathIndex <= 3;
        }
        double dx = gx - p.getX(), dz = gz - p.getZ();
        boolean facing = true;
        if (dx * dx + dz * dz > 0.09) { // right on top of the point: keep the heading, do not re-aim
            float want = (float) Math.toDegrees(Math.atan2(-dx, dz));
            float diff = Mth.wrapDegrees(want - p.getYRot());
            facing = Math.abs(diff) < 75;
            // ease into the heading: big turns are quick, small corrections are gentle
            float step = Math.max(-20f, Math.min(20f, diff * 0.4f));
            p.setYRot(p.getYRot() + step);
        }
        p.setXRot(0);
        boolean sprinting = facing && !nearEnd;
        mc.options.keyUp.setDown(facing);
        mc.options.keySprint.setDown(sprinting);
        // keep hopping the whole way while running; near the end stay on the ground
        mc.options.keyJump.setDown(sprinting || needJump);
        return false;
    }

    // Sprint-jumping; switched off near the destination so it does not overshoot
    private void run(Minecraft mc, boolean fast) {
        mc.options.keySprint.setDown(fast);
        mc.options.keyJump.setDown(fast);
    }

    private boolean carrying(Inventory inv) {
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).getItem() == held) return true;
        }
        return false;
    }

    private void tick(Minecraft mc) {
        var p = mc.player;
        if (p == null || mc.level == null || mc.gameMode == null) {
            stop(mc);
            return;
        }
        var inv = p.getInventory();
        if (supply == 0 && !returning && p.containerMenu == p.inventoryMenu
                && cutBamboo(mc)) {
            if (++ticks > 6000) stop(mc);
            return;
        }
        if (supply == 0 && plant && !chestsEmpty && !chests.isEmpty()
                && held != null && !carrying(inv)) {
            supply = 1;
            path.clear();
            tries = 0;
            chestIndex %= chests.size();
            ticks = 0;
        }
        if (supply != 0) {
            restock(mc);
            return;
        }
        if (!returning && held != null && p.getMainHandItem().getItem() != held) {
            for (int i = 0; i < 9; i++) {
                if (inv.getItem(i).getItem() == held) { inv.setSelectedSlot(i); break; }
            }
        }
        // Hotbar has none left: swap a stack from the backpack into the selected slot
        if (!returning && held != null && p.getMainHandItem().getItem() != held
                && p.containerMenu == p.inventoryMenu) {
            for (int i = 9; i < 36; i++) {
                if (inv.getItem(i).getItem() == held) {
                    mc.gameMode.handleContainerInput(p.inventoryMenu.containerId, i,
                            inv.getSelectedSlot(), ContainerInput.SWAP, p);
                    break;
                }
            }
        }
        if (held == null && p.getMainHandItem().getItem() instanceof BlockItem) {
            held = p.getMainHandItem().getItem();
        }
        // No planting item in hand yet: stand still until the hotbar is refilled
        if (plant && !returning && held != null && p.getMainHandItem().getItem() != held) {
            release(mc);
            ticks = 0;
            delay = 10;
            if (!waiting) say(mc, "พักรอไผ่ เติมใน hotbar แล้วจะปลูกต่อ");
            waiting = true;
            return;
        }
        if (delay > 0) { // short pause so the server sees the new stack
            delay--;
            release(mc);
            return;
        }
        waiting = chestsEmpty = false;
        if (++ticks > 6000) { // stuck
            stop(mc);
            return;
        }

        // Walk to the middle of the next cell, never past the edge of the area
        BlockPos target = at(row, cell);
        double dx = target.getX() + 0.5 - p.getX();
        double dz = target.getZ() + 0.5 - p.getZ();
        if (returning) {
            if (!navigate(mc, c -> c.getX() == target.getX() && c.getZ() == target.getZ(),
                    target.getX(), target.getZ())) {
                return;
            }
            returning = false;
            run(mc, false);
            p.setDeltaMovement(0, p.getDeltaMovement().y, 0);
        }
        if (plant) p.setXRot(70); // look down once back
        double dist = dx * dx + dz * dz;
        if (dist > 0.04) {
            p.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
            mc.options.keyUp.setDown(true);
            if (returning) {
                run(mc, dist > 9);
            } else {
                mc.options.keyJump.setDown(false);
                mc.options.keySprint.setDown(!plant);
            }
            return;
        }
        ticks = 0;
        if (returning) { // arrived: stop running and look down again
            returning = false;
            run(mc, false);
            p.setXRot(70);
        }

        // At the end of a row, drop momentum so the turn does not overshoot
        if (cell == length - 1) p.setDeltaMovement(0, p.getDeltaMovement().y, 0);

        // Plant where the player is standing
        if (plant) {
            BlockPos ground = target.below();
            String where = target.getX() + " " + target.getY() + " " + target.getZ()
                    + " พื้น=" + mc.level.getBlockState(ground).getBlock().getName().getString();
            if (mc.level.getBlockState(target).canBeReplaced()) {
                Vec3 hit = Vec3.atCenterOf(ground).add(0, 0.5, 0);
                var result = mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND,
                        new BlockHitResult(hit, Direction.UP, ground, false));
                p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
                if (reports++ < 3) say(mc, "วางที่ " + where + " ถือ="
                        + p.getMainHandItem().getHoverName().getString()
                        + " ผล=" + result.getClass().getSimpleName());
            } else if (reports++ < 3) {
                say(mc, "ช่องไม่ว่าง " + where + " ในช่อง="
                        + mc.level.getBlockState(target).getBlock().getName().getString());
            }
        }
        if (++cell >= length) {
            cell = 0;
            if (++row >= rows) {
                int next = nextArea(areaIdx);
                if (areaIdx < 3 && next >= 0) { // on to the next marked area
                    useArea(next);
                    row = 0;
                    returning = true;
                    path.clear();
                } else if (looping) { // start over from the first area
                    if (areaIdx < 3) useArea(0);
                    row = 0;
                    returning = true;
                    path.clear();
                } else {
                    stop(mc);
                }
            }
        }
    }

    @Override
    public void onInitializeClient() {
        KeyMapping mark1 = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.bridge-mod.point1", InputConstants.KEY_B, KeyMapping.Category.MISC));
        KeyMapping mark2 = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.bridge-mod.point2", InputConstants.KEY_I, KeyMapping.Category.MISC));

        KeyMapping menuKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.bridge-mod.menu", InputConstants.KEY_L, KeyMapping.Category.MISC));

        ClientSendMessageEvents.ALLOW_COMMAND.register(text ->
                slash(Minecraft.getInstance(), text));

        ClientSendMessageEvents.ALLOW_CHAT.register(message ->
                command(Minecraft.getInstance(), message.trim().split(" +")));

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            var p = mc.player;
            draw(mc);
            while (menuKey.consumeClick()) {
                mc.gui.setScreen(new Menu());
            }
            while (mark1.consumeClick()) markPoint(mc, 0);
            while (mark2.consumeClick()) markPoint(mc, 1);
        });

        ClientTickEvents.START_CLIENT_TICK.register(mc -> {
            if (running) tick(mc);
        });
    }
}
