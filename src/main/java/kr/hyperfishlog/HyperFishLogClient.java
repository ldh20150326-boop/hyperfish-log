package kr.hyperfishlog;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 낚시로 잡은 물고기의 이름과 별(등급)을 내 채팅창에만 표시하는 클라이언트 모드.
 *
 * 동작 방식
 *  1) 낚싯대를 던져 찌가 있는 동안 인벤토리를 매 틱 스냅샷으로 저장
 *  2) 찌가 사라지면(낚아 올림) 일정 시간(WATCH_TICKS) 동안 인벤토리 변화를 감시
 *  3) 새로 들어온 아이템(또는 개수가 늘어난 아이템)을 "잡은 물고기"로 보고
 *     이름 + 설명(lore)에서 별 개수를 읽어 채팅에 표시
 *
 * 서버가 물고기를 어떤 형식(이름/설명)으로 주는지에 따라 STAR_* 상수를 조정해야 할 수 있음.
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

    private record Entry(String key, int count, ItemStack stack) {}

    private List<Entry> snapshot = new ArrayList<>();
    private boolean hadHook = false;
    private int watchLeft = 0;

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private void onTick(MinecraftClient client) {
        PlayerEntity player = client.player;
        if (player == null) {
            reset();
            return;
        }

        boolean hasHook = player.fishHook != null;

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
                announce(player, caught);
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

    private List<Entry> takeSnapshot(PlayerEntity player) {
        List<Entry> list = new ArrayList<>();
        int size = player.getInventory().size();
        for (int i = 0; i < size; i++) {
            ItemStack s = player.getInventory().getStack(i);
            list.add(new Entry(s.isEmpty() ? "" : keyOf(s), s.getCount(), s.copy()));
        }
        return list;
    }

    /** 스냅샷과 비교해 새로 생기거나 늘어난 아이템을 찾는다. */
    private ItemStack findCaught(PlayerEntity player) {
        int size = Math.min(snapshot.size(), player.getInventory().size());
        for (int i = 0; i < size; i++) {
            ItemStack now = player.getInventory().getStack(i);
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
        return s.getItem().toString() + "|" + s.getName().getString();
    }

    private void announce(PlayerEntity player, ItemStack stack) {
        String name = stack.getName().getString();
        int stars = countStars(stack);

        Text msg = Text.literal("[낚시] ").formatted(Formatting.AQUA)
                .append(Text.literal(name).formatted(Formatting.WHITE));

        if (stars > 0) {
            msg = msg.copy().append(Text.literal("  " + "★".repeat(stars) + " (" + stars + "성)")
                    .formatted(Formatting.GOLD));
        } else {
            msg = msg.copy().append(Text.literal("  (별 정보 없음)").formatted(Formatting.GRAY));
        }

        player.sendMessage(msg, false);
    }

    /** 이름 + 설명에서 별 개수를 읽는다. 별 문자 개수 우선, 없으면 "N성/N별" 숫자. */
    private int countStars(ItemStack stack) {
        List<String> texts = new ArrayList<>();
        texts.add(stack.getName().getString());

        if (SCAN_LORE) {
            LoreComponent lore = stack.get(DataComponentTypes.LORE);
            if (lore != null) {
                for (Text line : lore.lines()) {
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
