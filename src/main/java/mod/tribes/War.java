package mod.tribes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.core.registries.Registries;

public class War {
    static final Map<UUID, List<War>> ACTIVE = new HashMap<>();
    final List<String> tribes = new ArrayList<>();
    final List<Mob> army = new ArrayList<>();
    int wave = 0;
    long next;
    static final long GAP = 48000L; // 2 days
    static final int LAST_WAVE = 5;

    static long now(ServerPlayer p) {
        return p.getServer().overworld().getDayTime();
    }

    static void store(ServerPlayer p) {
        String key = "war." + p.getUUID();
        StringBuilder b = new StringBuilder();
        for (War w : ACTIVE.getOrDefault(p.getUUID(), List.of())) {
            b.append(String.join(",", w.tribes)).append(':')
                    .append(w.army.isEmpty() ? w.wave : w.wave - 1).append(':')
                    .append(w.army.isEmpty() ? w.next : 0L).append(';');
        }
        Tribes.grudges.setProperty(key, b.toString());
        Tribes.save(p.getServer());
    }

    static void restore(ServerPlayer p) {
        List<War> wars = new ArrayList<>();
        for (String part : Tribes.grudges.getProperty("war." + p.getUUID(), "").split(";")) {
            if (part.isEmpty()) continue;
            String[] f = part.split(":");
            War w = new War();
            w.tribes.addAll(List.of(f[0].split(",")));
            w.wave = Integer.parseInt(f[1]);
            w.next = Long.parseLong(f[2]);
            wars.add(w);
        }
        ACTIVE.put(p.getUUID(), wars);
    }

    /** Shows the player's current wars, so they know why no new war message appears. */
    static void describe(ServerPlayer p) {
        if (!ACTIVE.containsKey(p.getUUID())) restore(p);
        List<War> wars = ACTIVE.get(p.getUUID());
        if (wars.isEmpty()) {
            say(p, "No wars right now.");
            return;
        }
        for (War w : wars) {
            long left = Math.max(0, w.next - now(p));
            String when = w.army.isEmpty() ? "next attack in " + (left / 24000) + " days " + (left % 24000 / 1000) + " hours"
                    : "army is attacking now";
            say(p, "War with " + String.join(" and ", w.tribes) + ": wave " + w.wave + "/" + LAST_WAVE + ", " + when);
        }
    }

    static void declare(ServerPlayer p, String tribe) {
        if (!ACTIVE.containsKey(p.getUUID())) restore(p);
        List<War> wars = ACTIVE.get(p.getUUID());
        for (War w : wars) {
            if (w.tribes.contains(tribe)) {
                say(p, "You are already at war with the " + tribe + " tribe. Type /tribes to see when they attack.");
                return;
            }
        }
        if (!wars.isEmpty() && p.getRandom().nextBoolean()) {
            War ally = wars.get(0);
            ally.tribes.add(tribe);
            say(p, "ALLIANCE! The " + String.join(" and ", ally.tribes) + " tribes merge their armies!");
            store(p);
            return;
        }
        War w = new War();
        w.tribes.add(tribe);
        w.next = now(p) + GAP;
        wars.add(w);
        say(p, "WAR! The " + tribe + " tribe will attack in 2 days. Build your defences!");
        store(p);
    }

    static void say(ServerPlayer p, String text) {
        p.sendSystemMessage(Component.literal(text));
    }

    static void tick(ServerPlayer p) {
        if (!ACTIVE.containsKey(p.getUUID())) restore(p);
        List<War> wars = ACTIVE.get(p.getUUID());
        if (wars.isEmpty()) return;
        if (!p.isAlive()) {
            say(p, "The tribes have won. The war is over.");
            wars.clear();
            store(p);
            return;
        }
        boolean ended = wars.removeIf(w -> w.update(p));
        if (ended) store(p);
    }

    boolean update(ServerPlayer p) {
        if (army.isEmpty()) {
            if (now(p) >= next) {
                attack(p);
                store(p);
            }
            return false;
        }
        long alive = army.stream().filter(m -> !m.isRemoved() && m.isAlive()).count();
        boolean escaped = army.stream().anyMatch(m -> m.getRemovalReason() == Entity.RemovalReason.UNLOADED_TO_CHUNK
                || m.getRemovalReason() == Entity.RemovalReason.UNLOADED_WITH_PLAYER);
        if (escaped || alive == 0) {
            if (escaped) {
                army.forEach(m -> {
                    if (!m.isRemoved()) m.discard();
                });
                wave--;
            } else if (wave >= LAST_WAVE) {
                say(p, "You beat every army. The tribe gives up!");
                for (String t : tribes) Tribes.grudges.setProperty(t + "." + p.getUUID(), "0");
                return true;
            }
            army.clear();
            next = now(p) + GAP;
            say(p, escaped ? "The army retreats. It will return in 2 days." : "Army defeated! A bigger one comes in 2 days.");
            store(p);
            return false;
        }
        for (int i = 0; i < army.size(); i++) {
            Mob m = army.get(i);
            if (!m.isAlive()) continue;
            boolean chief = i == 0;
            if (!chief && m.getHealth() < m.getMaxHealth() * 0.3f) {
                // Wounded soldiers run away from the player
                m.setTarget(null);
                m.getNavigation().moveTo(2 * m.getX() - p.getX(), m.getY(), 2 * m.getZ() - p.getZ(), 1.2);
                continue;
            }
            if (chief && alive > army.size() / 2 && m.distanceTo(p) > 8.0f) {
                m.setTarget(null);
                continue;
            }
            m.setTarget(p);
        }
        return false;
    }

    static void armour(ServerLevel level, Mob mob) {
        ItemStack chest = new ItemStack(Items.DIAMOND_CHESTPLATE);
        chest.enchant(level.registryAccess().registryOrThrow(Registries.ENCHANTMENT)
                .getHolderOrThrow(Enchantments.PROTECTION), 2);
        ItemStack[] set = {new ItemStack(Items.IRON_HELMET), chest, new ItemStack(Items.IRON_LEGGINGS),
                new ItemStack(Items.IRON_BOOTS)};
        EquipmentSlot[] slots = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
        for (int i = 0; i < 4; i++) {
            mob.setItemSlot(slots[i], set[i]);
            mob.setDropChance(slots[i], 0.0f);
        }
    }

    void attack(ServerPlayer p) {
        wave++;
        army.clear();
        ServerLevel level = p.serverLevel();
        int size = Math.min(40, 4 + wave * 4);
        int plan = (wave - 1) % 3;
        double start = p.getRandom().nextDouble() * Math.PI * 2.0;
        String[] plans = {"a frontal charge", "a pincer attack from two sides", "a full encirclement"};
        say(p, "Wave " + wave + ": " + size + " soldiers, " + plans[plan] + "!");
        for (int i = 0; i < size; i++) {
            String t = tribes.get(i % tribes.size());
            EntityType<?> type = Tribes.soldier(t);
            if (!(type.create(level) instanceof Mob mob)) continue;
            double angle = plan == 0 ? start + (i % 7 - 3) * 0.12
                    : plan == 1 ? start + (i % 2) * Math.PI + (i % 5 - 2) * 0.12
                    : start + i * Math.PI * 2.0 / size;
            double dist = i == 0 ? 52.0 : 40 + i % 3 * 3;
            BlockPos pos = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                    p.blockPosition().offset((int) (Math.cos(angle) * dist), 0, (int) (Math.sin(angle) * dist)));
            mob.moveTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, 0.0f, 0.0f);
            mob.finalizeSpawn(level, level.getCurrentDifficultyAt(pos), MobSpawnType.EVENT, null);
            mob.addTag("tribe_war");
            mob.setPersistenceRequired();
            if (t.equals("zombie") || t.equals("skeleton")) armour(level, mob);
            var range = mob.getAttribute(Attributes.FOLLOW_RANGE);
            if (range != null) range.setBaseValue(80.0);
            if (i == 0) {
                mob.setCustomName(Component.literal(t + " chief"));
                mob.setCustomNameVisible(true);
                mob.getAttribute(Attributes.MAX_HEALTH).setBaseValue(50 + wave * 10);
                mob.setHealth(mob.getMaxHealth());
            }
            level.addFreshEntity(mob);
            army.add(mob);
        }
    }
}
