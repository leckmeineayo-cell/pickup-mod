package com.pickupnotifier;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderGuiEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Клиентская логика: следит за инвентарём игрока, и когда предметов становится больше
 * (подбор с земли), играет звук и показывает "+N [предмет]".
 *
 * Если за 3 секунды подобрать тот же предмет ещё раз, число суммируется,
 * а надпись висит ещё 3 секунды с момента последнего подбора.
 */
@Mod.EventBusSubscriber(modid = PickupNotifier.MODID, value = Dist.CLIENT)
public final class PickupHandler {

    /** Сколько тиков висит надпись (20 тиков = 1 секунда). */
    private static final int HOLD_TICKS = 60;
    /** Последние тики, в которые надпись плавно гаснет. */
    private static final int FADE_TICKS = 10;
    /** Пауза после закрытия инвентаря/сундука, чтобы не считать перекладывание предметов. */
    private static final int GRACE_AFTER_SCREEN = 10;
    /** Пауза после входа в мир / респауна, пока приходит синхронизация инвентаря. */
    private static final int GRACE_ON_JOIN = 40;

    /** Твой звук: assets/pickupnotifier/sounds/pickup.ogg (описан в sounds.json). */
    private static final SoundEvent PICKUP_SOUND =
            SoundEvent.createVariableRangeEvent(new ResourceLocation(PickupNotifier.MODID, "pickup"));

    private static final class Entry {
        ItemStack stack = ItemStack.EMPTY;
        int count;
        int ticksLeft;
    }

    /** Активные надписи: по одной на каждый вид предмета. */
    private static final Map<String, Entry> ENTRIES = new LinkedHashMap<>();

    private static Map<String, Integer> lastCounts = new HashMap<>();
    private static LocalPlayer lastPlayer;
    private static int grace;

    private PickupHandler() {
    }

    // ---------------------------------------------------------------- тик

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }

        // таймеры надписей
        Iterator<Entry> it = ENTRIES.values().iterator();
        while (it.hasNext()) {
            if (--it.next().ticksLeft <= 0) {
                it.remove();
            }
        }

        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null) {
            lastPlayer = null;
            lastCounts = new HashMap<>();
            ENTRIES.clear();
            return;
        }

        if (player != lastPlayer) {
            lastPlayer = player;
            lastCounts = new HashMap<>();
            ENTRIES.clear();
            grace = GRACE_ON_JOIN;
        }

        // Открыт инвентарь/сундук или нажат "pick block" - это не подбор с земли.
        if (mc.screen instanceof AbstractContainerScreen || mc.options.keyPickItem.isDown()) {
            grace = Math.max(grace, GRACE_AFTER_SCREEN);
        }

        Map<String, Integer> now = new HashMap<>();
        Map<String, ItemStack> samples = new HashMap<>();
        scan(player.getInventory(), now, samples);

        if (grace > 0) {
            grace--;
        } else {
            detectPickups(lastCounts, now, samples);
        }
        lastCounts = now;
    }

    private static void scan(Inventory inv, Map<String, Integer> counts, Map<String, ItemStack> samples) {
        add(inv.items, counts, samples);
        add(inv.armor, counts, samples);
        add(inv.offhand, counts, samples);
    }

    private static void add(List<ItemStack> list, Map<String, Integer> counts, Map<String, ItemStack> samples) {
        for (ItemStack s : list) {
            if (s.isEmpty()) {
                continue;
            }
            // Ключ - только вид предмета (без NBT), чтобы износ инструмента не давал ложных срабатываний.
            String key = BuiltInRegistries.ITEM.getKey(s.getItem()).toString();
            counts.merge(key, s.getCount(), Integer::sum);
            samples.putIfAbsent(key, s);
        }
    }

    private static void detectPickups(Map<String, Integer> before, Map<String, Integer> now,
                                      Map<String, ItemStack> samples) {
        Map<String, Integer> gains = new LinkedHashMap<>();
        Map<String, Integer> losses = new HashMap<>();

        for (Map.Entry<String, Integer> e : now.entrySet()) {
            int diff = e.getValue() - before.getOrDefault(e.getKey(), 0);
            if (diff > 0) {
                gains.put(e.getKey(), diff);
            }
        }
        for (Map.Entry<String, Integer> e : before.entrySet()) {
            int diff = e.getValue() - now.getOrDefault(e.getKey(), 0);
            if (diff > 0) {
                losses.put(e.getKey(), diff);
            }
        }

        for (Map.Entry<String, Integer> g : gains.entrySet()) {
            int amount = g.getValue();

            // Превращение предмета (ведро -> ведро с водой, суп -> миска и т.п.):
            // в этот же тик другой предмет уменьшился на столько же. Это не подбор.
            String matched = null;
            for (Map.Entry<String, Integer> l : losses.entrySet()) {
                if (!l.getKey().equals(g.getKey()) && l.getValue() >= amount) {
                    matched = l.getKey();
                    break;
                }
            }
            if (matched != null) {
                losses.merge(matched, -amount, Integer::sum);
                continue;
            }

            ItemStack sample = samples.get(g.getKey());
            if (sample != null) {
                register(g.getKey(), amount, sample);
            }
        }
    }

    private static void register(String key, int amount, ItemStack sample) {
        Entry e = ENTRIES.get(key);
        if (e == null) {
            e = new Entry();
            ENTRIES.put(key, e);
        }
        e.count += amount;
        e.ticksLeft = HOLD_TICKS; // таймер сбрасывается: ещё 3 секунды

        ItemStack copy = sample.copy();
        copy.setCount(1);
        e.stack = copy;

        // Звук подбора
        Minecraft.getInstance().getSoundManager()
                .play(SimpleSoundInstance.forUI(PICKUP_SOUND, 1.0F, 1.0F));
    }

    // ------------------------------------------------------------ рисование

    @SubscribeEvent
    public static void onRenderGui(RenderGuiEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (ENTRIES.isEmpty() || mc.options.hideGui) {
            return;
        }

        GuiGraphics g = event.getGuiGraphics();
        Font font = mc.font;
        float partial = event.getPartialTick();

        int x = g.guiWidth() / 2 + 14;
        int y = g.guiHeight() / 2 - 4;
        int line = 0;

        for (Entry e : ENTRIES.values()) {
            float left = e.ticksLeft - partial;
            float fade = Math.max(0.0F, Math.min(1.0F, left / FADE_TICKS));
            int alpha = (int) (fade * 255.0F);
            if (alpha <= 4) { // при очень малой прозрачности шрифт рисует непрозрачно
                continue;
            }

            String plus = "+" + e.count + " ";
            int yy = y + line * 11;
            g.drawString(font, plus, x, yy, (alpha << 24) | 0x55FF55, true);
            g.drawString(font, e.stack.getHoverName(), x + font.width(plus), yy, (alpha << 24) | 0xFFFFFF, true);
            line++;
        }
    }
}
