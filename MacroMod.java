package com.example.bridge;

import java.util.ArrayList;
import java.util.List;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;

public class MacroMod implements ClientModInitializer {
    private record Frame(boolean[] keys, float yaw, float pitch, int slot) {}

    private final List<Frame> frames = new ArrayList<>();
    private boolean recording, playing, looping;
    private int index;

    private static KeyMapping[] keys(Minecraft mc) {
        var o = mc.options;
        return new KeyMapping[] {o.keyUp, o.keyDown, o.keyLeft, o.keyRight,
                o.keyJump, o.keyShift, o.keySprint, o.keyAttack, o.keyUse};
    }

    private void stop(Minecraft mc) {
        if (playing) for (KeyMapping k : keys(mc)) k.setDown(false);
        recording = playing = looping = false;
    }

    @Override
    public void onInitializeClient() {
        ClientSendMessageEvents.ALLOW_CHAT.register(message -> {
            Minecraft mc = Minecraft.getInstance();
            switch (message.trim()) {
                case ".rec" -> { stop(mc); frames.clear(); recording = true; }
                case ".stop" -> { stop(mc); return true; }
                case ".play" -> { stop(mc); index = 0; playing = true; }
                case ".loop" -> { stop(mc); index = 0; playing = looping = true; }
                default -> { return true; }
            }
            return false; // commands are not sent to the server
        });

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            var p = mc.player;
            if (p == null) { stop(mc); return; }
            if (!recording || frames.size() >= 12000) return; // max 10 minutes
            KeyMapping[] k = keys(mc);
            boolean[] down = new boolean[k.length];
            for (int i = 0; i < k.length; i++) down[i] = k[i].isDown();
            frames.add(new Frame(down, p.getYRot(), p.getXRot(),
                    p.getInventory().getSelectedSlot()));
        });

        ClientTickEvents.START_CLIENT_TICK.register(mc -> {
            var p = mc.player;
            if (!playing || p == null) return;
            if (index >= frames.size()) {
                if (looping && !frames.isEmpty()) index = 0;
                else { stop(mc); return; }
            }
            Frame f = frames.get(index++);
            p.setYRot(f.yaw());
            p.setXRot(f.pitch());
            p.getInventory().setSelectedSlot(f.slot());
            KeyMapping[] k = keys(mc);
            for (int i = 0; i < k.length; i++) k[i].setDown(f.keys()[i]);
        });
    }
}
