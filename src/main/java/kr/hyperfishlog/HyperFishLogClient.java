package kr.hyperfishlog;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 낚시로 잡은 물고기의 이름과 별 등급(별 없음/빈별/은별/금별/보라별)을 내 채팅창에만 표시하는 클라이언트 모드.
 * Minecraft 26.3 (Mojang 이름 사용)
 *
 * 하이퍼팜은 별을 "물고기 이름 바로 뒤"에 특수 아이콘 글자로 붙인다.
 * 그 글자의 색(+ 글자 모양)으로 등급을 판정한다.
 */
public class HyperFishLogClient implements ClientModInitializer {

    /** 찌가 사라진 뒤 인벤토리 변화를 기다리는 시간(틱). 20틱 = 1초 */
    private static final int WATCH_TICKS = 40;

    /** true면 별 글자의 코드/색을 채팅에 같이 보여준다 (등급 판정이 맞는지 확인용) */
    private static final boolean DEBUG = true;

    private enum Tier {
        NONE("별 없음", "", ChatFormatting.DARK_GRAY),
        EMPTY("빈별", "☆", ChatFormatting.WHITE),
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

    /** 이름 안에서 찾은 별 글자 하나 (코드값, 색 rgb, 없으면 -1) */
    private record Glyph(int codePoint, int rgb) {}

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

        Component hoverName = stack.getHoverName();
        List<Glyph> glyphs = findStarGlyphs(hoverName);
        Tier tier = judge(glyphs);
        String cleanName = stripStarGlyphs(hoverName.getString());

        MutableComponent msg = Component.literal("[낚시] ").withStyle(ChatFormatting.AQUA)
                .append(Component.literal(cleanName).withStyle(ChatFormatting.WHITE));

        if (tier == Tier.NONE) {
            msg.append(Component.literal("  " + tier.label).withStyle(tier.color));
        } else {
            msg.append(Component.literal("  " + tier.symbol + " " + tier.label).withStyle(tier.color));
        }

        client.player.sendSystemMessage(msg);

        if (DEBUG) {
            StringBuilder sb = new StringBuilder("[디버그] 별 글자: ");
            if (glyphs.isEmpty()) {
                sb.append("없음");
            } else {
                for (Glyph g : glyphs) {
                    sb.append(String.format("U+%04X ", g.codePoint()));
                    sb.append(g.rgb() < 0 ? "색없음" : String.format("#%06X", g.rgb()));
                    sb.append("  ");
                }
            }
            client.player.sendSystemMessage(Component.literal(sb.toString()).withStyle(ChatFormatting.DARK_GRAY));
        }
    }

    // ---------------------------------------------------------------- 별 읽기

    private static boolean isStarGlyph(int cp) {
        // 특수 아이콘 글자(사설 영역) 또는 일반 별 글자
        return (cp >= 0xE000 && cp <= 0xF8FF) || cp == '★' || cp == '☆' || cp == 0x2B50;
    }

    /** 이름(물고기 이름 부분)에서 별 글자들을 찾는다. 설명(lore)의 아이콘은 보지 않는다. */
    private List<Glyph> findStarGlyphs(Component name) {
        List<Glyph> found = new ArrayList<>();
        name.<Object>visit((style, text) -> {
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (isStarGlyph(c)) {
                    TextColor color = style.getColor();
                    found.add(new Glyph(c, color == null ? -1 : color.getValue()));
                }
            }
            return Optional.empty();
        }, Style.EMPTY);
        return found;
    }

    private String stripStarGlyphs(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!isStarGlyph(c)) sb.append(c);
        }
        return sb.toString().trim();
    }

    /** 별 글자의 색으로 등급 판정. 별 글자가 없으면 "별 없음". */
    private Tier judge(List<Glyph> glyphs) {
        if (glyphs.isEmpty()) return Tier.NONE;

        Glyph g = glyphs.get(0);
        if (g.codePoint() == '☆') return Tier.EMPTY;

        int rgb = g.rgb();
        if (rgb < 0) return Tier.EMPTY;

        int r = (rgb >> 16) & 0xFF;
        int gr = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;

        // 금색/노란색: 빨강 높고 파랑 낮음 (FFAA00, FFFF55)
        if (r > 200 && gr > 130 && b < 130) return Tier.GOLD;
        // 보라색: 파랑+빨강 높고 초록 낮음 (AA00AA, FF55FF)
        if (b > 150 && r > 120 && gr < 130) return Tier.PURPLE;
        // 흰색에 가까우면 빈별, 아니면 은별
        if (r > 235 && gr > 235 && b > 235) return Tier.EMPTY;
        return Tier.SILVER;
    }
}
