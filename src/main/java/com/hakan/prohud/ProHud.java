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
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.projectile.ProjectileUtil;
import net.minecraft.item.ItemStack;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

public class ProHud implements ClientModInitializer {

    private static boolean enabled = true;
    private static KeyBinding toggleKey;

    private static PlayerEntity lastHitTarget = null;
    private static long lastHitTimeMs = 0L;
    private static final long TARGET_DISPLAY_DURATION_MS = 3500L;

    private static PlayerEntity aimFocusTarget = null;
    private static double aimFocusDistance = -1.0;
    private static boolean isDirectOnHitbox = false;

    private static final EquipmentSlot[] ARMOR_SLOTS = new EquipmentSlot[]{
            EquipmentSlot.HEAD,
            EquipmentSlot.CHEST,
            EquipmentSlot.LEGS,
            EquipmentSlot.FEET
    };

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
            if (world.isClient() && entity instanceof PlayerEntity targetPlayer && targetPlayer != player) {
                lastHitTarget = targetPlayer;
                lastHitTimeMs = System.currentTimeMillis();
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
                aimFocusTarget = null;
                isDirectOnHitbox = false;
                return;
            }

            updateAimFocus(client);

            if (lastHitTarget != null && (!lastHitTarget.isAlive() || lastHitTarget.isRemoved())) {
                lastHitTarget = null;
            }
        });

        HudRenderCallback.EVENT.register(this::renderHud);
    }

    private void updateAimFocus(MinecraftClient client) {
        PlayerEntity self = client.player;
        if (self == null) return;

        double maxScanRange = 6.0;
        Vec3d eyePos = self.getCameraPosVec(1.0f);
        Vec3d lookVec = self.getRotationVec(1.0f);
        Vec3d endVec = eyePos.add(lookVec.x * maxScanRange, lookVec.y * maxScanRange, lookVec.z * maxScanRange);
        Box searchBox = self.getBoundingBox().stretch(lookVec.multiply(maxScanRange)).expand(1.0);

        EntityHitResult hitResult = ProjectileUtil.raycast(
                self,
                eyePos,
                endVec,
                searchBox,
                e -> e instanceof PlayerEntity p && !p.isSpectator() && p.isAlive() && p != self,
                maxScanRange * maxScanRange
        );

        if (hitResult != null && hitResult.getEntity() instanceof PlayerEntity directTarget) {
            aimFocusTarget = directTarget;
            aimFocusDistance = eyePos.distanceTo(hitResult.getPos());
            isDirectOnHitbox = true;
            return;
        }

        isDirectOnHitbox = false;
        PlayerEntity bestNearTarget = null;
        double bestDot = 0.965;
        double bestDist = 7.0;

        for (PlayerEntity candidate : client.world.getPlayers()) {
            if (candidate == self || !candidate.isAlive() || candidate.isSpectator() || candidate.isInvisible()) {
                continue;
            }
            double dist = self.distanceTo(candidate);
            if (dist > 7.0) continue;

            Vec3d toCandidate = candidate.getBoundingBox().getCenter().subtract(eyePos).normalize();
            double dot = lookVec.dotProduct(toCandidate);
            if (dot > bestDot) {
                bestDot = dot;
                bestNearTarget = candidate;
                bestDist = dist;
            }
        }

        aimFocusTarget = bestNearTarget;
        aimFocusDistance = bestNearTarget != null ? bestDist : -1.0;
    }

    private void renderHud(DrawContext context, RenderTickCounter tickCounter) {
        if (!enabled) return;

        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || client.options.hudHidden) return;

        int screenW = context.getScaledWindowWidth();
        int screenH = context.getScaledWindowHeight();
        int centerX = screenW / 2;
        int centerY = screenH / 2;
        TextRenderer textRenderer = client.textRenderer;

        renderAimFocusReticle(context, textRenderer, centerX, centerY);

        long now = System.currentTimeMillis();
        if (lastHitTarget != null && (now - lastHitTimeMs) <= TARGET_DISPLAY_DURATION_MS && lastHitTarget.isAlive()) {
            float remainingRatio = 1.0f - ((float) (now - lastHitTimeMs) / (float) TARGET_DISPLAY_DURATION_MS);
            renderMiniTargetHud(context, textRenderer, lastHitTarget, centerX, centerY, remainingRatio);
        }
    }

    private void renderAimFocusReticle(DrawContext context, TextRenderer textRenderer, int centerX, int centerY) {
        if (aimFocusTarget == null) return;

        boolean inReach = aimFocusDistance > 0 && aimFocusDistance <= 3.05;

        int accentColor;
        if (isDirectOnHitbox && inReach) {
            accentColor = 0xCC4EE8B8;
        } else if (isDirectOnHitbox) {
            accentColor = 0xBBE8C84E;
        } else {
            accentColor = 0x7788C4E8;
        }

        int offset = isDirectOnHitbox ? 7 : 10;
        int len = 3;

        context.fill(centerX - offset, centerY - offset, centerX - offset + len, centerY - offset + 1, accentColor);
        context.fill(centerX - offset, centerY - offset, centerX - offset + 1, centerY - offset + len, accentColor);
        context.fill(centerX + offset - len + 1, centerY - offset, centerX + offset + 1, centerY - offset + 1, accentColor);
        context.fill(centerX + offset, centerY - offset, centerX + offset + 1, centerY - offset + len, accentColor);
        context.fill(centerX - offset, centerY + offset, centerX - offset + len, centerY + offset + 1, accentColor);
        context.fill(centerX - offset, centerY + offset - len + 1, centerX - offset + 1, centerY + offset + 1, accentColor);
        context.fill(centerX + offset - len + 1, centerY + offset, centerX + offset + 1, centerY + offset + 1, accentColor);
        context.fill(centerX + offset, centerY + offset - len + 1, centerX + offset + 1, centerY + offset + 1, accentColor);

        if (isDirectOnHitbox && inReach) {
            context.fill(centerX - 1, centerY - 1, centerX + 1, centerY + 1, 0xEE5CF2C2);
        }

        float hp = aimFocusTarget.getHealth() + aimFocusTarget.getAbsorptionAmount();
        String quickTag = aimFocusTarget.getName().getString() + " §7• " + formatHealthColor(hp) + String.format("%.1f❤", hp);
        int tagWidth = textRenderer.getWidth(quickTag);
        context.drawTextWithShadow(textRenderer, quickTag, centerX - (tagWidth / 2), centerY - 19, 0xFFE6ECF2);
    }

    private void renderMiniTargetHud(DrawContext context, TextRenderer textRenderer, PlayerEntity target, int centerX, int centerY, float remainingRatio) {
        int boxX = centerX + 14;
        int boxY = centerY + 12;
        int boxW = 94;
        int boxH = 30;

        context.fill(boxX, boxY, boxX + boxW, boxY + boxH, 0x8A12161C);
        context.fill(boxX, boxY, boxX + boxW, boxY + 1, 0x554EE8B8);

        String rawName = target.getName().getString();
        if (rawName.length() > 10) {
            rawName = rawName.substring(0, 10);
        }

        float health = target.getHealth();
        float maxHealth = Math.max(1.0f, target.getMaxHealth());
        float absorption = target.getAbsorptionAmount();
        float totalHp = health + absorption;

        String hpText = formatHealthColor(totalHp) + String.format("%.1f", totalHp);
        context.drawTextWithShadow(textRenderer, rawName, boxX + 4, boxY + 3, 0xFFEAEFF5);

        int hpW = textRenderer.getWidth(hpText);
        context.drawTextWithShadow(textRenderer, hpText, boxX + boxW - hpW - 4, boxY + 3, 0xFFFFFFFF);

        int barX = boxX + 4;
        int barY = boxY + 13;
        int barW = boxW - 8;
        float hpPercent = MathHelper.clamp(health / maxHealth, 0.0f, 1.0f);
        int filledW = Math.round(barW * hpPercent);

        context.fill(barX, barY, barX + barW, barY + 2, 0x552A323D);
        int barColor = hpPercent > 0.5f ? 0xCC4EE8B8 : (hpPercent > 0.25f ? 0xCCE8C84E : 0xCCE85D5D);
        context.fill(barX, barY, barX + filledW, barY + 2, barColor);

        int armorStartX = boxX + 4;
        int armorY = boxY + 17;
        int renderedCount = 0;

        for (EquipmentSlot slot : ARMOR_SLOTS) {
            ItemStack stack = target.getEquippedStack(slot);
            if (!stack.isEmpty()) {
                context.getMatrices().pushMatrix();
                context.getMatrices().translate(armorStartX + (renderedCount * 11), armorY);
                context.getMatrices().scale(0.55f, 0.55f);
                context.drawItem(stack, 0, 0);
                context.getMatrices().popMatrix();
                renderedCount++;
            }
        }

        if (renderedCount == 0) {
            context.drawTextWithShadow(textRenderer, "§7Zirhsiz", armorStartX, armorY + 1, 0xAA9AA5B1);
        }

        int timerW = Math.round(boxW * MathHelper.clamp(remainingRatio, 0.0f, 1.0f));
        context.fill(boxX, boxY + boxH - 1, boxX + timerW, boxY + boxH, 0x774EE8B8);
    }

    private String formatHealthColor(float hp) {
        if (hp > 14.0f) return "§a";
        if (hp > 7.0f) return "§e";
        return "§c";
    }
}
