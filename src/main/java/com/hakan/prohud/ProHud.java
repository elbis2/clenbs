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

public class ProHud implements ClientModInitializer {

    private static boolean enabled = true;
    private static KeyBinding toggleKey;

    // Vurulan veya odaklanilan aktif hedef
    private static PlayerEntity activeTarget = null;
    private static long lastActiveTimeMs = 0L;
    private static final long ACTIVE_HOLD_MS = 3200L;

    private static double targetDistance = -1.0;
    private static boolean directOnHitbox = false;

    // Akici gecis icin yumusatilmis can degeri (yorgunken ani sicramalari onler)
    private static float smoothHp = -1.0f;

    @Override
    public void onInitializeClient() {
        KeyBinding.Category prohudCategory = KeyBinding.Category.create(Identifier.of("prohud", "main"));
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.prohud.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_H,
                prohudCategory
        ));

        // Rakibe vuruldugunda hedefi aninda kilitle ve sureyi yenile
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hitResult) -> {
            if (world.isClient() && entity instanceof PlayerEntity targetPlayer && targetPlayer != player) {
                activeTarget = targetPlayer;
                lastActiveTimeMs = System.currentTimeMillis();
            }
            return ActionResult.PASS;
        });

        // Her tick'te odak ve menzil bilgisini guncelle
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
                activeTarget = null;
                directOnHitbox = false;
                smoothHp = -1.0f;
                return;
            }

            updateFocusTarget(client);

            if (activeTarget != null && (!activeTarget.isAlive() || activeTarget.isRemoved())) {
                activeTarget = null;
            }
        });

        HudRenderCallback.EVENT.register(this::renderHud);
    }

    private void updateFocusTarget(MinecraftClient client) {
        PlayerEntity self = client.player;
        if (self == null) return;

        double maxRange = 6.0;
        Vec3d eyePos = self.getCameraPosVec(1.0f);
        Vec3d lookVec = self.getRotationVec(1.0f);
        Vec3d endVec = eyePos.add(lookVec.x * maxRange, lookVec.y * maxRange, lookVec.z * maxRange);
        Box searchBox = self.getBoundingBox().stretch(lookVec.multiply(maxRange)).expand(1.0);

        // 1. Crosshair dogrudan rakip hitbox'ina degiyor mu?
        EntityHitResult hitResult = ProjectileUtil.raycast(
                self,
                eyePos,
                endVec,
                searchBox,
                e -> e instanceof PlayerEntity p && !p.isSpectator() && p.isAlive() && p != self,
                maxRange * maxRange
        );

        if (hitResult != null && hitResult.getEntity() instanceof PlayerEntity direct) {
            activeTarget = direct;
            targetDistance = eyePos.distanceTo(hitResult.getPos());
            directOnHitbox = true;
            lastActiveTimeMs = System.currentTimeMillis();
            return;
        }

        // 2. Tam merkezde degilse, yorgunken bile takibi kolaylastiran dar bakis konisindeki oyuncuyu bul
        directOnHitbox = false;
        PlayerEntity bestCandidate = null;
        double bestDot = 0.968;
        double bestDist = 7.0;

        for (PlayerEntity p : client.world.getPlayers()) {
            if (p == self || !p.isAlive() || p.isSpectator() || p.isInvisible()) continue;
            double dist = self.distanceTo(p);
            if (dist > 7.0) continue;

            Vec3d toPlayer = p.getBoundingBox().getCenter().subtract(eyePos).normalize();
            double dot = lookVec.dotProduct(toPlayer);
            if (dot > bestDot) {
                bestDot = dot;
                bestCandidate = p;
                bestDist = dist;
            }
        }

        if (bestCandidate != null) {
            activeTarget = bestCandidate;
            targetDistance = bestDist;
            lastActiveTimeMs = System.currentTimeMillis();
        } else if (System.currentTimeMillis() - lastActiveTimeMs > ACTIVE_HOLD_MS) {
            activeTarget = null;
            targetDistance = -1.0;
        }
    }

    private void renderHud(DrawContext context, RenderTickCounter tickCounter) {
        if (!enabled) return;

        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || client.options.hudHidden) return;

        if (activeTarget == null || !activeTarget.isAlive()) {
            smoothHp = -1.0f;
            return;
        }

        long elapsed = System.currentTimeMillis() - lastActiveTimeMs;
        if (elapsed > ACTIVE_HOLD_MS) {
            activeTarget = null;
            smoothHp = -1.0f;
            return;
        }

        int screenW = context.getScaledWindowWidth();
        int screenH = context.getScaledWindowHeight();
        int centerX = screenW / 2;
        int centerY = screenH / 2;
        TextRenderer textRenderer = client.textRenderer;

        float tickDelta = tickCounter.getTickProgress(false);
        float actualHp = activeTarget.getHealth() + activeTarget.getAbsorptionAmount();
        if (smoothHp < 0.0f) {
            smoothHp = actualHp;
        } else {
            smoothHp = MathHelper.lerp(Math.min(1.0f, tickDelta * 0.35f), smoothHp, actualHp);
        }

        renderSmoothAimBrackets(context, centerX, centerY);
        renderTargetNameWithRedHealthAbove(context, textRenderer, activeTarget, smoothHp, centerX, centerY);
    }

    // Yorgunken bile odak ve vurus zamanlamasini netlestiren ince, goz yormayan parantezler
    private void renderSmoothAimBrackets(DrawContext context, int centerX, int centerY) {
        boolean inReach = targetDistance > 0.0 && targetDistance <= 3.05;

        int bracketColor;
        if (directOnHitbox && inReach) {
            bracketColor = 0xD8FF5A5A; // Vurus menzilinde yumusak kirmizi-mercan odak
        } else if (directOnHitbox) {
            bracketColor = 0xB8F0C475; // Hitbox ustunde ama menzil disinda yumusak altin
        } else {
            bracketColor = 0x789CC8E8; // Takip konisinde sakin buz mavisi
        }

        int offset = directOnHitbox ? 7 : 10;
        int len = 3;

        // Sol ust
        context.fill(centerX - offset, centerY - offset, centerX - offset + len, centerY - offset + 1, bracketColor);
        context.fill(centerX - offset, centerY - offset, centerX - offset + 1, centerY - offset + len, bracketColor);
        // Sag ust
        context.fill(centerX + offset - len + 1, centerY - offset, centerX + offset + 1, centerY - offset + 1, bracketColor);
        context.fill(centerX + offset, centerY - offset, centerX + offset + 1, centerY - offset + len, bracketColor);
        // Sol alt
        context.fill(centerX - offset, centerY + offset, centerX - offset + len, centerY + offset + 1, bracketColor);
        context.fill(centerX - offset, centerY + offset - len + 1, centerX - offset + 1, centerY + offset + 1, bracketColor);
        // Sag alt
        context.fill(centerX + offset - len + 1, centerY + offset, centerX + offset + 1, centerY + offset + 1, bracketColor);
        context.fill(centerX + offset, centerY + offset - len + 1, centerX + offset + 1, centerY + offset + 1, bracketColor);

        if (directOnHitbox && inReach) {
            context.fill(centerX - 1, centerY - 1, centerX + 1, centerY + 1, 0xF0FF4D4D);
        }
    }

    // Rakibin canini isminin hemen ustunde KIRMIZI yazıyla gosterir (armor yok, sade ve net)
    private void renderTargetNameWithRedHealthAbove(
            DrawContext context,
            TextRenderer textRenderer,
            PlayerEntity target,
            float hpValue,
            int centerX,
            int centerY
    ) {
        String name = target.getName().getString();
        if (name.length() > 14) {
            name = name.substring(0, 14);
        }

        String redHpText = String.format("%.1f ♥", Math.max(0.0f, hpValue));

        int panelW = Math.max(textRenderer.getWidth(name), textRenderer.getWidth(redHpText)) + 12;
        int panelH = 22;
        int boxX = centerX - (panelW / 2);
        int boxY = centerY - 38;

        // Göz yormayan koyu yarı saydam zemin
        context.fill(boxX, boxY, boxX + panelW, boxY + panelH, 0x88101318);
        context.fill(boxX, boxY, boxX + panelW, boxY + 1, 0x88FF4D4D);

        // Üst satır: KIRMIZI can yazısı (ismin üstünde)
        int hpW = textRenderer.getWidth(redHpText);
        context.drawTextWithShadow(textRenderer, redHpText, centerX - (hpW / 2), boxY + 2, 0xFFFF4D4D);

        // Alt satır: Oyuncu adı
        int nameW = textRenderer.getWidth(name);
        context.drawTextWithShadow(textRenderer, name, centerX - (nameW / 2), boxY + 12, 0xFFF2F5F8);
    }
}
