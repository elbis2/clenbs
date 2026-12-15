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
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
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
    private static boolean smartAimEnabled = true;

    private static KeyBinding toggleHudKey;
    private static KeyBinding toggleAimKey;
    private static KeyBinding zoomKey;

    private static final Map<UUID, Float> smoothedHealthMap = new HashMap<>();
    private static long lastAttackTimeMs = 0L;
    private static final long HIT_CONFIRM_MS = 220L;

    private static float currentZoomFactor = 1.0f;

    // Akilli hedef hafizasi
    private static PlayerEntity lockedTarget = null;
    private static long lastTargetSeenMs = 0L;
    private static final long TARGET_HOLD_MS = 650L;

    private static double targetDistance = -1.0;
    private static boolean onTargetHitbox = false;

    // Kullanicinin bilerek fareyi baska yone cevirip cevirmedigini anlamak icin son aci kaydi
    private static float lastKnownYaw = 0.0f;
    private static float lastKnownPitch = 0.0f;
    private static long manualOverrideCooldownMs = 0L;

    @Override
    public void onInitializeClient() {
        KeyBinding.Category prohudCategory = KeyBinding.Category.create(Identifier.of("prohud", "main"));

        toggleHudKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.prohud.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_H,
                prohudCategory
        ));

        toggleAimKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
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
                lockedTarget = target;
                lastTargetSeenMs = System.currentTimeMillis();
                manualOverrideCooldownMs = 0L;
            }
            return ActionResult.PASS;
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            // Sohbet, trade, sandik veya envanter aciksa tamamen dur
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

            while (toggleAimKey.wasPressed()) {
                smartAimEnabled = !smartAimEnabled;
                if (client.player != null) {
                    client.player.sendMessage(
                            Text.literal(smartAimEnabled ? "§a[Akilli Aim] Acik" : "§e[Akilli Aim] Kapali"),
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

    // Oyuncunun elinde ag, TNT, blok, iksir, inci veya yemek varsa serbest hareket etmesine izin ver
    private boolean isHoldingFreeActionItem(PlayerEntity self) {
        ItemStack main = self.getMainHandStack();
        ItemStack off = self.getOffHandStack();
        return isFreeItem(main) || isFreeItem(off);
    }

    private boolean isFreeItem(ItemStack stack) {
        if (stack.isEmpty()) return false;
        Item item = stack.getItem();
        if (item instanceof BlockItem) return true; // Cobweb, TNT, bloklar dahil
        return item == Items.COBWEB
                || item == Items.TNT
                || item == Items.WATER_BUCKET
                || item == Items.LAVA_BUCKET
                || item == Items.ENDER_PEARL
                || item == Items.GOLDEN_APPLE
                || item == Items.ENCHANTED_GOLDEN_APPLE
                || item == Items.POTION
                || item == Items.SPLASH_POTION
                || item == Items.LINGERING_POTION
                || item == Items.BOW
                || item == Items.CROSSBOW
                || item == Items.WIND_CHARGE;
    }

    private void selectBestTarget(MinecraftClient client) {
        PlayerEntity self = client.player;
        if (self == null || client.world == null) return;

        long now = System.currentTimeMillis();
        double maxScan = 6.0;
        Vec3d eyePos = self.getCameraPosVec(1.0f);
        Vec3d lookVec = self.getRotationVec(1.0f);
        Vec3d endVec = eyePos.add(lookVec.x * maxScan, lookVec.y * maxScan, lookVec.z * maxScan);
        Box searchBox = self.getBoundingBox().stretch(lookVec.multiply(maxScan)).expand(1.0);

        // 1. Dogrudan hitbox ustundeki rakip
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

        // 2. Kilitli hedefi takip et (rakip ziplasa veya yanindan gecse bile hemen birakmaz)
        if (lockedTarget != null) {
            boolean valid = lockedTarget.isAlive()
                    && !lockedTarget.isRemoved()
                    && !lockedTarget.isSpectator()
                    && !lockedTarget.isInvisible()
                    && self.distanceTo(lockedTarget) <= 6.0
                    && self.canSee(lockedTarget);

            if (valid) {
                Vec3d dir = lockedTarget.getBoundingBox().getCenter().subtract(eyePos).normalize();
                double dot = lookVec.dotProduct(dir);
                if (dot > 0.88 && (now - lastTargetSeenMs) <= TARGET_HOLD_MS) {
                    targetDistance = self.distanceTo(lockedTarget);
                    return;
                }
            }
        }

        // 3. Yeni en uygun hedefi sec
        PlayerEntity best = null;
        double bestScore = -1.0;
        double bestDist = -1.0;

        for (PlayerEntity p : client.world.getPlayers()) {
            if (p == self || !p.isAlive() || p.isSpectator() || p.isInvisible()) continue;
            double dist = self.distanceTo(p);
            if (dist > 5.8 || !self.canSee(p)) continue;

            Vec3d center = p.getBoundingBox().getCenter();
            Vec3d dir = center.subtract(eyePos).normalize();
            double dot = lookVec.dotProduct(dir);

            if (dot > 0.93) {
                double angleScore = (dot - 0.93) / (1.0 - 0.93);
                double distScore = 1.0 - (dist / 5.8);
                double totalScore = angleScore * 0.75 + distScore * 0.25;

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

    private void applyStrongFlexibleAim(MinecraftClient client, float tickDelta) {
        PlayerEntity self = client.player;
        if (self == null) return;

        long now = System.currentTimeMillis();
        float currentYaw = self.getYaw();
        float currentPitch = self.getPitch();

        // Kullanicinin fareyle yaptigi ani ve bilincli donusu algila (kacis veya blok koyma icin)
        float userDeltaYaw = Math.abs(MathHelper.wrapDegrees(currentYaw - lastKnownYaw));
        float userDeltaPitch = Math.abs(MathHelper.wrapDegrees(currentPitch - lastKnownPitch));
        if (userDeltaYaw > 9.5f || userDeltaPitch > 8.0f) {
            manualOverrideCooldownMs = now + 260L;
        }

        if (!enabled || !smartAimEnabled || client.currentScreen != null || now < manualOverrideCooldownMs) {
            lastKnownYaw = currentYaw;
            lastKnownPitch = currentPitch;
            return;
        }

        // Elinde ag, TNT, blok, iksir veya elma varsa aim tamamen serbest
        if (isHoldingFreeActionItem(self) || lockedTarget == null || !lockedTarget.isAlive()) {
            lastKnownYaw = currentYaw;
            lastKnownPitch = currentPitch;
            return;
        }

        if (targetDistance <= 0.3 || targetDistance > 5.2) {
            lastKnownYaw = currentYaw;
            lastKnownPitch = currentPitch;
            return;
        }

        Vec3d eyePos = self.getCameraPosVec(tickDelta);

        // Rakibin hareket hizini da hesaba katan akici hedef noktasi (strafe atan rakipleri kacirmaz)
        double velX = lockedTarget.getX() - lockedTarget.lastX;
        double velZ = lockedTarget.getZ() - lockedTarget.lastZ;
        double tx = MathHelper.lerp(tickDelta, lockedTarget.lastX, lockedTarget.getX()) + velX * 0.45;
        double ty = MathHelper.lerp(tickDelta, lockedTarget.lastY, lockedTarget.getY()) + lockedTarget.getStandingEyeHeight() * 0.68;
        double tz = MathHelper.lerp(tickDelta, lockedTarget.lastZ, lockedTarget.getZ()) + velZ * 0.45;

        double dx = tx - eyePos.x;
        double dy = ty - eyePos.y;
        double dz = tz - eyePos.z;
        double horizDist = Math.sqrt(dx * dx + dz * dz);
        if (horizDist < 0.001) {
            lastKnownYaw = currentYaw;
            lastKnownPitch = currentPitch;
            return;
        }

        float desiredYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float desiredPitch = (float) (-Math.toDegrees(Math.atan2(dy, horizDist)));

        float yawDiff = MathHelper.wrapDegrees(desiredYaw - currentYaw);
        float pitchDiff = MathHelper.wrapDegrees(desiredPitch - currentPitch);

        float absYaw = Math.abs(yawDiff);
        float absPitch = Math.abs(pitchDiff);

        // Genis aci siniri (26 derece): rakip yanindan hizla gecse bile yakalar
        if (absYaw > 26.0f || absPitch > 22.0f) {
            lastKnownYaw = currentYaw;
            lastKnownPitch = currentPitch;
            return;
        }

        // Guclu, keskin ama mikro-titreme yapmayan yumusak gecis
        float dt = MathHelper.clamp(tickDelta, 0.15f, 1.0f);
        float yawStrength = onTargetHitbox ? 0.14f : 0.24f;
        float pitchStrength = onTargetHitbox ? 0.10f : 0.18f;

        float nextYaw = currentYaw + yawDiff * MathHelper.clamp(yawStrength * dt, 0.04f, 0.32f);
        float nextPitch = MathHelper.clamp(
                currentPitch + pitchDiff * MathHelper.clamp(pitchStrength * dt, 0.03f, 0.25f),
                -90.0f,
                90.0f
        );

        self.setYaw(nextYaw);
        self.setPitch(nextPitch);

        lastKnownYaw = nextYaw;
        lastKnownPitch = nextPitch;
    }

    private void renderHud(DrawContext context, RenderTickCounter tickCounter) {
        if (!enabled) return;

        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || client.world == null || client.options.hudHidden) return;
        if (client.currentScreen != null) return;

        float tickDelta = tickCounter.getTickProgress(true);

        applyStrongFlexibleAim(client, tickDelta);

        int width = context.getScaledWindowWidth();
        int height = context.getScaledWindowHeight();
        int centerX = width / 2;
        int centerY = height / 2;
        TextRenderer textRenderer = client.textRenderer;

        renderSmallRedHealthAboveNames(context, textRenderer, client, width, height, tickDelta);
        renderCleanFocusIndicator(context, centerX, center
