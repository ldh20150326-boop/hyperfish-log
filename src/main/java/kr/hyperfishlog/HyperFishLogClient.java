package kr.hyperfishlog;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;

import java.util.ArrayList;
import java.util.Optional;
import java.util.List;

/**
 * 낚시로 잡은 물고기의 이름과 별 등급(빈별/은별/금별/보라별)을 내 채팅창에만 표시하는 클라이언트 모드.
 * Minecraft 26.3 (Mojang 이름 사용)
 *
 * 별 등급은 아이템 이름/설명(lore)에 있는 ★ ☆ 글자의 "색"으로 구분한다.
 *   ☆ (또는 별 글자 없음) = 빈별
 *   회색/흰색 ★ = 은별
 *   금색/노란색 ★ = 금별
 *   보라색 ★ = 보라별
 */
public class HyperFishLogClient implements ClientModInitializer {

    /** 찌가 사라진 뒤 인벤토리 변화를 기다리는 시간(틱). 20틱 = 1초 */
    private static final int WATCH_TICKS = 40;

    /** true면 별을 못 찾았을 때 아이템 설명 원문을 채팅에 같이 보여준다 (서버 형식 확인용) */
    private static final boolean DEBUG = true;

    private enum Tier {
        EMPTY("빈별", "☆", ChatFormatting.DARK_GRAY),
        SILVER("은별", "★", ChatFormatting.GRAY),
        GOLD("금별", "★", ChatFormatting.GOLD),
        PURPLE("보라별", "★", ChatFormatting.LIGHT_PURPLE);

        final String label;
        final String symbol;
        final ChatFormatting color;

        Tier(String label, String symbol, ChatFormatting color) {
            this.label = label;
            this.symbol = symbol;
            this.color = color;
        }
    }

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
            snapshot = takeSnapshot(player);
            hadHook = true;
            watchLeft = 0;
            return;
        }

        if (hadHook) {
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

    // ---------------------------------------------------------------- 표시

    private void announce(Minecraft client, ItemStack stack) {
        if (client.player == null) return;

        String name = stack.getHoverName().getString();
        int[] counts = countTiers(stack);
        boolean foundAny = counts[0] + counts[1] + counts[2] + counts[3] > 0;

        MutableComponent msg = Component.literal("[낚시] ").withStyle(ChatFormatting.AQUA)
                .append(Component.literal(name).withStyle(ChatFormatting.WHITE));

        if (!foundAny) {
            // 별 글자가 하나도 없으면 빈별로 표시
            msg.append(Component.literal("  ☆ 빈별").withStyle(Tier.EMPTY.color));
        } else {
            // 많이 나온 등급부터 정리해서 표시 (예: ★★★ 금별)
            for (Tier t : Tier.values()) {
                int n = counts[t.ordinal()];
                if (n <= 0) continue;
                msg.append(Component.literal("  " + t.symbol.repeat(n) + " " + t.label)
                        .withStyle(t.color));
            }
        }

        client.player.sendSystemMessage(msg);

        if (DEBUG && !foundAny) {
            client.player.sendSystemMessage(
                    Component.literal("[디버그] 별 글자 없음. 아이템 원문: " + rawText(stack))
                            .withStyle(ChatFormatting.DARK_GRAY));
        }
    }

    // ---------------------------------------------------------------- 별 읽기

    /** 이름 + 설명에서 별 글자를 찾아 등급별 개수를 센다. 배열 순서 = Tier 순서 */
    private int[] countTiers(ItemStack stack) {
        int[] counts = new int[Tier.values().length];

        scan(stack.getHoverName(), counts);

        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore != null) {
            for (Component line : lore.lines()) {
                scan(line, counts);
            }
        }
        return counts;
    }

    private void scan(Component component, int[] counts) {
        component.<Object>visit((style, text) -> {
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '☆') {
                    counts[Tier.EMPTY.ordinal()]++;
                } else if (c == '★' || c == '⭐') {
                    counts[tierOf(style).ordinal()]++;
                }
            }
            return Optional.empty();
        }, Style.EMPTY);
    }

    /** ★ 글자의 색으로 등급 판정 */
    private Tier tierOf(Style style) {
        TextColor color = style.getColor();
        if (color == null) return Tier.SILVER;

        int rgb = color.getValue();
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;

        // 금색/노란색: 빨강 높고 파랑 낮음 (FFAA00, FFFF55)
        if (r > 200 && g > 130 && b < 130) return Tier.GOLD;
        // 보라색: 파랑+빨강 높고 초록 낮음 (AA00AA, FF55FF)
        if (b > 150 && r > 120 && g < 130) return Tier.PURPLE;
        // 그 외(회색/흰색 등)
        return Tier.SILVER;
    }

    private String rawText(ItemStack stack) {
        StringBuilder sb = new StringBuilder(stack.getHoverName().getString());
        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore != null) {
            for (Component line : lore.lines()) {
                sb.append(" | ").append(line.getString());
            }
        }
        String s = sb.toString();
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }
}
