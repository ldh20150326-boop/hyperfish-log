package kr.hyperfishlog;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 낚시로 잡은 물고기의 이름과 별(등급)을 내 채팅창에만 표시하는 클라이언트 모드. (Minecraft 26.3, Mojang 이름 사용)
 *
 * 동작 방식
 *  1) 낚싯대를 던져 찌가 있는 동안 인벤토리를 매 틱 스냅샷으로 저장
 *  2) 찌가 사라지면(낚아 올림) 일정 시간(WATCH_TICKS) 동안 인벤토리 변화를 감시
 *  3) 새로 들어온 아이템(또는 개수가 늘어난 아이템)을 "잡은 물고기"로 보고
 *     이름 + 설명(lore)에서 별 개수를 읽어 채팅에 표시
 */
public class HyperFishLogClient implements ClientModInitializer {

    /** 찌가 사라진 뒤 인벤토리 변화를 기다리는 시간(틱). 20틱 = 1초 */
    private static final int WATCH_TICKS = 40;

    /** 별 문자들 (이름/설명에서 개수를 센다) */
    private static final String STAR_CHARS = "★⭐";

    /** "3성", "3별", "별 3개" 같은 숫자 표기 */
    private static final Pattern STAR_NUMBER = Pattern.compile("(\\d+)\\s*[성별]|[성별]\\s*(\\d+)");

    /** 이름이 아닌 설명(lore)에서 별을 찾을지 여부 */
    private static final boolean SCAN_LORE = true;

    private record Entry(String key, int count) {}

    private List<Entry> snapshot = new ArrayList<>();
    private boolean hadHook = false;
    private int watchLeft = 0;

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private void onTick(Minecraft client) {
        Player player = client.player;
        if (player == null) {
            reset();
            return;
        }

        boolean hasHook = player.fishing != null;

        if (hasHook) {
            // 낚시 중: 최신 인벤토리 상태를 계속 저장
            snapshot = takeSnapshot(player);
            hadHook = true;
            watchLeft = 0;
            return;
        }

        if (hadHook) {
            // 찌가 방금 사라짐 -> 감시 시작
            hadHook = false;
            watchLeft = WATCH_TICKS;
        }

        if (watchLeft > 0) {
            watchLeft--;
            ItemStack caught = findCaught(player);
            if (caught != null) {
                announce(client, caught);
                watchLeft = 0;
                snapshot = takeSnapshot(player);
            }
        }
    }

    private void reset() {
        snapshot = new ArrayList<>();
        hadHook = false;
        watchLeft = 0;
    }

    private List<Entry> takeSnapshot(Player player) {
        List<Entry> list = new ArrayList<>();
        int size = player.getInventory().getContainerSize();
        for (int i = 0; i < size; i++) {
            ItemStack s = player.getInventory().getItem(i);
            list.add(new Entry(s.isEmpty() ? "" : keyOf(s), s.getCount()));
        }
        return list;
    }

    /** 스냅샷과 비교해 새로 생기거나 늘어난 아이템을 찾는다. */
    private ItemStack findCaught(Player player) {
        int size = Math.min(snapshot.size(), player.getInventory().getContainerSize());
        for (int i = 0; i < size; i++) {
            ItemStack now = player.getInventory().getItem(i);
            if (now.isEmpty()) continue;

            Entry before = snapshot.get(i);
            String nowKey = keyOf(now);

            boolean isNew = before.key().isEmpty() || !before.key().equals(nowKey);
            boolean grew = before.key().equals(nowKey) && now.getCount() > before.count();

            if (isNew || grew) {
                return now.copy();
            }
        }
        return null;
    }

    private String keyOf(ItemStack s) {
        return s.getItem().toString() + "|" + s.getHoverName().getString();
    }

    private void announce(Minecraft client, ItemStack stack) {
        String name = stack.getHoverName().getString();
        int stars = countStars(stack);

        MutableComponent msg = Component.literal("[낚시] ").withStyle(ChatFormatting.AQUA)
                .append(Component.literal(name).withStyle(ChatFormatting.WHITE));

        if (stars > 0) {
            msg.append(Component.literal("  " + "★".repeat(stars) + " (" + stars + "성)")
                    .withStyle(ChatFormatting.GOLD));
        } else {
            msg.append(Component.literal("  (별 정보 없음)").withStyle(ChatFormatting.GRAY));
        }

        if (client.player != null) {
            client.player.sendSystemMessage(msg);
        }
    }

    /** 이름 + 설명에서 별 개수를 읽는다. 별 문자 개수 우선, 없으면 "N성/N별" 숫자. */
    private int countStars(ItemStack stack) {
        List<String> texts = new ArrayList<>();
        texts.add(stack.getHoverName().getString());

        if (SCAN_LORE) {
            ItemLore lore = stack.get(DataComponents.LORE);
            if (lore != null) {
                for (Component line : lore.lines()) {
                    texts.add(line.getString());
                }
            }
        }

        int best = 0;
        for (String t : texts) {
            int c = 0;
            for (int i = 0; i < t.length(); i++) {
                if (STAR_CHARS.indexOf(t.charAt(i)) >= 0) c++;
            }
            best = Math.max(best, c);
        }
        if (best > 0) return best;

        for (String t : texts) {
            Matcher m = STAR_NUMBER.matcher(t);
            if (m.find()) {
                String g = m.group(1) != null ? m.group(1) : m.group(2);
                try {
                    return Integer.parseInt(g);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return 0;
    }
}
