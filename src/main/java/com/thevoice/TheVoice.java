package com.thevoice;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class TheVoice implements ModInitializer {
    static final ResourceKey<Enchantment> VOICE = ResourceKey.create(Registries.ENCHANTMENT,
            Identifier.fromNamespaceAndPath("thevoice", "the_voice"));
    static final double RANGE = 16;
    static final Set<UUID> HOLDERS = ConcurrentHashMap.newKeySet();
    static volatile MinecraftServer server;

    private record Order(String action, UUID master, int ticksLeft) {}
    private static final Map<LivingEntity, Order> ORDERS = new HashMap<>();

    @Override
    public void onInitialize() {
        ServerTickEvents.END_SERVER_TICK.register(s -> {
            server = s;
            HOLDERS.clear();
            for (ServerPlayer p : s.getPlayerList().getPlayers()) {
                if (isVoice(p.getMainHandItem()) || isVoice(p.getOffhandItem())) HOLDERS.add(p.getUUID());
            }
            tickOrders(s);
            tickTyping(s);
        });
    }

    static boolean isVoice(ItemStack stack) {
        return stack.is(Items.CLOSED_EYEBLOSSOM)
                && stack.getEnchantments().keySet().stream().anyMatch(e -> e.is(VOICE));
    }

    /** Say one of these names to give that effect. */
    private static final Map<String, net.minecraft.core.Holder<net.minecraft.world.effect.MobEffect>> EFFECTS = Map.ofEntries(
            Map.entry("poison", MobEffects.POISON),
            Map.entry("wither", MobEffects.WITHER),
            Map.entry("weakness", MobEffects.WEAKNESS),
            Map.entry("strength", MobEffects.STRENGTH),
            Map.entry("regeneration", MobEffects.REGENERATION),
            Map.entry("blindness", MobEffects.BLINDNESS),
            Map.entry("nausea", MobEffects.NAUSEA),
            Map.entry("darkness", MobEffects.DARKNESS),
            Map.entry("invisibility", MobEffects.INVISIBILITY),
            Map.entry("glowing", MobEffects.GLOWING),
            Map.entry("hunger", MobEffects.HUNGER),
            Map.entry("resistance", MobEffects.RESISTANCE),
            Map.entry("absorption", MobEffects.ABSORPTION),
            Map.entry("fatigue", MobEffects.MINING_FATIGUE));

    private record Typing(String text, int tick) {}
    private static final Map<UUID, Typing> TYPING = new HashMap<>();

    /** Shows one more letter above the hotbar every 2 ticks. */
    private static void tickTyping(MinecraftServer s) {
        var it = TYPING.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            Typing typing = entry.getValue();
            ServerPlayer player = s.getPlayerList().getPlayer(entry.getKey());
            int letters = typing.tick() / 2 + 1;
            if (player == null || letters > typing.text().length()) {
                it.remove();
                continue;
            }
            if (typing.tick() % 2 == 0) {
                String cursor = letters < typing.text().length() ? "_" : "";
                player.displayClientMessage(Component.literal(typing.text().substring(0, letters) + cursor), true);
            }
            entry.setValue(new Typing(typing.text(), typing.tick() + 1));
        }
    }

    /** Runs on the server thread. */
    static void command(UUID speakerId, String text) {
        ServerPlayer master = server.getPlayerList().getPlayer(speakerId);
        if (master == null || !HOLDERS.contains(speakerId)) return;

        String action = null;
        for (String word : text.split(" ")) {
            action = switch (word) {
                case "stop", "freeze" -> "stop";
                case "come", "follow" -> "come";
                case "leave", "run" -> "leave";
                case "jump", "fly", "sleep", "drop", "look", "attack", "free", "burn", "faster", "damage", "swing" -> word;
                case "slow", "slower" -> "slow";
                default -> EFFECTS.containsKey(word) ? word : null;
            };
            if (action != null) break;
        }
        if (action == null) return;
        TYPING.put(speakerId, new Typing("The Voice: " + action.toUpperCase(Locale.ROOT), 0));

        ServerLevel level = (ServerLevel) master.level();
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class,
                master.getBoundingBox().inflate(RANGE), e -> e != master && e.isAlive() && !e.isSpectator())) {
            ORDERS.remove(e);
            if (e instanceof Mob mob) {
                mob.setTarget(null);
                mob.getNavigation().stop();
            }
            switch (action) {
                case "free" -> {
                    e.removeEffect(MobEffects.SLOWNESS);
                    e.removeEffect(MobEffects.BLINDNESS);
                    e.removeEffect(MobEffects.LEVITATION);
                    e.removeEffect(MobEffects.SPEED);
                    e.clearFire();
                    EFFECTS.values().forEach(e::removeEffect);
                }
                case "jump" -> push(e, new Vec3(0, 0.7, 0));
                case "fly" -> effect(e, new MobEffectInstance(MobEffects.LEVITATION, 60, 1));
                case "drop" -> drop(level, e);
                case "sleep" -> {
                    effect(e, new MobEffectInstance(MobEffects.BLINDNESS, 160));
                    ORDERS.put(e, new Order("stop", speakerId, 160));
                }
                case "burn" -> e.igniteForSeconds(4);
                case "faster" -> effect(e, new MobEffectInstance(MobEffects.SPEED, 200, 2));
                case "slow" -> effect(e, new MobEffectInstance(MobEffects.SLOWNESS, 200, 2));
                case "poison", "wither", "weakness", "strength", "regeneration", "blindness", "nausea",
                        "darkness", "invisibility", "glowing", "hunger", "resistance", "absorption", "fatigue" ->
                        effect(e, new MobEffectInstance(EFFECTS.get(action), 200, 1)); // 10 seconds, level II
                default -> ORDERS.put(e, new Order(action, speakerId, 160));
            }
        }
    }

    private static void effect(LivingEntity e, MobEffectInstance effect) {
        e.addEffect(effect);
    }

    private static void push(LivingEntity e, Vec3 velocity) {
        e.setDeltaMovement(velocity);
        e.hurtMarked = true; // sends the new velocity to players
    }

    private static void drop(ServerLevel level, LivingEntity e) {
        ItemStack held = e.getMainHandItem();
        if (held.isEmpty()) return;
        ItemEntity item = e.spawnAtLocation(level, held.copy());
        if (item == null) return;
        item.setPickUpDelay(60);
        e.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
    }

    private static void tickOrders(MinecraftServer s) {
        var it = ORDERS.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            LivingEntity e = entry.getKey();
            Order o = entry.getValue();
            ServerPlayer master = s.getPlayerList().getPlayer(o.master());
            if (o.ticksLeft() <= 0 || !e.isAlive() || e.isRemoved()
                    || master == null || master.level() != e.level()) {
                it.remove();
                continue;
            }
            entry.setValue(new Order(o.action(), o.master(), o.ticksLeft() - 1));
            Vec3 toMaster = master.position().subtract(e.position());
            Vec3 dir = new Vec3(toMaster.x, 0, toMaster.z).normalize();

            switch (o.action()) {
                case "stop" -> {
                    effect(e, new MobEffectInstance(MobEffects.SLOWNESS, 10, 10));
                    if (e instanceof Mob mob) mob.getNavigation().stop();
                }
                case "come", "leave" -> {
                    boolean come = o.action().equals("come");
                    if (come && toMaster.length() < 3) break;
                    Vec3 heading = come ? dir : dir.scale(-1);
                    if (e instanceof Mob mob) {
                        Vec3 goal = come ? master.position() : e.position().add(heading.scale(10));
                        mob.getNavigation().moveTo(goal.x, goal.y, goal.z, 1.3);
                    } else if (e.tickCount % 3 == 0) {
                        push(e, heading.scale(0.35).add(0, e.getDeltaMovement().y, 0));
                    }
                }
                case "look" -> e.lookAt(EntityAnchorArgument.Anchor.EYES, master.getEyePosition());
                case "attack" -> {
                    if (e instanceof Mob mob && (mob.getTarget() == null || !mob.getTarget().isAlive())) {
                        e.level().getEntitiesOfClass(LivingEntity.class, e.getBoundingBox().inflate(RANGE),
                                        t -> t != e && t != master && t.isAlive())
                                .stream().min(Comparator.comparingDouble(e::distanceToSqr))
                                .ifPresent(mob::setTarget);
                    }
                }
                case "damage" -> {
                    e.invulnerableTime = 0; // lets the damage land every tick
                    e.hurtServer((ServerLevel) e.level(), e.damageSources().magic(), 6.0f); // 3 hearts
                }
                case "swing" -> {
                    if (e.tickCount % 8 == 0) e.swing(InteractionHand.MAIN_HAND, true);
                }
                default -> {}
            }
        }
    }
}
