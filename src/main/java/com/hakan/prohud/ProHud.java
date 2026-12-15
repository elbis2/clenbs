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
import net.minecraft.item.Items;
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
    private static boolean softMagnetEnabled = true;

    private static KeyBinding toggleHudKey;
    private static KeyBinding toggleMagnetKey;
    private static KeyBinding zoomKey;

    private static final Map<UUID, Float> smoothedHealthMap = new HashMap<>();
    private static long lastAttackTimeMs = 0L;
    private static final long HIT_CONFIRM_MS = 220L;

    private static float currentZoomFactor = 1.0f;

    // Akici hedef kilidi ve takip durumu
    private static PlayerEntity lockedTarget = null;
    private static long lastTargetSeenMs = 0L;
    private static final long TARGET_MEMORY_MS = 450L;

    private static double targetDistance = -1.0;
    private static boolean onTargetHitbox = false;

    @Override
    public void onInitializeClient() {
        KeyBinding.Category prohudCategory = KeyBinding.Category.create(Identifier.of("prohud", "main"));

        toggleHudKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.prohud.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_H,
                prohudCategory
        ));

        toggleMagnetKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.prohud.magnet",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_G,
                prohudCategory
        ));

        zoomKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.prohud.zoom",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_V,
                prohudCategory
        ));

        AttackEntityCallback.EVENT.register((player, world, hand, entity, hitResult) -> {
            if (world.isClient() && entity instanceof PlayerEntity target && target != player) {
                lastAttackTimeMs = System.currentTimeMillis();
                // Vurulan oyuncuya oncelikli yumusak kilit ver
                lockedTarget = target;
                lastTargetSeenMs = System.currentTimeMillis();
            }
            return ActionResult.PASS;
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            // Herhangi bir ekran aciksa (sohbet, trade, envanter, sandik, esc) hicbir sey yapma
            if (client.currentScreen != null) {
                lockedTarget = null;
                onTargetHitbox = false;
                currentZoomFactor = 1.0f;
                return;
            }

            while (toggleHudKey.wasPressed()) {
                enabled = !enabled;
                if (client.player != null) {
                    client.player.sendMessage(
                            Text.literal(enabled ? "§a[ProHUD] Acik" : "§c[ProHUD] Kapali"),
                            true
                    );
                }
            }

            while (toggleMagnetKey.wasPressed()) {
                softMagnetEnabled = !softMagnetEnabled;
                if (client.player != null) {
                    client.player.sendMessage(
                            Text.literal(softMagnetEnabled ? "§a[Esnek Odak] Acik" : "§e[Esnek Odak] Kapali"),
                            true
                    );
                }
            }

            if (client.player == null || client.world == null) {
                lockedTarget = null;
                onTargetHitbox = false;
                currentZoomFactor = 1.0f;
                return;
            }

            boolean zooming = zoomKey.isPressed();
            float desiredZoom = zooming ? 0.31f : 1.0f;
            currentZoomFactor = MathHelper.lerp(0.35f, currentZoomFactor, desiredZoom);

            if (!enabled) {
                lockedTarget = null;
                onTargetHitbox = false;
                return;
            }

            selectBestTarget(client);
        });

        HudRenderCallback.EVENT.register(this::renderHud);
    }

    private void selectBestTarget(MinecraftClient client) {
        PlayerEntity self = client.player;
        if (self == null || client.world == null) return;

        long now = System.currentTimeMillis();
        double maxScan = 5.5;
        Vec3d eyePos = self.getCameraPosVec(1.0f);
        Vec3d lookVec = self.getRotationVec(1.0f);
        Vec3d endVec = eyePos.add(lookVec.x * maxScan, lookVec.y * maxScan, lookVec.z * maxScan);
        Box searchBox = self.getBoundingBox().stretch(lookVec.multiply(maxScan)).expand(1.0);

        // 1. Dogrudan hitbox ustundeki oyuncu
        EntityHitResult hitResult = ProjectileUtil.raycast(
                self,
                eyePos,
                endVec,
                searchBox,
                e -> e instanceof PlayerEntity p && !p.isSpectator() && p.isAlive() && p != self,
                maxScan * maxScan
        );

        if (hitResult != null && hitResult.getEntity() instanceof PlayerEntity direct) {
            lockedTarget = direct;
            lastTargetSeenMs = now;
            targetDistance = eyePos.distanceTo(hitResult.getPos());
            onTargetHitbox = true;
            return;
        }

        onTargetHitbox = false;

        // 2. Mevcut kilitli hedef hala gecerli ve yakin mi? (Kalabalikta hedef atlamasini onler)
        if (lockedTarget != null) {
            boolean valid = lockedTarget.isAlive()
                    && !lockedTarget.isRemoved()
                    && !lockedTarget.isSpectator()
                    && !lockedTarget.isInvisible()
                    && self.distanceTo(lockedTarget) <= 5.5
                    && self.canSee(lockedTarget);

            if (valid) {
                Vec3d dir = lockedTarget.getBoundingBox().getCenter().subtract(eyePos).normalize();
                double dot = lookVec.dotProduct(dir);
                if (dot > 0.94 && (now - lastTargetSeenMs) <= TARGET_MEMORY_MS) {
                    targetDistance = self.distanceTo(lockedTarget);
                    return;
                }
            }
        }

        // 3. Yeni en uygun hedefi sec (hem aciya hem mesafeye gore dengeli skor)
        PlayerEntity best = null;
        double bestScore = -1.0;
        double bestDist = -1.0;

        for (PlayerEntity p : client.world.getPlayers()) {
            if (p == self || !p.isAlive() || p.isSpectator() || p.isInvisible()) continue;
            double dist = self.distanceTo(p);
            if (dist > 5.2 || !self.canSee(p)) continue;

            Vec3d center = p.getBoundingBox().getCenter();
            Vec3d dir = center.subtract(eyePos).normalize();
            double dot = lookVec.dotProduct(dir);

            if (dot > 0.962) {
                double angleScore = (dot - 0.962) / (1.0 - 0.962);
                double distScore = 1.0 - (dist / 5.2);
                double totalScore = angleScore * 0.72 + distScore * 0.28;

                if (totalScore > bestScore) {
                    bestScore = totalScore;
                    best = p;
                    bestDist = dist;
                }
            }
        }

        lockedTarget = best;
        targetDistance = bestDist;
        if (best != null) {
            lastTargetSeenMs = now;
        }
    }

    // Her karede (FPS hizinda) puruzsuz, miknatis gibi ama esnek aim yumusatmasi
    private void applySmoothFrameAim(MinecraftClient client, float tickDelta) {
        if (!enabled || !softMagnetEnabled || client.currentScreen != null) return;

        PlayerEntity self = client.player;
        if (self == null || lockedTarget == null || !lockedTarget.isAlive()) return;

        // Orumcek agi veya TNT tutarken aim cekmesini tamamen durdur
        boolean holdingUtility =
                self.getMainHandStack().isOf(Items.COBWEB) ||
                self.getMainHandStack().isOf(Items.TNT) ||
                self.getOffHandStack().isOf(Items.COBWEB) ||
                self.getOffHandStack().isOf(Items.TNT);
        if (holdingUtility) return;

        if (targetDistance <= 0.35 || targetDistance > 4.6) return;

        Vec3d eyePos = self.getCameraPosVec(tickDelta);
        // Hedefin akici (interpolated) govde-ust merkez noktasi
        double tx = MathHelper.lerp(tickDelta, lockedTarget.lastX, lockedTarget.getX());
        double ty = MathHelper.lerp(tickDelta, lockedTarget.lastY, lockedTarget.getY()) + lockedTarget.getStandingEyeHeight() * 0.72;
        double tz = MathHelper.lerp(tickDelta, lockedTarget.lastZ, lockedTarget.getZ());

        double dx = tx - eyePos.x;
        double dy = ty - eyePos.y;
        double dz = tz - eyePos.z;
        double horizDist = Math.sqrt(dx * dx + dz * dz);
        if (horizDist < 0.001) return;

        float desiredYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float desiredPitch = (float) (-Math.toDegrees(Math.atan2(dy, horizDist)));

        float yawDiff = MathHelper.wrapDegrees(desiredYaw - self.getYaw());
        float pitchDiff = MathHelper.wrapDegrees(desiredPitch - self.getPitch());

        float absYaw = Math.abs(yawDiff);
        float absPitch = Math.abs(pitchDiff);

        // Cok genis acilarda veya tam merkeze oturmusken gereksiz titreme yapma
        if (absYaw > 16.0f || absPitch > 14.0f) return;
        if (absYaw < 0.25f && absPitch < 0.25f) return;

        // Aciya gore dogal ease-in: kenardayken biraz daha destekli, merkeze yaklastikca cok yumusak
        float angleFactor = MathHelper.clamp(absYaw / 16.0f, 0.25f, 1.0f);
        float baseSpeed = onTargetHitbox ? 0.022f : 0.048f;
        float frameStep = MathHelper.clamp(baseSpeed * angleFactor * Math.max(0.25f, tickDelta), 0.005f, 0.09f);

        self.setYaw(self.getYaw() + yawDiff * frameStep);
        self.setPitch(MathHelper.clamp(self.getPitch() + pitchDiff * (frameStep * 0.70f), -90.0f, 90.0f));
    }

    private void renderHud(DrawContext context, RenderTickCounter tickCounter) {
        if (!enabled) return;

        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || client.world == null || client.options.hudHidden) return;
        if (client.currentScreen != null) return;

        float tickDelta = tickCounter.getTickProgress(true);

        // Frame bazli puruzsuz aim uygulamasi
        applySmoothFrameAim(client, tickDelta);

        int width = context.getScaledWindowWidth();
        int height = context.getScaledWindowHeight();
        int centerX = width / 2;
        int centerY = height / 2;
        TextRenderer textRenderer = client.textRenderer;

        renderSmallRedHealthAboveNames(context, textRenderer, client, width, height, tickDelta);
        renderCleanFocusIndicator(context, centerX, centerY);

        if (currentZoomFactor < 0.92f) {
            String zoomTag = "§cZOOM";
            int zw = textRenderer.getWidth(zoomTag);
            context.drawTextWithShadow(textRenderer, zoomTag, centerX - (zw / 2), centerY + 18, 0xFFFF5555);
        }
    }

    private void renderSmallRedHealthAboveNames(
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

        double baseFov = client.options.getFov().getValue() * currentZoomFactor;
        double fovRad = Math.toRadians(MathHelper.clamp(baseFov, 15.0, 130.0));
        double tanHalfFov = Math.tan(fovRad * 0.5);
        double aspect = (double) screenW / Math.max(1.0, screenH);

        for (PlayerEntity player : client.world.getPlayers()) {
            if (player == self || !player.isAlive() || player.isSpectator() || player.isInvisible()) {
                continue;
            }

            double dist = self.distanceTo(player);
            if (dist > 42.0) continue;

            double ix = MathHelper.lerp(tickDelta, player.lastX, player.getX());
            double iy = MathHelper.lerp(tickDelta, player.lastY, player.getY()) + player.getHeight() + 0.78;
            double iz = MathHelper.lerp(tickDelta, player.lastZ, player.getZ());

            Vec3d rel = new Vec3d(ix - camPos.x, iy - camPos.y, iz - camPos.z);
            double zCam = rel.dotProduct(forward);
            if (zCam <= 0.2) continue;

            double xCam = rel.dotProduct(right);
            double yCam = rel.dotProduct(up);

            double ndcX = xCam / (zCam * tanHalfFov * aspect);
            double ndcY = yCam / (zCam * tanHalfFov);

            int drawX = (int) ((ndcX * 0.5 + 0.5) * screenW);
            int drawY = (int) ((-ndcY * 0.5 + 0.5) * screenH);

            if (drawX < -30 || drawX > screenW + 30 || drawY < -20 || drawY > screenH + 20) {
                continue;
            }

            float realHp = Math.max(0.0f, player.getHealth() + player.getAbsorptionAmount());
            float prevSmooth = smoothedHealthMap.getOrDefault(player.getUuid(), realHp);
            float smoothHp = MathHelper.lerp(Math.min(1.0f, tickDelta * 0.35f), prevSmooth, realHp);
            smoothedHealthMap.put(player.getUuid(), smoothHp);

            String hpText = String.format("%.1f", smoothHp);
            int textW = textRenderer.getWidth(hpText);

            float smallScale = MathHelper.clamp((float) (0.76 - (dist * 0.006)), 0.58f, 0.78f);

            context.getMatrices().pushMatrix();
            context.getMatrices().translate(drawX, drawY);
            context.getMatrices().scale(smallScale, smallScale);

            context.drawTextWithShadow(textRenderer, hpText, -textW / 2, 0, 0xFFFF4A4A);

            context.getMatrices().popMatrix();
        }
    }

    private void renderCleanFocusIndicator(DrawContext context, int centerX, int centerY) {
        boolean hitRecent = (System.currentTimeMillis() - lastAttackTimeMs) <= HIT_CONFIRM_MS;
        if (hitRecent) {
            context.fill(centerX - 2, centerY - 2, centerX - 1, centerY - 1, 0xDDFF6B6B);
            context.fill(centerX + 2, centerY - 2, centerX + 3, centerY - 1, 0xDDFF6B6B);
            context.fill(centerX - 2, centerY + 2, centerX - 1, centerY + 3, 0xDDFF6B6B);
            context.fill(centerX + 2, centerY + 2, centerX + 3, centerY + 3, 0xDDFF6B6B);
        }

        if (lockedTarget == null) return;

        boolean inReach = targetDistance > 0.0 && targetDistance <= 3.05;
        int color = inReach ? 0xCCFF5252 : (onTargetHitbox ? 0x99F0C878 : 0x609CC4E4);
        int g = onTargetHitbox ? 6 : 9;

        context.fill(centerX - g, centerY - g, centerX - g + 2, centerY - g + 1, color);
        context.fill(centerX - g, centerY - g, centerX - g + 1, centerY - g + 2, color);

        context.fill(centerX + g - 1, centerY - g, centerX + g + 1, centerY - g + 1, color);
        context.fill(centerX + g, centerY - g, centerX + g + 1, centerY - g + 2, color);

        context.fill(centerX - g, centerY + g, centerX - g + 2, centerY + g + 1, color);
        context.fill(centerX - g, centerY + g - 1, centerX - g + 1, centerY + g + 1, color);

        context.fill(centerX + g - 1, centerY + g, centerX + g + 1, centerY + g + 1, color);
        context.fill(centerX + g, centerY + g - 1, centerX + g + 1, centerY + g + 1, color);
    }
}
