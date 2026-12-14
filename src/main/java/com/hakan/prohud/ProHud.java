package com.hakan.prohud;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.projectile.ProjectileUtil;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public class ProHud implements ClientModInitializer {

    private static boolean enabled = true;
    private static KeyBinding toggleKey;

    private static final Map<UUID, Float> smoothedHealthMap = new HashMap<>();
    private static final Map<UUID, Vec3d> lastPosMap = new HashMap<>();

    private static long lastAttackTimeMs = 0L;
    private static final long HIT_CONFIRM_MS = 240L;

    private static PlayerEntity focusedPlayer = null;
    private static double focusedDistance = -1.0;
    private static boolean onTargetHitbox = false;

    @Override
    public void onInitializeClient() {
        KeyBinding.Category prohudCategory = KeyBinding.Category.create(Identifier.of("prohud", "main"));
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.prohud.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_H,
                prohudCategory
        ));

        AttackEntityCallback.EVENT.register((player, world, hand, entity, hitResult) -> {
            if (world.isClient() && entity instanceof PlayerEntity target && target != player) {
                lastAttackTimeMs = System.currentTimeMillis();
            }
            return ActionResult.PASS;
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (toggleKey.wasPressed()) {
                enabled = !enabled;
                if (client.player != null) {
                    client.player.sendMessage(
                            Text.literal(enabled ? "§a[ProHUD] Acik" : "§c[ProHUD] Kapali"),
                            true
                    );
                }
            }

            if (!enabled || client.player == null || client.world == null) {
                focusedPlayer = null;
                onTargetHitbox = false;
                return;
            }

            updateFocusAndTracking(client);
        });

        HudRenderCallback.EVENT.register(this::renderHud);
    }

    private void updateFocusAndTracking(MinecraftClient client) {
        PlayerEntity self = client.player;
        if (self == null || client.world == null) return;

        for (PlayerEntity p : client.world.getPlayers()) {
            if (p == self || !p.isAlive() || p.isSpectator()) continue;
            lastPosMap.putIfAbsent(p.getUuid(), p.getEntityPos());
        }

        double maxRange = 6.0;
        Vec3d eyePos = self.getCameraPosVec(1.0f);
        Vec3d lookVec = self.getRotationVec(1.0f);
        Vec3d endVec = eyePos.add(lookVec.x * maxRange, lookVec.y * maxRange, lookVec.z * maxRange);
        Box searchBox = self.getBoundingBox().stretch(lookVec.multiply(maxRange)).expand(1.0);

        EntityHitResult hitResult = ProjectileUtil.raycast(
                self,
                eyePos,
                endVec,
                searchBox,
                e -> e instanceof PlayerEntity p && !p.isSpectator() && p.isAlive() && p != self,
                maxRange * maxRange
        );

        if (hitResult != null && hitResult.getEntity() instanceof PlayerEntity direct) {
            focusedPlayer = direct;
            focusedDistance = eyePos.distanceTo(hitResult.getPos());
            onTargetHitbox = true;
            return;
        }

        onTargetHitbox = false;
        PlayerEntity best = null;
        double bestDot = 0.965;
        double bestDist = 18.0;

        for (PlayerEntity p : client.world.getPlayers()) {
            if (p == self || !p.isAlive() || p.isSpectator() || p.isInvisible()) continue;
            double dist = self.distanceTo(p);
            if (dist > 18.0) continue;

            Vec3d dir = p.getBoundingBox().getCenter().subtract(eyePos).normalize();
            double dot = lookVec.dotProduct(dir);
            if (dot > bestDot) {
                bestDot = dot;
                best = p;
                bestDist = dist;
            }
        }

        focusedPlayer = best;
        focusedDistance = best != null ? bestDist : -1.0;
    }

    private void renderHud(DrawContext context, RenderTickCounter tickCounter) {
        if (!enabled) return;

        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || client.world == null || client.options.hudHidden) return;

        int width = context.getScaledWindowWidth();
        int height = context.getScaledWindowHeight();
        int centerX = width / 2;
        int centerY = height / 2;
        TextRenderer textRenderer = client.textRenderer;
        float tickDelta = tickCounter.getTickProgress(true);

        renderAllPlayersRedHealthAboveName(context, textRenderer, client, width, height, tickDelta);
        renderAimAssistance(context, centerX, centerY);
    }

    private void renderAllPlayersRedHealthAboveName(
            DrawContext context,
            TextRenderer textRenderer,
            MinecraftClient client,
            int screenW,
            int screenH,
            float tickDelta
    ) {
        PlayerEntity self = client.player;
        if (self == null || client.world == null) return;

        Camera camera = client.gameRenderer.getCamera();
        Vec3d camPos = camera.getCameraPos();

        Vec3d forward = Vec3d.fromPolar(camera.getPitch(), camera.getYaw()).normalize();
        Vec3d worldUp = new Vec3d(0.0, 1.0, 0.0);
        Vec3d right = forward.crossProduct(worldUp).normalize();
        Vec3d up = right.crossProduct(forward).normalize();

        double fovRad = Math.toRadians(client.options.getFov().getValue());
        double tanHalfFov = Math.tan(fovRad * 0.5);
        double aspect = (double) screenW / Math.max(1.0, screenH);

        for (PlayerEntity player : client.world.getPlayers()) {
            if (player == self || !player.isAlive() || player.isSpectator() || player.isInvisible()) {
                continue;
            }

            double dist = self.distanceTo(player);
            if (dist > 48.0) continue;

            double ix = MathHelper.lerp(tickDelta, player.lastX, player.getX());
            double iy = MathHelper.lerp(tickDelta, player.lastY, player.getY()) + player.getHeight() + 0.52;
            double iz = MathHelper.lerp(tickDelta, player.lastZ, player.getZ());

            Vec3d rel = new Vec3d(ix - camPos.x, iy - camPos.y, iz - camPos.z);
            double zCam = rel.dotProduct(forward);
            if (zCam <= 0.15) continue;

            double xCam = rel.dotProduct(right);
            double yCam = rel.dotProduct(up);

            double ndcX = xCam / (zCam * tanHalfFov * aspect);
            double ndcY = yCam / (zCam * tanHalfFov);

            int drawX = (int) ((ndcX * 0.5 + 0.5) * screenW);
            int drawY = (int) ((-ndcY * 0.5 + 0.5) * screenH);

            if (drawX < -40 || drawX > screenW + 40 || drawY < -30 || drawY > screenH + 30) {
                continue;
            }

            float realHp = Math.max(0.0f, player.getHealth() + player.getAbsorptionAmount());
            float prevSmooth = smoothedHealthMap.getOrDefault(player.getUuid(), realHp);
            float smoothHp = MathHelper.lerp(Math.min(1.0f, tickDelta * 0.30f), prevSmooth, realHp);
            smoothedHealthMap.put(player.getUuid(), smoothHp);

            String hpLabel = String.format("%.1f ♥", smoothHp);
            int textW = textRenderer.getWidth(hpLabel);

            float scale = MathHelper.clamp((float) (1.08 - (dist * 0.008)), 0.78f, 1.05f);

            context.getMatrices().pushMatrix();
            context.getMatrices().translate(drawX, drawY);
            context.getMatrices().scale(scale, scale);

            context.fill(-textW / 2 - 3, -2, textW / 2 + 3, 9, 0x7A0D0F14);
            context.drawTextWithShadow(textRenderer, hpLabel, -textW / 2, 0, 0xFFFF4444);

            context.getMatrices().popMatrix();
        }
    }

    private void renderAimAssistance(DrawContext context, int centerX, int centerY) {
        boolean inMeleeReach = focusedPlayer != null && focusedDistance > 0.0 && focusedDistance <= 3.05;
        boolean hitRecent = (System.currentTimeMillis() - lastAttackTimeMs) <= HIT_CONFIRM_MS;

        if (hitRecent) {
            context.fill(centerX - 3, centerY - 1, centerX - 1, centerY + 1, 0xE6FF6B6B);
            context.fill(centerX + 2, centerY - 1, centerX + 4, centerY + 1, 0xE6FF6B6B);
            context.fill(centerX - 1, centerY - 3, centerX + 1, centerY - 1, 0xE6FF6B6B);
            context.fill(centerX - 1, centerY + 2, centerX + 1, centerY + 4, 0xE6FF6B6B);
        }

        if (focusedPlayer == null) return;

        int bracketColor = inMeleeReach
                ? 0xD4FF5252
                : (onTargetHitbox ? 0xB0F2C66D : 0x7098C6E8);

        int gap = onTargetHitbox ? 7 : 10;
        int arm = 3;

        context.fill(centerX - gap, centerY - gap, centerX - gap + arm, centerY - gap + 1, bracketColor);
        context.fill(centerX - gap, centerY - gap, centerX - gap + 1, centerY - gap + arm, bracketColor);

        context.fill(centerX + gap - arm + 1, centerY - gap, centerX + gap + 1, centerY - gap + 1, bracketColor);
        context.fill(centerX + gap, centerY - gap, centerX + gap + 1, centerY - gap + arm, bracketColor);

        context.fill(centerX - gap, centerY + gap, centerX - gap + arm, centerY + gap + 1, bracketColor);
        context.fill(centerX - gap, centerY + gap - arm + 1, centerX - gap + 1, centerY + gap + 1, bracketColor);

        context.fill(centerX + gap - arm + 1, centerY + gap, centerX + gap + 1, centerY + gap + 1, bracketColor);
        context.fill(centerX + gap, centerY + gap - arm + 1, centerX + gap + 1, centerY + gap + 1, bracketColor);

        Vec3d currPos = focusedPlayer.getEntityPos();
        Vec3d prevPos = lastPosMap.getOrDefault(focusedPlayer.getUuid(), currPos);
        lastPosMap.put(focusedPlayer.getUuid(), currPos);

        double vx = currPos.x - prevPos.x;
        double vz = currPos.z - prevPos.z;
        double speedSq = vx * vx + vz * vz;

        if (speedSq > 0.0004) {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client.player != null) {
                float yawRad = (float) Math.toRadians(client.player.getYaw());
                double rightX = -Math.cos(yawRad);
                double rightZ = -Math.sin(yawRad);
                double lateralSpeed = (vx * rightX + vz * rightZ);

                int leadOffsetX = (int) MathHelper.clamp(lateralSpeed * 38.0, -9.0, 9.0);
                if (Math.abs(leadOffsetX) >= 2) {
                    context.fill(centerX + leadOffsetX - 1, centerY + 13, centerX + leadOffsetX + 1, centerY + 15, 0xB8FF6B6B);
                }
            }
        }
    }
}
